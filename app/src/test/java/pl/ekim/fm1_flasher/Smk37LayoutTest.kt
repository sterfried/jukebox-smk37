package pl.ekim.fm1_flasher

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The SMK-37 map and full-image restores, on flash images from the fm1-emu emulator's SMK-37 and, when
 * present, a real Elite's dump (unit-elite.bin), all in JUKEBOX_SMK37_DUMPS. Each restore is applied
 * sector by sector (erase, program) to a simulated chip and the result compared byte for byte.
 */
class Smk37LayoutTest {
    private val key = 0x980F
    private val info = DeviceDiagnostics(0x856014L, key, Smk37Layout.SIZE, "unit-1")

    private fun dir(): File {
        val d = System.getenv("JUKEBOX_SMK37_DUMPS")
        assumeTrue("JUKEBOX_SMK37_DUMPS not set", d != null)
        return File(d!!)
    }

    private fun image(name: String): ByteArray {
        val f = File(dir(), "$name.bin")
        assumeTrue("$name.bin missing", f.exists())
        return f.readBytes()
    }

    /** The plan as the device would see it: each changed sector erased, then programmed. */
    private fun apply(plan: Smk37WritePlan, chip: ByteArray): ByteArray {
        val out = chip.copyOf()
        for (a in plan.changedSectors) {
            assertTrue("sector ${FlashLayout.hex(a.toLong())} outside the writable range", Smk37Layout.writable(a))
            out.fill(-1, a, a + Smk37Layout.SECTOR)
            plan.sector(a).copyInto(out, a)
        }
        return out
    }

    private fun sectors(a: ByteArray, b: ByteArray, writable: Boolean) =
        (0 until Smk37Layout.SIZE step Smk37Layout.SECTOR).filter { Smk37Layout.writable(it) == writable }
            .all { s -> (s until s + Smk37Layout.SECTOR).all { a[it] == b[it] } }

    /** A unit's image with another firmware installed: the updater leaves the fixed areas as they were. */
    private fun installed(unit: ByteArray, firmware: ByteArray) = unit.copyOf().also { out ->
        for (s in 0 until Smk37Layout.SIZE step Smk37Layout.SECTOR)
            if (Smk37Layout.writable(s)) firmware.copyInto(out, s, s, s + Smk37Layout.SECTOR)
    }

    @Test
    fun writableRangeStopsAtEveryFixedArea() {
        assertFalse(Smk37Layout.writable(0x3000))
        assertTrue(Smk37Layout.writable(0x4000))
        assertTrue(Smk37Layout.writable(0xBF000))
        assertFalse(Smk37Layout.writable(0xC0000))
        assertFalse(Smk37Layout.writable(0xC1000))
        assertTrue(Smk37Layout.writable(0xC2000))
        assertTrue(Smk37Layout.writable(0xF3000))
        assertFalse(Smk37Layout.writable(0xF4000))
        assertFalse(Smk37Layout.writable(0xFE000))
        assertFalse(Smk37Layout.writable(0xFF000))
    }

    @Test
    fun everyImageIsOnTheSmk37Map() {
        val files = dir().listFiles { f -> f.name.endsWith(".bin") }!!.sorted()
        assertTrue(files.isNotEmpty())
        for (f in files) {
            val a = Smk37Layout.analyze(f.readBytes(), key)
            assertTrue(f.name, a.smk37Evidence)
            fun at(name: String) = a.regions.single { it.name == "tools_region_$name" }
            assertEquals(f.name, 0x09D000, at("settings").start)
            assertEquals(0x0C0000 until 0x0C1000, at("pairings").let { it.start until it.end })
            assertEquals(0x0C1000 until 0x0C2000, at("calibration").let { it.start until it.end })
            assertEquals(0x0C2000, at("presets").start)
            assertEquals(0x0F4000 until 0x0FE000, at("sounds").let { it.start until it.end })
            println("${f.name}: ${a.identity}, boot ${if (a.bootValid) "valid" else "invalid"}${a.bootloader?.let { ", $it" } ?: ""}")
        }
    }

    @Test
    fun theRealEliteBootHeadPassesTheSmk37Check() {
        val unit = Smk37Layout.analyze(image("unit-elite"), key)
        assertTrue(unit.bootValid)
        assertEquals("smk37", unit.bootloader?.substringAfter('(')?.removeSuffix(")"))
    }

    @Test
    fun emulatorRoundTripBetweenTwoFirmwaresIsByteExact() {
        val h1 = image("h1-elite-boot")
        val noteRush = image("noterush-elite")
        // h1 on the unit, NOTE RUSH's record restored onto it, then h1's record restored back.
        val toNoteRush = Smk37RestorePlan.create(h1, info, noteRush, info)
        val mid = apply(toNoteRush, h1)
        assertArrayEquals(toNoteRush.targetImage(), mid)
        assertTrue(sectors(mid, noteRush, writable = true))
        assertTrue(sectors(mid, h1, writable = false))
        assertEquals("SMK-37 Elite_702", Smk37Layout.analyze(mid, key).identity)
        val back = Smk37RestorePlan.create(mid, info, h1, info)
        assertArrayEquals(h1, apply(back, mid))
        System.getenv("JUKEBOX_SMK37_OUT")?.let { File(it, "restored-noterush-over-h1.bin").writeBytes(mid) }
    }

    @Test
    fun theUnitsOwnBackupRestoresByteExactAfterAnotherFirmware() {
        val unit = image("unit-elite")
        val afterNoteRush = installed(unit, image("noterush-elite"))
        assertEquals("SMK-37 Elite_702", Smk37Layout.analyze(afterNoteRush, key).identity)
        val plan = Smk37RestorePlan.create(afterNoteRush, info, unit, info)
        assertArrayEquals(unit, apply(plan, afterNoteRush))
        // Nothing to do when the unit already holds its backup.
        assertTrue(Smk37RestorePlan.create(unit, info, unit, info).changedSectors.isEmpty())
        System.getenv("JUKEBOX_SMK37_OUT")?.let { File(it, "unit-after-noterush.bin").writeBytes(afterNoteRush) }
    }

    @Test
    fun aBackupNeverOverwritesTheUnitsCalibrationPairingsOrSounds() {
        val unit = image("unit-elite")
        val backup = unit.copyOf()
        for (a in listOf(0xC0000, 0xC1000, 0xF4000, 0xFD000)) backup.fill(0x5A, a, a + Smk37Layout.SECTOR)
        backup.fill(0x00, 0x9D000, 0x9E000) // a settings change, which is restored
        val plan = Smk37RestorePlan.create(unit, info, backup, info)
        assertEquals(listOf(0x9D000), plan.changedSectors)
        val out = apply(plan, unit)
        for (a in listOf(0xC0000, 0xC1000, 0xF4000, 0xFD000))
            assertArrayEquals(unit.copyOfRange(a, a + 4096), out.copyOfRange(a, a + 4096))
    }

    @Test
    fun restoresAreRefusedAcrossUnitsAndForForeignOrBrokenImages() {
        val unit = image("unit-elite")
        val h1 = image("h1-elite-boot")
        fun refused(message: String, block: () -> Unit) =
            assertEquals(message, assertThrows(IllegalArgumentException::class.java, block).message)
        refused("Backup device identity is missing or different") {
            Smk37RestorePlan.create(unit, info, unit, info.copy(uid = "another unit"))
        }
        refused("Backup device identity is missing or different") { Smk37RestorePlan.create(unit, info, unit, null) }
        // The emulator's image carries another key_mac: it is another unit's flash.
        refused("Factory data differs") { Smk37RestorePlan.create(unit, info, h1, info) }
        val blank = ByteArray(Smk37Layout.SIZE) { -1 }.also { unit.copyInto(it, 0xFF000, 0xFF000) }
        refused("The backup is not a valid SMK-37 image") { Smk37RestorePlan.create(unit, info, blank, info) }
        val brokenBoot = unit.copyOf().also { it.fill(0, 0x100, 0x200) }
        refused("Retained bootloader is damaged") { Smk37RestorePlan.create(brokenBoot, info, unit, info) }
    }
}
