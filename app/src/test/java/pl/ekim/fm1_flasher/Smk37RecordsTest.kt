package pl.ekim.fm1_flasher

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.workeffortwaste.protocol.ScsiTransport
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * SMK-37 profiles and records in a real library folder, switching through the real USB connection code
 * against a simulated chip loaded with a real Elite's dump (JUKEBOX_SMK37_DUMPS/unit-elite.bin) and the
 * catalog's Elite packages (JUKEBOX_SMK37_ELITE).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Smk37RecordsTest {
    private fun library(): Shelf {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val dir = java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(), "jukebox").toFile()
        return Shelf(ctx, DocumentFile.fromFile(dir))
    }

    private fun env(name: String): File {
        val d = System.getenv(name)
        assumeTrue("$name not set", d != null)
        return File(d!!).also { assumeTrue(it.exists()) }
    }

    private fun unit() = File(env("JUKEBOX_SMK37_DUMPS"), "unit-elite.bin").also { assumeTrue(it.exists()) }.readBytes()
    private fun snoop() = env("JUKEBOX_SMK37_ELITE").listFiles { f -> f.name.startsWith("snoop37") }!!.single().readBytes()
    private fun vector() = env("JUKEBOX_SMK37_ELITE").listFiles { f -> f.name.startsWith("vector37") }!!.single().readBytes()

    @Test
    fun recordsOnlyCopyToAProfileOfTheSameBoard() {
        val store = library()
        val fm1 = store.profile("Pink", "old")
        val fm1b = store.profile("Blue", "new")
        val smk = store.profile("Elite", "smk37", board = "smk37")
        val smkb = store.profile("Elite 2", "smk37", board = "smk37")
        val fm1Record = store.create(fm1, "Live set")
        val smkRecord = store.create(smk, "Snoop")
        assertEquals("An FM-1 record can't go to an SMK-37 profile.",
            "Live set is an FM-1 record: it can only go to another FM-1 profile.",
            assertThrows(IllegalArgumentException::class.java) { store.copyToDevice(smk, fm1Record) }.message)
        assertEquals("Snoop is an SMK-37 record: it can only go to another SMK-37 profile.",
            assertThrows(IllegalArgumentException::class.java) { store.copyToDevice(fm1, smkRecord) }.message)
        assertTrue(store.records(smk).map { it.dir.name } == listOf("Snoop") && store.records(fm1).map { it.dir.name } == listOf("Live set"))
        assertEquals("Live set", store.copyToDevice(fm1b, fm1Record).dir.name)
        assertEquals("Snoop", store.copyToDevice(smkb, smkRecord).dir.name)
        assertThrows(IllegalArgumentException::class.java) { store.duplicateProfile(smk, "Elite copy", "old", "supercolor") }
    }

    /** The loader's side with erase/program into [memory] (as in Smk37WriteTest). */
    private class Chip(val memory: ByteArray) : ScsiTransport, java.io.Closeable {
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
                0xFB01 -> memory.fill(-1, address, address + FlashLayout.SECTOR)
                0xFB04 -> for (i in output.indices) memory[address + i] = (memory[address + i].toInt() and output[i].toInt()).toByte()
                else -> error("Unexpected opcode ${"%04X".format(op)}")
            }
            return data
        }
    }

    @Test
    fun smk37ProfilesStayOutOfTheFm1ListAndFm1ProfilesFileFormatIsUnchanged() {
        val shelf = library()
        val fm1 = shelf.profile("my FM-1", "old")
        val fm1Json = String(shelf.bytes(fm1.dir.findFile("device.json")!!))
        assertFalse(fm1Json.contains("board"))
        val unit = unit()
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit")
        val smk = Smk37Records(shelf).pair("my SMK-37", info, unit, "h1 festival")
        assertEquals("smk37", smk.board)
        assertEquals(listOf("my FM-1"), shelf.profiles().filter { it.board == "fm1" }.map { it.dir.name })
        assertEquals(listOf("my SMK-37"), shelf.profiles().filter { it.board == "smk37" }.map { it.dir.name })
        assertEquals("old", smk.chip) // this Elite carries the FM-1's flash part
        // Pairing again, or pairing an FM-1 profile to it, is refused.
        assertThrows(IllegalArgumentException::class.java) { Smk37Records(shelf).pair("again", info, unit, "x") }
        assertThrows(IllegalStateException::class.java) { shelf.bind(fm1, info) }
    }

    @Test
    fun pairingKeepsTheCurrentSetupAndRecognisesItOnTheKeyboard() {
        val shelf = library()
        val records = Smk37Records(shelf)
        val unit = unit()
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit")
        val p = records.pair("SMK-37 Elite", info, unit, "h1 festival")
        val listing = records.listing(p, info, unit)
        assertEquals(listOf("h1 festival"), listing.records.map { it.first.dir.name })
        assertEquals("h1 festival", listing.current?.dir?.name)
        val save = listing.records.single().second!!
        assertEquals("SMK-37 Elite", save.info.getString("model"))
        assertEquals("SMK-37 Elite_400", save.info.getString("firmware"))
        assertEquals(DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit"), records.saveInfo(save))
        assertArrayEquals(unit, shelf.readSave(save))
        // A changed setting: no exact save, the active record still counts as the one on the keyboard.
        val changed = unit.copyOf().also { it[0x9D010] = 1 }
        assertEquals("h1 festival", records.current(p, info, changed)?.dir?.name)
    }

    @Test
    fun newRecordsAndSwitchesRoundTripThroughTheConnection() {
        val shelf = library()
        val records = Smk37Records(shelf)
        val unit = unit()
        val memory = unit.copyOf()
        val flash = UsbBootConnection(Chip(memory), 12).also { it.verifyLoader() }
        val info = requireNotNull(flash.diagnostics)
        val p = records.pair("SMK-37 Elite", info, unit, "h1 festival")
        val h1 = records.current(p, info, unit)!!

        // A new record from Snoop37: the h1 setup saved first, then installed, then saved into the new record.
        val install = Smk37WritePlan.install(memory.copyOf(), info, snoop())
        val snoopRecord = records.switch(p, info, memory.copyOf(), h1, { shelf.create(p, "Snoop37") }) {
            Smk37Writer.apply(flash, memory.copyOf(), install)
        }
        assertEquals("SMK-37 Elite_900", Smk37Layout.analyze(memory, 0x980F).identity)
        assertEquals(snoopRecord.id, records.current(p, info, memory)?.id)

        // Snoop37 changes a setting; a third record from Vector37.
        memory[0x9D020] = 0x11
        val beforeVector = memory.copyOf()
        val vectorPlan = Smk37WritePlan.install(memory.copyOf(), info, vector())
        records.switch(p, info, memory.copyOf(), records.current(p, info, memory), { shelf.create(p, "Vector37") }) {
            Smk37Writer.apply(flash, memory.copyOf(), vectorPlan)
        }
        // Snoop37's record got its changed setting saved before the switch.
        assertArrayEquals(beforeVector, shelf.readSave(shelf.history(snoopRecord).first()))

        // Back to h1: the unit is the original dump again, byte for byte.
        val h1Save = shelf.history(h1).first()
        val back = records.restorePlan(memory.copyOf(), info, h1, h1Save)
        records.switch(p, info, memory.copyOf(), records.current(p, info, memory), { h1 }) {
            Smk37Writer.apply(flash, memory.copyOf(), back)
        }
        assertArrayEquals(unit, memory)
        assertEquals(h1.id, records.current(p, info, memory)?.id)
        // And to Snoop37 with its saved setting.
        val toSnoop = records.restorePlan(memory.copyOf(), info, snoopRecord, shelf.history(snoopRecord).first())
        records.switch(p, info, memory.copyOf(), h1, { snoopRecord }) { Smk37Writer.apply(flash, memory.copyOf(), toSnoop) }
        assertArrayEquals(beforeVector, memory)
        assertEquals(listOf("h1 festival", "Snoop37", "Vector37"), shelf.records(p).map { it.dir.name })
    }

    @Test
    fun aFailedWriteLeavesNoNewRecordAndTheCurrentSetupSaved() {
        val shelf = library()
        val records = Smk37Records(shelf)
        val unit = unit()
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit")
        val p = records.pair("SMK-37 Elite", info, unit, "h1 festival")
        val changed = unit.copyOf().also { it[0x9D030] = 5 }
        assertThrows(java.io.IOException::class.java) {
            records.switch(p, info, changed, records.current(p, info, changed), { shelf.create(p, "never") }) {
                throw java.io.IOException("unplugged")
            }
        }
        assertEquals(listOf("h1 festival"), shelf.records(p).map { it.dir.name })
        assertArrayEquals(changed, shelf.readSave(shelf.history(shelf.records(p).single()).first()))
    }

    @Test
    fun anotherUnitsRecordIsNotRestored() {
        val shelf = library()
        val records = Smk37Records(shelf)
        val unit = unit()
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit")
        val p = records.pair("SMK-37 Elite", info, unit, "h1 festival")
        val r = shelf.records(p).single()
        val other = info.copy(uid = "another unit")
        assertEquals("Backup device identity is missing or different", assertThrows(IllegalArgumentException::class.java) {
            records.restorePlan(unit, other, r, shelf.history(r).first())
        }.message)
    }
}
