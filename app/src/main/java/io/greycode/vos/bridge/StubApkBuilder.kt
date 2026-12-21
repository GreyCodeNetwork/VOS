package io.greycode.vos.bridge

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Builds and signs minimal standalone launcher APKs (APK Signature Scheme v2) from
 * `assets/stub_template.apk` for guest VM apps so they appear in the host phone's App Drawer.
 */
object StubApkBuilder {
    const val TEMPLATE_ASSET = "stub_template.apk"
    private const val TEMPLATE_PACKAGE = "io.greycode.vos.stub.template"
    private const val TEMPLATE_LABEL = "__VOS_STUB_APP_LABEL__"
    private const val STUB_PKG_PREFIX = "io.greycode.vos.shortcut."

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val UTF8_FLAG = 0x00000100
    private const val ATTR_VERSION_CODE = 0x0101021b
    private const val TYPE_INT_DEC = 0x10

    private const val APK_SIG_BLOCK_MIN_SIZE = 32
    private const val APK_SIG_SCHEME_V2_ID = 0x7109871a
    private const val SIG_RSA_PKCS1_V15_SHA256 = 0x0103
    private const val CHUNK_SIZE = 1024 * 1024
    private val APK_SIG_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)

    /** Deterministic valid Android package name for ([vmId], [guestPkg]). */
    fun stubPackageName(vmId: String, guestPkg: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$vmId\u0000$guestPkg".toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return "${STUB_PKG_PREFIX}s$hex"
    }

    /**
     * Packages a signed, 4-byte-aligned mini stub APK targeting [stubPackageName] with [appLabel]
     * and raw (unbadged) [iconPngBytes].
     */
    fun buildStubApk(
        templateApkBytes: ByteArray,
        stubPackageName: String,
        appLabel: String,
        vmId: String,
        guestPkg: String,
        hostPkg: String,
        iconPngBytes: ByteArray,
        versionCode: Int,
        privateKey: PrivateKey,
        certificate: X509Certificate,
    ): ByteArray {
        val safeLabel = appLabel.ifBlank { guestPkg }.take(64)
        val stubJsonBytes = buildJsonObject {
            put("vmId", vmId)
            put("guestPkg", guestPkg)
            put("hostPkg", hostPkg)
            put("label", safeLabel)
        }.toString().toByteArray(Charsets.UTF_8)

        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(templateApkBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && !name.startsWith("META-INF/")) {
                    entries[name] = zis.readBytes()
                }
                zis.closeEntry()
            }
        }

        val rawManifest = entries["AndroidManifest.xml"]
            ?: error("stub template missing AndroidManifest.xml")
        entries["AndroidManifest.xml"] = patchBinaryManifest(
            axml = rawManifest,
            stubPackageName = stubPackageName,
            appLabel = safeLabel,
            versionCode = versionCode.coerceAtLeast(1),
        )
        entries["assets/stub.json"] = stubJsonBytes

        val iconKey = entries.keys.firstOrNull { it.startsWith("res/") && it.endsWith(".png") }
            ?: "res/drawable-nodpi-v4/ic_launcher.png"
        entries[iconKey] = iconPngBytes

        val unsignedZip = writeAlignedZip(entries)
        return signApkV2(unsignedZip, privateKey, certificate)
    }

    /**
     * Patches the binary AXML StringPool (`package` and `android:label`) and `android:versionCode`
     * while preserving all string pool indices and chunk alignments.
     */
    internal fun patchBinaryManifest(
        axml: ByteArray,
        stubPackageName: String,
        appLabel: String,
        versionCode: Int,
    ): ByteArray {
        val bb = ByteBuffer.wrap(axml).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = bb.getShort(0).toInt() and 0xFFFF
        val rootHeaderSize = bb.getShort(2).toInt() and 0xFFFF
        require(rootType == RES_XML_TYPE) { "Invalid AXML header: 0x${rootType.toString(16)}" }

        val spStart = rootHeaderSize
        val spType = bb.getShort(spStart).toInt() and 0xFFFF
        val spHeaderSize = bb.getShort(spStart + 2).toInt() and 0xFFFF
        val spOrigSize = bb.getInt(spStart + 4)
        require(spType == RES_STRING_POOL_TYPE) { "Expected StringPool after XML header" }

        val stringCount = bb.getInt(spStart + 8)
        val styleCount = bb.getInt(spStart + 12)
        val flags = bb.getInt(spStart + 16)
        val stringsStartRel = bb.getInt(spStart + 20)
        val stylesStartRel = bb.getInt(spStart + 24)
        val isUtf8 = (flags and UTF8_FLAG) != 0

        val offsetsBase = spStart + spHeaderSize
        val stringsAbs = spStart + stringsStartRel
        val stringsEndAbs = if (styleCount > 0 && stylesStartRel > 0) spStart + stylesStartRel else spStart + spOrigSize

        val strings = MutableList(stringCount) { idx ->
            val off = bb.getInt(offsetsBase + idx * 4)
            val pos = stringsAbs + off
            if (isUtf8) decodeUtf8PoolString(axml, pos) else decodeUtf16PoolString(axml, pos)
        }

        val replaced = strings.map { s ->
            when (s) {
                TEMPLATE_PACKAGE -> stubPackageName
                TEMPLATE_LABEL -> appLabel
                else -> s
            }
        }

        val poolData = ByteArrayOutputStream()
        val newOffsets = IntArray(stringCount)
        for (i in 0 until stringCount) {
            newOffsets[i] = poolData.size()
            if (isUtf8) encodeUtf8PoolString(poolData, replaced[i])
            else encodeUtf16PoolString(poolData, replaced[i])
        }
        val tailStyles = if (styleCount > 0 && stylesStartRel > 0) {
            axml.copyOfRange(stringsEndAbs, spStart + spOrigSize)
        } else {
            ByteArray(0)
        }
        val unpaddedDataSize = poolData.size()
        val dataPad = (4 - (unpaddedDataSize % 4)) % 4
        val newStringsStartRel = spHeaderSize + stringCount * 4 + styleCount * 4
        val newStylesStartRel = if (styleCount > 0 && stylesStartRel > 0) {
            newStringsStartRel + unpaddedDataSize + dataPad
        } else 0
        val newSpUnaligned = newStringsStartRel + unpaddedDataSize + dataPad + tailStyles.size
        val spTailPad = (4 - (newSpUnaligned % 4)) % 4
        val newSpSize = newSpUnaligned + spTailPad

        val newSp = ByteArray(newSpSize)
        val spOut = ByteBuffer.wrap(newSp).order(ByteOrder.LITTLE_ENDIAN)
        spOut.putShort(RES_STRING_POOL_TYPE.toShort())
        spOut.putShort(spHeaderSize.toShort())
        spOut.putInt(newSpSize)
        spOut.putInt(stringCount)
        spOut.putInt(styleCount)
        spOut.putInt(flags)
        spOut.putInt(newStringsStartRel)
        spOut.putInt(newStylesStartRel)
        for (off in newOffsets) spOut.putInt(off)
        // If styleCount > 0, copy style offsets table after string offsets
        if (styleCount > 0) {
            System.arraycopy(axml, offsetsBase + stringCount * 4, newSp, spHeaderSize + stringCount * 4, styleCount * 4)
        }
        val encodedStrings = poolData.toByteArray()
        System.arraycopy(encodedStrings, 0, newSp, newStringsStartRel, encodedStrings.size)
        if (tailStyles.isNotEmpty()) {
            System.arraycopy(tailStyles, 0, newSp, newStylesStartRel, tailStyles.size)
        }

        val restOrig = axml.copyOfRange(spStart + spOrigSize, axml.size)
        patchVersionCodeInXmlRest(restOrig, replaced, versionCode)

        val totalSize = rootHeaderSize + newSp.size + restOrig.size
        val out = ByteArray(totalSize)
        System.arraycopy(axml, 0, out, 0, rootHeaderSize)
        System.arraycopy(newSp, 0, out, rootHeaderSize, newSp.size)
        System.arraycopy(restOrig, 0, out, rootHeaderSize + newSp.size, restOrig.size)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(4, totalSize)
        return out
    }

    private fun patchVersionCodeInXmlRest(rest: ByteArray, strings: List<String>, versionCode: Int) {
        val bb = ByteBuffer.wrap(rest).order(ByteOrder.LITTLE_ENDIAN)
        var resIds = IntArray(0)
        var pos = 0
        while (pos + 8 <= rest.size) {
            val type = bb.getShort(pos).toInt() and 0xFFFF
            val headerSize = bb.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = bb.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > rest.size) break
            if (type == RES_XML_RESOURCE_MAP_TYPE) {
                val count = (chunkSize - headerSize) / 4
                resIds = IntArray(count) { idx -> bb.getInt(pos + headerSize + idx * 4) }
            } else if (type == RES_XML_START_ELEMENT_TYPE && pos + headerSize + 20 <= pos + chunkSize) {
                val extOff = pos + headerSize
                val elemNameIdx = bb.getInt(extOff + 4)
                val attrStart = bb.getShort(extOff + 8).toInt() and 0xFFFF
                val attrSize = bb.getShort(extOff + 10).toInt() and 0xFFFF
                val attrCount = bb.getShort(extOff + 12).toInt() and 0xFFFF
                if (strings.getOrNull(elemNameIdx) == "manifest" && attrSize >= 20) {
                    var aPos = extOff + attrStart
                    repeat(attrCount) {
                        if (aPos + 20 <= pos + chunkSize) {
                            val attrNameIdx = bb.getInt(aPos + 4)
                            val dataType = bb.get(aPos + 15).toInt() and 0xFF
                            if (resIds.getOrNull(attrNameIdx) == ATTR_VERSION_CODE && dataType == TYPE_INT_DEC) {
                                bb.putInt(aPos + 16, versionCode)
                            }
                        }
                        aPos += attrSize
                    }
                }
            }
            pos += chunkSize
        }
    }

    private fun decodeUtf8PoolString(buf: ByteArray, start: Int): String {
        var p = start
        val (_, p1) = readUtf8Len(buf, p); p = p1
        val (byteLen, p2) = readUtf8Len(buf, p); p = p2
        return String(buf, p, byteLen, Charsets.UTF_8)
    }

    private fun readUtf8Len(buf: ByteArray, pos: Int): Pair<Int, Int> {
        val b0 = buf[pos].toInt() and 0xFF
        return if ((b0 and 0x80) == 0) {
            b0 to (pos + 1)
        } else {
            val b1 = buf[pos + 1].toInt() and 0xFF
            (((b0 and 0x7F) shl 8) or b1) to (pos + 2)
        }
    }

    private fun encodeUtf8PoolString(out: ByteArrayOutputStream, s: String) {
        val utf8 = s.toByteArray(Charsets.UTF_8)
        writeUtf8Len(out, s.length)
        writeUtf8Len(out, utf8.size)
        out.write(utf8)
        out.write(0)
    }

    private fun writeUtf8Len(out: OutputStream, len: Int) {
        if (len < 0x80) {
            out.write(len)
        } else {
            out.write(((len shr 8) and 0x7F) or 0x80)
            out.write(len and 0xFF)
        }
    }

    private fun decodeUtf16PoolString(buf: ByteArray, start: Int): String {
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var p = start
        val first = bb.getShort(p).toInt() and 0xFFFF
        val charLen = if ((first and 0x8000) == 0) {
            p += 2; first
        } else {
            val second = bb.getShort(p + 2).toInt() and 0xFFFF
            p += 4
            ((first and 0x7FFF) shl 16) or second
        }
        return String(buf, p, charLen * 2, Charsets.UTF_16LE)
    }

    private fun encodeUtf16PoolString(out: ByteArrayOutputStream, s: String) {
        val charLen = s.length
        if (charLen < 0x8000) {
            out.write(charLen and 0xFF)
            out.write((charLen shr 8) and 0xFF)
        } else {
            val hi = (charLen ushr 16) or 0x8000
            val lo = charLen and 0xFFFF
            out.write(hi and 0xFF)
            out.write((hi shr 8) and 0xFF)
            out.write(lo and 0xFF)
            out.write((lo shr 8) and 0xFF)
        }
        out.write(s.toByteArray(Charsets.UTF_16LE))
        out.write(0)
        out.write(0)
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }

    private fun writeAlignedZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        val counter = CountingOutputStream(baos)
        ZipOutputStream(counter).use { zos ->
            for ((name, data) in entries) {
                val storeAligned = name == "resources.arsc" || name.endsWith(".png")
                val entry = ZipEntry(name)
                if (storeAligned) {
                    entry.method = ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.compressedSize = data.size.toLong()
                    val crc = CRC32().apply { update(data) }
                    entry.crc = crc.value
                    zos.flush()
                    val nameBytes = name.toByteArray(Charsets.UTF_8)
                    val dataStart = counter.count + 30L + nameBytes.size
                    val pad = ((4L - (dataStart % 4L)) % 4L).toInt()
                    if (pad > 0) entry.extra = ByteArray(pad)
                } else {
                    entry.method = ZipEntry.DEFLATED
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /**
     * Inserts an APK Signature Scheme v2 Signing Block before the Central Directory and updates
     * the EOCD central-directory offset accordingly.
     */
    internal fun signApkV2(zipBytes: ByteArray, privateKey: PrivateKey, certificate: X509Certificate): ByteArray {
        val eocdOff = findEocdOffset(zipBytes)
        require(eocdOff >= 0) { "ZIP EOCD not found" }
        val bb = ByteBuffer.wrap(zipBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = bb.getInt(eocdOff + 12).toLong() and 0xFFFFFFFFL
        val cdOff = bb.getInt(eocdOff + 16).toLong() and 0xFFFFFFFFL
        require(cdOff + cdSize == eocdOff.toLong()) { "Unexpected ZIP layout before EOCD" }

        val entriesSection = zipBytes.copyOfRange(0, cdOff.toInt())
        val cdSection = zipBytes.copyOfRange(cdOff.toInt(), eocdOff)
        val eocdSection = zipBytes.copyOfRange(eocdOff, zipBytes.size)

        // Two-pass not needed for digest because patchedCdOffset depends on total signing block size:
        // build a dummy sig block first? Wait: total signing block size ONLY depends on signature length,
        // which is fixed (256 bytes for RSA-2048), OR compute signature size first! Even cleaner: compute
        // patchedEocd ONLY after knowing final block size — EXCEPT v2 digest hashes patchedCdOffset!
        // With RSA PKCS#1 v1.5, signature size equals modulus bytes (e.g., 256 bytes) reliably.
        val rsaBytes = (certificate.publicKey as? java.security.interfaces.RSAPublicKey)
            ?.modulus?.bitLength()?.let { (it + 7) / 8 }
            ?: 256
        val prelimSignedData = buildSignedData(ByteArray(32), certificate.encoded)
        val prelimSigner = buildSigner(prelimSignedData, ByteArray(rsaBytes), certificate.publicKey.encoded)
        val prelimBlock = wrapApkSigningBlock(APK_SIG_SCHEME_V2_ID, lengthPrefixed(lengthPrefixed(prelimSigner)))

        val newCdOff = cdOff + prelimBlock.size
        val patchedEocd = eocdSection.copyOf()
        ByteBuffer.wrap(patchedEocd).order(ByteOrder.LITTLE_ENDIAN).putInt(16, newCdOff.toInt())

        // Integrity digest hashes EOCD as if its central directory offset points to the
        // APK Signing Block start (i.e., origCdOff in eocdSection), while the output EOCD stores newCdOff.
        val contentDigest = computeV2Digest(entriesSection, cdSection, eocdSection)
        val signedData = buildSignedData(contentDigest, certificate.encoded)
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(privateKey)
            update(signedData)
        }.sign()

        val signer = buildSigner(signedData, sig, certificate.publicKey.encoded)
        val sigBlock = wrapApkSigningBlock(APK_SIG_SCHEME_V2_ID, lengthPrefixed(lengthPrefixed(signer)))
        check(sigBlock.size == prelimBlock.size) {
            "Signature length mismatch: ${sigBlock.size} != ${prelimBlock.size}"
        }

        val out = ByteArray(entriesSection.size + sigBlock.size + cdSection.size + patchedEocd.size)
        var p = 0
        System.arraycopy(entriesSection, 0, out, p, entriesSection.size); p += entriesSection.size
        System.arraycopy(sigBlock, 0, out, p, sigBlock.size); p += sigBlock.size
        System.arraycopy(cdSection, 0, out, p, cdSection.size); p += cdSection.size
        System.arraycopy(patchedEocd, 0, out, p, patchedEocd.size)
        return out
    }

    private fun findEocdOffset(zip: ByteArray): Int {
        val min = (zip.size - 65557).coerceAtLeast(0)
        for (i in zip.size - 22 downTo min) {
            if (zip[i] == 0x50.toByte() && zip[i + 1] == 0x4B.toByte() &&
                zip[i + 2] == 0x05.toByte() && zip[i + 3] == 0x06.toByte()
            ) {
                val commentLen = ((zip[i + 21].toInt() and 0xFF) shl 8) or (zip[i + 20].toInt() and 0xFF)
                if (i + 22 + commentLen == zip.size) return i
            }
        }
        return -1
    }

    private fun computeV2Digest(sec1: ByteArray, sec3: ByteArray, sec4: ByteArray): ByteArray {
        val chunkDigests = ArrayList<ByteArray>()
        for (sec in arrayOf(sec1, sec3, sec4)) {
            var off = 0
            while (off < sec.size) {
                val len = minOf(CHUNK_SIZE, sec.size - off)
                val md = MessageDigest.getInstance("SHA-256")
                md.update(0xA5.toByte())
                md.update(int32Le(len))
                md.update(sec, off, len)
                chunkDigests.add(md.digest())
                off += len
            }
        }
        val top = MessageDigest.getInstance("SHA-256")
        top.update(0x5A.toByte())
        top.update(int32Le(chunkDigests.size))
        for (d in chunkDigests) top.update(d)
        return top.digest()
    }

    private fun buildSignedData(digest: ByteArray, certDer: ByteArray): ByteArray {
        val digestPair = ByteArrayOutputStream().apply {
            write(int32Le(SIG_RSA_PKCS1_V15_SHA256))
            write(lengthPrefixed(digest))
        }.toByteArray()
        val digestsSeq = lengthPrefixed(lengthPrefixed(digestPair))
        val certsSeq = lengthPrefixed(lengthPrefixed(certDer))
        val attrsSeq = int32Le(0)
        return digestsSeq + certsSeq + attrsSeq
    }

    private fun buildSigner(signedData: ByteArray, sig: ByteArray, pubKeyDer: ByteArray): ByteArray {
        val sigPair = ByteArrayOutputStream().apply {
            write(int32Le(SIG_RSA_PKCS1_V15_SHA256))
            write(lengthPrefixed(sig))
        }.toByteArray()
        return lengthPrefixed(signedData) +
            lengthPrefixed(lengthPrefixed(sigPair)) +
            lengthPrefixed(pubKeyDer)
    }

    private fun wrapApkSigningBlock(id: Int, value: ByteArray): ByteArray {
        val pairPayloadSize = 4L + value.size
        val pairsTotalSize = 8L + pairPayloadSize
        val sizeOfBlock = pairsTotalSize + 8L + APK_SIG_MAGIC.size
        check(sizeOfBlock + 8L >= APK_SIG_BLOCK_MIN_SIZE)
        val total = (8L + sizeOfBlock).toInt()
        val bb = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(sizeOfBlock)
        bb.putLong(pairPayloadSize)
        bb.putInt(id)
        bb.put(value)
        bb.putLong(sizeOfBlock)
        bb.put(APK_SIG_MAGIC)
        return bb.array()
    }

    private fun lengthPrefixed(data: ByteArray): ByteArray = int32Le(data.size) + data

    private fun int32Le(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
