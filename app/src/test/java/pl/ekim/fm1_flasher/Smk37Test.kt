package pl.ekim.fm1_flasher

import com.workeffortwaste.protocol.ScsiTransport
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * SMK-37 Elite read-only spike. The flash images come from the fm1-emu emulator's SMK-37 (its flash
 * part, JEDEC EB 60 14), saved after installing and booting an Elite package: set JUKEBOX_SMK37_DUMPS
 * to a folder of such .bin files. Without it only the connection tests run, on a blank part.
 */
class Smk37Test {
    /** The RAM loader's side of the JieLi protocol, as an SMK-37 in download mode would answer. */
    private class SmkSession(val memory: ByteArray, val jedec: Long = Smk37.JEDEC) : ScsiTransport {
        val queries = mutableListOf<Int>()

        override fun execute(cdb: ByteArray, inputLength: Int, output: ByteArray): ByteArray {
            val op = if (cdb.size == 6) 0x12 else ((cdb[0].toInt() and 255) shl 8) or (cdb[1].toInt() and 255)
            queries += op
            val data = ByteArray(inputLength)
            if (op != 0x12 && inputLength == 16) cdb.copyInto(data, 0, 0, 2)
            when (op) {
                0x12 -> {
                    "WL82    ".toByteArray().copyInto(data, 8)
                    "UBOOT1.00       ".toByteArray().copyInto(data, 16)
                }
                0xFC40 -> {
                    "MFLR".toByteArray().copyInto(data, 2)
                    java.nio.ByteBuffer.wrap(data, 10, 4).putInt(0x01C20000)
                    data[14] = 2
                }
                0xFC0A -> {
                    data[2] = 3
                    Protocol.little(jedec, 4).copyInto(data, 4)
                }
                0xFD05 -> {
                    val address = java.nio.ByteBuffer.wrap(cdb, 2, 4).int
                    return memory.copyOfRange(address, address + inputLength)
                }
                0xFC09 -> {
                    val encryptedKey = ChipDetector.scramble(Protocol.little(0x980F, 2))
                    data[7] = encryptedKey[0]
                    data[6] = encryptedKey[1]
                }
                0xFC42 -> data[2] = 7
                else -> error("Opcode ${"%04X".format(op)} is not a read")
            }
            return data
        }
    }

    private fun dumps(): List<File> {
        val dir = System.getenv("JUKEBOX_SMK37_DUMPS")
        assumeTrue("JUKEBOX_SMK37_DUMPS not set", dir != null)
        return File(dir!!).listFiles { f -> f.name.endsWith(".bin") }!!.sorted().also { assertTrue(it.isNotEmpty()) }
    }

    @Test
    fun smkFlashPartIsAcceptedAndReadThroughTheLoaderWithoutWrites() {
        val memory = ByteArray(FlashLayout.SIZE) { -1 }.also { "SMK".toByteArray().copyInto(it, 0x9D000) }
        val bus = SmkSession(memory)
        val flash = UsbBootConnection(bus, 12)
        flash.verifyLoader()
        val info = requireNotNull(flash.diagnostics)
        assertEquals(Smk37.JEDEC, info.flashId)
        assertEquals(0x980F, info.chipKey)
        val image = Recovery.readAll(ReadOnlyFlash(flash)) {}
        assertArrayEquals(memory, image)
        // Only identification and 256-byte reads went to the device.
        assertTrue(bus.queries.toSet().all { it in setOf(0x12, 0xFC40, 0xFC0A, 0xFD05, 0xFC09, 0xFC42) })
    }

    @Test
    fun anUnknownFlashPartIsStillRefused() {
        val flash = UsbBootConnection(SmkSession(ByteArray(FlashLayout.SIZE) { -1 }, jedec = 0x126014L), 12)
        val e = assertThrows(IllegalArgumentException::class.java) { flash.verifyLoader() }
        assertEquals("Unrecognized flash chip 0x126014", e.message)
    }

    @Test
    fun readOnlyFlashRefusesEraseAndProgram() {
        val flash = UsbBootConnection(SmkSession(ByteArray(FlashLayout.SIZE) { -1 }), 12).also { it.verifyLoader() }
        val ro = ReadOnlyFlash(flash)
        assertThrows(IllegalStateException::class.java) { ro.eraseSector(0x9D000) }
        assertThrows(IllegalStateException::class.java) { ro.programSector(0x9D000, ByteArray(4096)) }
    }

    @Test
    fun writePlansStillRefuseTheSmk37() {
        val info = DeviceDiagnostics(Smk37.JEDEC, 0x980F, FlashLayout.SIZE, "u")
        val input = ByteArray(1024)
        val e = assertThrows(IllegalArgumentException::class.java) {
            FlashWritePlan.create(FlashOperation.FRESH, ByteArray(FlashLayout.SIZE) { -1 }, info, input, FirmwarePackage.sha256(input))
        }
        assertEquals("Unsupported hardware", e.message)
    }

    @Test
    fun emulatorDumpsAreDescribedAsSmk37AndNotAsFm1() {
        for (file in dumps()) {
            val image = file.readBytes()
            val report = Smk37.describe(image, 0x980F, Smk37.JEDEC)
            println("== ${file.name}\n${Smk37.text(report)}")
            assertTrue(file.name, report.appValid)
            assertTrue(file.name, report.identity!!.startsWith("SMK-37 Elite_"))
            assertTrue(file.name, report.looksLikeSmk37)
            // The FM-1 path must not mistake it for an FM-1, which is what keeps records and writes away.
            assertFalse(file.name, FlashLayout.analyze(image, 0x980F).fm1Evidence)
        }
    }

    @Test
    fun anSmk37OnTheFm1sFlashPartsStillGetsTheReadOnlyDump() {
        // What a real Elite did: an FM-1 flash part, so the chip alone does not say SMK-37.
        for (file in dumps()) for (part in listOf(0x856014L, 0xB36014L)) {
            val memory = file.readBytes()
            val flash = UsbBootConnection(SmkSession(memory, jedec = part), 12).also { it.verifyLoader() }
            val info = requireNotNull(flash.diagnostics)
            assertFalse(Smk37.readOnlyByChip(info.flashId, info.chipKey))
            val image = Recovery.readAll(ReadOnlyFlash(flash)) {}
            // openRecovery's rule: no FM-1 evidence -> read-only dump, never records.
            assertFalse(FlashLayout.analyze(image, info.chipKey).fm1Evidence)
            val report = Smk37.describe(image, info.chipKey, info.flashId)
            assertTrue(file.name, report.looksLikeSmk37)
            assertTrue(Smk37.text(report).contains("FM-1"))
        }
    }

    @Test
    fun theSmk37sOwnPartOrAnotherChipKeyGoesStraightToTheDump() {
        assertTrue(Smk37.readOnlyByChip(Smk37.JEDEC, 0x980F))
        assertTrue(Smk37.readOnlyByChip(0x856014L, 0x1234))
        assertFalse(Smk37.readOnlyByChip(0x856014L, 0x980F))
    }

    @Test
    fun emulatorDumpsReadBackWholeThroughTheConnection() {
        for (file in dumps()) {
            val memory = file.readBytes()
            val flash = UsbBootConnection(SmkSession(memory), 12).also { it.verifyLoader() }
            val image = Recovery.readAll(ReadOnlyFlash(flash)) {}
            assertEquals(platformSha256(memory), platformSha256(image))
        }
    }
}
