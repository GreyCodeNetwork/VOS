package io.greycode.vos.vm

import io.greycode.vos.engine.modern.GuestProps
import io.greycode.vos.engine.rom.RomStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CatalogTest {
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.file(key: String) = getValue(key).jsonObject.let {
        Catalog.Source.File(it.text("url"), it.text("sha256"), it.getValue("bytes").jsonPrimitive.long)
    }

    private fun assertMatchesEntry(romId: String, src: Catalog.Source?, entry: JsonObject?) {
        if (entry == null) {
            assertEquals(romId, null, src)
            return
        }
        val kind = entry["kind"]?.jsonPrimitive?.content ?: "vrom"
        when (src) {
            is Catalog.Source.File -> {
                assertEquals(romId, "vrom", kind)
                assertEquals(romId, entry.file("system"), src)
            }
            is Catalog.Source.Waydroid -> {
                assertEquals(romId, "waydroid", kind)
                assertEquals(romId, entry.file("system"), src.system)
                assertEquals(romId, entry.file("vendor"), src.vendor)
            }
            else -> throw AssertionError("Unexpected source $src for $romId")
        }
    }

    /** roms/catalog.json is the public & embedded copy of the list: both primary and backup must match. */
    @Test
    fun theAppAndTheRepositoryListTheSameSystems() {
        val json = Json.parseToJsonElement(File("../roms/catalog.json").readText()).jsonObject.getValue("roms").jsonArray
        val listed = json.map { it.jsonObject }.associateBy { it.text("id") }
        val downloads = Catalog.roms.filter { it.source != Catalog.Source.Import }
        assertEquals(downloads.map { it.id }.toSet(), listed.keys)
        for (rom in downloads) {
            val entry = listed.getValue(rom.id)
            assertEquals(rom.id, rom.sdk, entry.getValue("sdk").jsonPrimitive.int)
            assertMatchesEntry(rom.id, rom.source, entry)
            assertMatchesEntry("${rom.id}.backup", rom.backup, entry["backup"]?.jsonObject)
        }
        assertEquals(Catalog.roms.size, Catalog.roms.map { it.id }.toSet().size)
    }

    @Test
    fun zipsAreStoredUnderTheirOwnNames() {
        assertEquals("a-vendor.zip", RomStore.zipName("https://example.com/files/a-vendor.zip/download"))
        assertEquals("b-system.zip", RomStore.zipName("https://example.com/b-system.zip"))
        // Two downloads (primary or backup) may share a file only when it is the same file.
        val sources = Catalog.roms.flatMap { listOfNotNull(it.source, it.backup) }
        val files = sources.mapNotNull { it as? Catalog.Source.Waydroid }.flatMap { listOf(it.system, it.vendor) }
        assertTrue(files.groupBy { RomStore.zipName(it.url) }.values.all { it.toSet().size == 1 })
    }

    @Test
    fun everySystemReportsItsOwnAndroidVersion() {
        for (rom in Catalog.roms.filter { it.source is Catalog.Source.Waydroid || it.backup is Catalog.Source.Waydroid }) {
            assertTrue(rom.name, rom.name.startsWith("Android " + GuestProps.release(rom.sdk)))
        }
    }

    @Test
    fun embeddedCatalogJsonOverridesDownloadLinks() {
        val raw = File("../roms/catalog.json").readText()
        Catalog.loadFromJson(raw)
        val listed = Json.parseToJsonElement(raw).jsonObject.getValue("roms").jsonArray
            .map { it.jsonObject }.associateBy { it.text("id") }
        for (rom in Catalog.roms.filter { it.source != Catalog.Source.Import }) {
            val entry = listed.getValue(rom.id)
            assertMatchesEntry(rom.id, rom.source, entry)
            assertMatchesEntry("${rom.id}.backup", rom.backup, entry["backup"]?.jsonObject)
        }
    }
}
