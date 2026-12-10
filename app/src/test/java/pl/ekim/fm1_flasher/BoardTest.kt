package pl.ekim.fm1_flasher

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * SMK-37 firmware only on an SMK-37, FM-1 firmware only on an FM-1, on every write path. Images from
 * JUKEBOX_SMK37_DUMPS (the emulator's SMK-37 and FM-1, a real Elite's dump), SMK-37 packages from
 * JUKEBOX_SMK37_PACKAGES. The real Elite has the FM-1's flash part (0x856014), so the chip never decides.
 */
class BoardTest {
    private val fm1Info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "fm1-unit")
    private val smkInfo = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit")

    private fun file(env: String, name: String): File {
        val d = System.getenv(env)
        assumeTrue("$env not set", d != null)
        return File(d!!, name).also { assumeTrue("$name missing", it.exists()) }
    }

    private fun dump(name: String) = file("JUKEBOX_SMK37_DUMPS", name).readBytes()
    private fun smkPackage() = file("JUKEBOX_SMK37_PACKAGES", "noterush37-elite.fwsc").readBytes()
    private fun fm1Package() = dump("fm1/h1-fm1.fwsc")
    private fun fm1Image() = dump("fm1/h1-fm1.bin")
    private fun unit() = dump("unit-elite.bin")

    private val smkOnFm1 = "This is SMK-37 firmware and the device is an FM-1: SMK-37 firmware only goes on an SMK-37."
    private val fm1OnSmk = "This is FM-1 firmware and the device is an SMK-37: FM-1 firmware only goes on an FM-1."

    private fun plan(op: FlashOperation, before: ByteArray, info: DeviceDiagnostics, input: ByteArray) =
        assertThrows(IllegalArgumentException::class.java) {
            FlashWritePlan.create(op, before, info, input, FirmwarePackage.sha256(input), info)
        }.message

    @Test
    fun boardsOfDevicesImagesAndFirmware() {
        assertEquals(Board.SMK37, Board.ofDevice(unit(), 0x856014L)) // the FM-1's flash part, still an SMK-37
        assertEquals(Board.SMK37, Board.ofDevice(dump("h1-elite-fresh.bin"), 0x856014L))
        assertEquals(Board.SMK37, Board.ofDevice(null, Smk37.JEDEC))
        assertEquals(Board.FM1, Board.ofDevice(fm1Image(), 0x856014L))
        val fm1FirmwareOnSmk = fm1Image().also { "trimdat\u0000".toByteArray().copyInto(it, 0xC1224) }
        assertEquals(Board.SMK37, Board.ofDevice(fm1FirmwareOnSmk, 0x856014L))
        assertEquals(Board.SMK37, Board.ofDevice(null, null, FirmwareIdentity("SMK-37 Elite", "702")))
        assertEquals(Board.FM1, Board.ofDevice(null, null, FirmwareIdentity("FM-1", "016")))
        assertNull(Board.ofDevice(null, null, FirmwareIdentity("XYZ", "1")))
        assertEquals(Board.SMK37, Board.ofImage(unit()))
        assertEquals(Board.FM1, Board.ofImage(fm1Image()))
        assertNull(Board.ofImage(ByteArray(FlashLayout.SIZE) { -1 }))
        assertEquals(Board.SMK37, Board.ofFirmware(FirmwarePackage.inspectAnyBoard(smkPackage()).identity))
        assertEquals(Board.FM1, Board.ofFirmware(FirmwarePackage.inspectAnyBoard(fm1Package()).identity))
        assertEquals(Board.SMK37, Board.ofFirmware(FirmwareIdentity("ota-MKE-P37", "016")))
    }

    @Test
    fun smk37FirmwareNeverGoesOnAnFm1() {
        for (op in listOf(FlashOperation.FRESH, FlashOperation.UPDATE, FlashOperation.FIRMWARE, FlashOperation.STOCK_BOOT))
            assertEquals(op.name, smkOnFm1, plan(op, fm1Image(), fm1Info, smkPackage()))
        assertEquals(smkOnFm1.replace("firmware", "flash image"), plan(FlashOperation.IMPORT, fm1Image(), fm1Info, unit()))
        assertEquals(smkOnFm1.replace("firmware", "backup"), plan(FlashOperation.RESTORE, fm1Image(), fm1Info, unit()))
        assertEquals(smkOnFm1.replace("firmware", "backup"), plan(FlashOperation.RESTORE_BOOT, fm1Image(), fm1Info, unit()))
        assertEquals(smkOnFm1.replace("firmware", "flash image"),
            assertThrows(IllegalArgumentException::class.java) { validateImportedImage(unit(), 0x980F) }.message)
    }

    @Test
    fun fm1FirmwareNeverGoesOnAnSmk37() {
        for (op in listOf(FlashOperation.FRESH, FlashOperation.UPDATE, FlashOperation.FIRMWARE, FlashOperation.STOCK_BOOT))
            assertEquals(op.name, fm1OnSmk, plan(op, unit(), smkInfo, fm1Package()))
        assertEquals(fm1OnSmk.replace("firmware", "flash image"), plan(FlashOperation.IMPORT, unit(), smkInfo, fm1Image()))
        assertEquals(fm1OnSmk.replace("firmware", "backup"), plan(FlashOperation.RESTORE, unit(), smkInfo, fm1Image()))
        val fm1Boot = File("src/main/assets/fm1-uboot-2.4.boot").readBytes()
        assertEquals(fm1OnSmk.replace("firmware", "m-bootloader"), plan(FlashOperation.MBOOT, unit(), smkInfo, fm1Boot))
        assertEquals(fm1OnSmk.replace("firmware", "user-data backup"), plan(FlashOperation.RESTORE_DATA, unit(), smkInfo, ByteArray(100)))
        // The SMK-37 restore planner: an FM-1 image is no backup for an SMK-37, nor an SMK-37's for an FM-1.
        assertEquals(fm1OnSmk.replace("firmware", "backup"), assertThrows(IllegalArgumentException::class.java) {
            Smk37RestorePlan.create(unit(), smkInfo, fm1Image(), smkInfo)
        }.message)
        assertEquals(smkOnFm1.replace("firmware", "backup"), assertThrows(IllegalArgumentException::class.java) {
            Smk37RestorePlan.create(fm1Image(), fm1Info, unit(), fm1Info)
        }.message)
    }

    @Test
    fun midiInstallsMatchTheBoardTheRunningFirmwareNames() {
        val untouched = object : MidiConnection {
            override val endpoint = Endpoint(1, "usb", 1)
            override fun send(bytes: ByteArray) = fail("nothing may be sent")
            override fun receive(timeoutMs: Long): ByteArray? = fail("nothing may be read").let { null }
            override fun close() {}
        }
        val session = FlashSession({ _, _ -> untouched }, {})
        val smk = FirmwarePackage.inspectSmk37(smkPackage())
        val fm1 = FirmwarePackage.inspect(fm1Package())
        assertEquals(smkOnFm1, assertThrows(IllegalArgumentException::class.java) {
            session.flash(smk, untouched, FirmwareIdentity("FM-1", "016"))
        }.message)
        assertEquals(fm1OnSmk, assertThrows(IllegalArgumentException::class.java) {
            session.flash(fm1, untouched, FirmwareIdentity("SMK-37 Elite", "702"))
        }.message)
    }

    @Test
    fun theMatchingBoardStillPassesTheBoardCheck() {
        // FM-1 on FM-1 reaches FM-1's own checks (the emulator's package-built boot area fails one of them).
        assertEquals("Repair the bootloader first", plan(FlashOperation.FRESH, fm1Image(), fm1Info, fm1Package()))
        // SMK-37 on SMK-37 reaches the SMK-37 guard: writes there stay off for now.
        assertEquals("FM-1 write plans do not apply to an SMK-37", plan(FlashOperation.FRESH, unit(), smkInfo, smkPackage()))
        // And the SMK-37 restore planner takes the unit's own backup.
        assertTrue(Smk37RestorePlan.create(unit(), smkInfo, unit(), smkInfo).changedSectors.isEmpty())
    }
}
