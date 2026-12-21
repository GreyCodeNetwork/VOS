package io.greycode.vos.bridge

import android.content.Context
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import kotlin.random.Random

/**
 * Persistent RSA-2048 code-signing identity for VOS dynamic stub APKs.
 * Reusing the same certificate lets `pm install -r` update stub labels/icons cleanly.
 */
object StubSigner {
    data class Credentials(
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
    )

    @Volatile
    private var cached: Credentials? = null

    fun get(context: Context): Credentials {
        cached?.let { return it }
        return synchronized(this) {
            cached?.let { return it }
            val dir = File(context.filesDir, "stub_signer").apply { mkdirs() }
            val keyFile = File(dir, "stub.pk8")
            val certFile = File(dir, "stub.der")
            if (keyFile.isFile && certFile.isFile) {
                val loaded = runCatching {
                    val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    val cert = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                    Credentials(key, cert)
                }.getOrNull()
                if (loaded != null) {
                    cached = loaded
                    return loaded
                }
            }
            val created = generateCredentials()
            runCatching {
                keyFile.writeBytes(created.privateKey.encoded)
                certFile.writeBytes(created.certificate.encoded)
            }
            cached = created
            created
        }
    }

    internal fun generateCredentials(): Credentials {
        val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }
        val pair = gen.generateKeyPair()
        val cert = selfSigned(pair.public, pair.private)
        return Credentials(pair.private, cert)
    }

    private fun selfSigned(publicKey: PublicKey, key: PrivateKey): X509Certificate {
        val algorithm = "SHA256withRSA"
        val notBefore = Date(System.currentTimeMillis() - 86_400_000L)
        val notAfter = Date(System.currentTimeMillis() + 30L * 365 * 24 * 3600 * 1000)
        val name = X500Name("CN=VOS Dynamic App Shortcuts")
        val ext = CertificateExtensions().apply {
            set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(publicKey).identifier))
            set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
        }
        val info = X509CertInfo().apply {
            set("version", CertificateVersion(2))
            set("serialNumber", CertificateSerialNumber(Random.nextInt() and Int.MAX_VALUE))
            set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algorithm)))
            set("subject", CertificateSubjectName(name))
            set("key", CertificateX509Key(publicKey))
            set("validity", CertificateValidity(notBefore, notAfter))
            set("issuer", CertificateIssuerName(name))
            set("extensions", ext)
        }
        return X509CertImpl(info).apply { sign(key, algorithm) }
    }
}
