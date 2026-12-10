package pl.ekim.fm1_flasher

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * SMK-37 hardware whatever firmware runs on it (m-bootloader SPEC §8's strong SMK evidence). Images in
 * JUKEBOX_SMK37_DUMPS; its fm1/ folder holds an FM-1 image and package from the emulator (h1-fm1.bin/.fwsc).
 */
class Smk37HardwareTest {
    private val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "unit-1")

    private fun file(name: String): File {
        val d = System.getenv("JUKEBOX_SMK37_DUMPS")
        assumeTrue("JUKEBOX_SMK37_DUMPS not set", d != null)
        return File(d!!, name).also { assumeTrue("$name missing", it.exists()) }
    }

    /** An FM-1 firmware's image on an SMK-37: the unit's calibration record is still there. */
    private fun fm1OnSmk(): ByteArray = file("fm1/h1-fm1.bin").readBytes().also {
        "trimdat\u0000".toByteArray().copyInto(it, 0xC1224)
    }

    @Test
    fun markersOnTheUnitTheEmulatorAndAnFm1() {
        assertEquals(listOf("key calibration record", "m-bootloader calibration copy", "SMK-37 m-bootloader"),
            Smk37.hardwareEvidence(file("unit-elite.bin").readBytes()))
        assertEquals(listOf("key calibration record"), Smk37.hardwareEvidence(file("h1-elite-fresh.bin").readBytes()))
        assertEquals(emptyList<String>(), Smk37.hardwareEvidence(file("fm1/h1-fm1.bin").readBytes()))
    }

    @Test
    fun anFm1FirmwareOnSmk37HardwareIsRefusedForWrites() {
        val image = fm1OnSmk()
        // It does pass for an FM-1 by its firmware: only the hardware marker tells.
        assertTrue(FlashLayout.analyze(image, 0x980F).fm1Evidence)
        val pkg = file("fm1/h1-fm1.fwsc").readBytes()
        // An FM-1 package is refused as the wrong board; anything else hits the SMK-37 write guard.
        for ((op, message) in listOf(
            FlashOperation.FRESH to "This is FM-1 firmware and the device is an SMK-37: FM-1 firmware only goes on an FM-1.",
            FlashOperation.UPDATE to "This is FM-1 firmware and the device is an SMK-37: FM-1 firmware only goes on an FM-1.",
            FlashOperation.MBOOT to "FM-1 write plans do not apply to an SMK-37",
        )) {
            val e = assertThrows(IllegalArgumentException::class.java) {
                FlashWritePlan.create(op, image, info, pkg, FirmwarePackage.sha256(pkg))
            }
            assertEquals(op.name, message, e.message)
        }
        assertFalse(BootloaderOffer.eligible(image, info.flashId))
        assertTrue(Smk37.describe(image, 0x980F, info.flashId).looksLikeSmk37)
    }

    @Test
    fun aRealFm1PassesTheSmk37Guard() {
        val image = file("fm1/h1-fm1.bin").readBytes()
        val pkg = file("fm1/h1-fm1.fwsc").readBytes()
        // The emulator builds the boot area from the package, which FM-1's own boot rule rejects ("Repair the
        // bootloader first"): that check comes after the SMK-37 guard, so reaching it means the guard let it by.
        val outcome = runCatching { FlashWritePlan.create(FlashOperation.FRESH, image, info, pkg, FirmwarePackage.sha256(pkg)) }
        assertNotEquals("FM-1 write plans do not apply to an SMK-37", outcome.exceptionOrNull()?.message)
        assertEquals("Repair the bootloader first", outcome.exceptionOrNull()?.message)
        assertFalse(Smk37.describe(image, 0x980F, info.flashId).looksLikeSmk37)
    }
}
