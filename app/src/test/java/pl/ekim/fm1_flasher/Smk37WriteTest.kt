package pl.ekim.fm1_flasher

import com.workeffortwaste.protocol.ScsiTransport
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * SMK-37 writes, through the real USB connection code against a simulated chip loaded with a real Elite's dump
 * (JUKEBOX_SMK37_DUMPS/unit-elite.bin). Packages: JUKEBOX_SMK37_ELITE (the catalog's Elite packages) and
 * JUKEBOX_SMK37_PACKAGES. JUKEBOX_SMK37_OUT, if set, receives each installed image for the emulator.
 */
class Smk37WriteTest {
    /** The RAM loader's side, with erase (FB01) and program (FB04) writing to [memory]. */
    private class Chip(val memory: ByteArray) : ScsiTransport, java.io.Closeable {
        val erased = mutableListOf<Int>()
        val programmed = mutableListOf<Int>()

        override fun close() {}

        override fun execute(cdb: ByteArray, inputLength: Int, output: ByteArray): ByteArray {
            val op = if (cdb.size == 6) 0x12 else ((cdb[0].toInt() and 255) shl 8) or (cdb[1].toInt() and 255)
            val data = ByteArray(inputLength)
            if (op != 0x12 && inputLength == 16) cdb.copyInto(data, 0, 0, 2)
            val address = if (cdb.size >= 6) java.nio.ByteBuffer.wrap(cdb, 2, 4).int else 0
            when (op) {
                0x12 -> { "WL82    ".toByteArray().copyInto(data, 8); "UBOOT1.00       ".toByteArray().copyInto(data, 16) }
                0xFC40 -> { "MFLR".toByteArray().copyInto(data, 2); java.nio.ByteBuffer.wrap(data, 10, 4).putInt(0x01C20000); data[14] = 2 }
                0xFC0A -> { data[2] = 3; Protocol.little(0x856014, 4).copyInto(data, 4) }
                0xFD05 -> return memory.copyOfRange(address, address + inputLength)
                0xFC09 -> { val k = ChipDetector.scramble(Protocol.little(0x980F, 2)); data[7] = k[0]; data[6] = k[1] }
                0xFC42 -> data[2] = 7
                0xFB01 -> { erased += address; memory.fill(-1, address, address + FlashLayout.SECTOR) }
                0xFB04 -> {
                    programmed += address
                    // NOR programming only clears bits
                    for (i in output.indices) memory[address + i] = (memory[address + i].toInt() and output[i].toInt()).toByte()
                }
                else -> error("Unexpected opcode ${"%04X".format(op)}")
            }
            return data
        }
    }

    private fun dir(env: String): File {
        val d = System.getenv(env)
        assumeTrue("$env not set", d != null)
        return File(d!!).also { assumeTrue("$d missing", it.exists()) }
    }

    private fun unit() = File(dir("JUKEBOX_SMK37_DUMPS"), "unit-elite.bin").also { assumeTrue(it.exists()) }.readBytes()

    private fun connect(memory: ByteArray): Pair<UsbBootConnection, Chip> {
        val chip = Chip(memory)
        val flash = UsbBootConnection(chip, 12)
        flash.verifyLoader()
        return flash to chip
    }

    private fun elitePackages() = dir("JUKEBOX_SMK37_ELITE").listFiles { f -> f.name.endsWith(".fwsc") }!!.sorted()

    @Test
    fun everyCatalogElitePackageInstallsOverTheRealDumpOrIsRefusedWithAReason() {
        val unit = unit()
        val (flash, _) = connect(unit.copyOf())
        val info = requireNotNull(flash.diagnostics)
        val out = System.getenv("JUKEBOX_SMK37_OUT")?.let { File(it, "installed").apply { mkdirs() } }
        var installed = 0
        for (file in elitePackages()) {
            val result = runCatching { Smk37WritePlan.install(unit, info, file.readBytes()) }
            result.onSuccess { plan ->
                installed++
                val target = plan.targetImage()
                assertTrue(file.name, plan.changedSectors.all { it in Smk37Layout.BOOT_END until Smk37Layout.APP_END })
                // Everything outside the app area is exactly the unit's: settings, presets, calibration, boot.
                assertArrayEquals(unit.copyOfRange(0, Smk37Layout.BOOT_END), target.copyOfRange(0, Smk37Layout.BOOT_END))
                assertArrayEquals(unit.copyOfRange(Smk37Layout.APP_END, Smk37Layout.SIZE), target.copyOfRange(Smk37Layout.APP_END, Smk37Layout.SIZE))
                out?.let { File(it, file.name.removeSuffix(".fwsc") + ".bin").writeBytes(target) }
                println("${file.name}: ${plan.label}, ${plan.changedSectors.size} sectors")
            }.onFailure { println("${file.name}: REFUSED ${it.message}") }
        }
        assertTrue("most catalog packages install", installed >= elitePackages().size / 2)
    }

    @Test
    fun installThenRestoreThroughTheConnectionIsByteExact() {
        val unit = unit()
        val memory = unit.copyOf()
        val (flash, chip) = connect(memory)
        val info = requireNotNull(flash.diagnostics)
        val pkg = elitePackages().first { it.name.startsWith("snoop37") }.readBytes()
        val install = Smk37WritePlan.install(unit, info, pkg)
        val after = Smk37Writer.apply(flash, unit, install)
        assertArrayEquals(install.targetImage(), memory)
        assertArrayEquals(memory, after)
        assertEquals("SMK-37 Elite_900", Smk37Layout.analyze(memory, 0x980F).identity)
        assertTrue((chip.erased + chip.programmed).all { it in Smk37Layout.BOOT_END until Smk37Layout.APP_END })
        // The unit's own dump back: the flash is the dump again, byte for byte.
        chip.erased.clear(); chip.programmed.clear()
        val restore = Smk37WritePlan.restore(memory.copyOf(), info, unit, info)
        Smk37Writer.apply(flash, memory.copyOf(), restore)
        assertArrayEquals(unit, memory)
        assertTrue(chip.erased.all(Smk37Layout::writable))
    }

    @Test
    fun theWriterStopsIfTheFlashChangedSinceItWasRead() {
        val unit = unit()
        val memory = unit.copyOf()
        val (flash, chip) = connect(memory)
        val plan = Smk37WritePlan.install(unit, requireNotNull(flash.diagnostics),
            elitePackages().first { it.name.startsWith("snoop37") }.readBytes())
        memory[0x9D010] = 0x42 // the firmware saved a setting after the read
        val e = assertThrows(IllegalStateException::class.java) { Smk37Writer.apply(flash, unit, plan) }
        assertEquals("The flash changed since it was read: read it again.", e.message)
        assertTrue(chip.erased.isEmpty() && chip.programmed.isEmpty())
    }

    @Test
    fun theConnectionRefusesProtectedAndUnplannedSectors() {
        val unit = unit()
        val (flash, chip) = connect(unit.copyOf())
        val info = requireNotNull(flash.diagnostics)
        assertThrows(IllegalStateException::class.java) { flash.eraseSector(0x5000) } // no plan
        val plan = Smk37WritePlan.install(unit, info, elitePackages().first { it.name.startsWith("snoop37") }.readBytes())
        flash.authorizeSmk37(plan)
        for (a in listOf(0x0, 0x3000, 0xC0000, 0xC1000, 0xF4000, 0xFF000, 0x9D000))
            assertThrows(IllegalArgumentException::class.java) { flash.eraseSector(a) }
        val first = plan.changedSectors.first()
        assertThrows(IllegalArgumentException::class.java) { flash.programSector(first, ByteArray(4096)) } // not the plan's data
        assertTrue(chip.erased.isEmpty() && chip.programmed.isEmpty())
        // An FM-1 plan can't be authorized alongside.
        val fm1 = runCatching { FlashWritePlan.create(FlashOperation.FRESH, unit, info, ByteArray(1), FirmwarePackage.sha256(ByteArray(1))) }
        assertTrue(fm1.isFailure)
        flash.authorizeSmk37(null)
    }

    @Test
    fun installsAreRefusedForTheWrongModelBoardOrUnit() {
        val unit = unit()
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "unit")
        val packages = dir("JUKEBOX_SMK37_PACKAGES")
        fun refused(name: String) = assertThrows(IllegalArgumentException::class.java) {
            Smk37WritePlan.install(unit, info, File(packages, name).readBytes())
        }.message
        assertEquals("This package is for the SMK-37 Pro and this keyboard is an SMK-37 Elite.", refused("noterush37.fwsc"))
        assertEquals("This package is for the MKE-P37 and this keyboard is an SMK-37 Elite.", refused("noterush37-mke.fwsc"))
        val fm1 = File(dir("JUKEBOX_SMK37_DUMPS"), "fm1/h1-fm1.fwsc").readBytes()
        assertEquals("This is FM-1 firmware and the device is an SMK-37: FM-1 firmware only goes on an FM-1.",
            assertThrows(IllegalArgumentException::class.java) { Smk37WritePlan.install(unit, info, fm1) }.message)
        // An SMK-37 package can't be planned onto an FM-1's flash.
        val fm1Image = File(dir("JUKEBOX_SMK37_DUMPS"), "fm1/h1-fm1.bin").readBytes()
        assertEquals("This is SMK-37 firmware and the device is an FM-1: SMK-37 firmware only goes on an SMK-37.",
            assertThrows(IllegalArgumentException::class.java) {
                Smk37WritePlan.install(fm1Image, info, File(packages, "noterush37-elite.fwsc").readBytes())
            }.message)
        assertEquals("The unit's ID is unknown.", assertThrows(IllegalArgumentException::class.java) {
            Smk37WritePlan.install(unit, info.copy(uid = null), File(packages, "noterush37-elite.fwsc").readBytes())
        }.message)
    }
}
