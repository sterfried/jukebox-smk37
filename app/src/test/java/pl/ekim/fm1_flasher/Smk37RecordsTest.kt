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
 * SMK-37 profiles and records go through the FM-1's own switch (switchConnected, backupConnected): a real
 * library folder, the real USB connection code against a simulated chip loaded with a real Elite's dump
 * (JUKEBOX_SMK37_DUMPS/unit-elite.bin), and the catalog's Elite packages (JUKEBOX_SMK37_ELITE).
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
        var restarts = 0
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
                0xFB06, 0xFB08 -> restarts++ // the restart program and its jump
                else -> error("Unexpected opcode ${"%04X".format(op)}")
            }
            return data
        }
    }

    private val running = FirmwareIdentity("SMK-37 Elite", "400")

    private fun connected(memory: ByteArray) = Chip(memory).let { chip -> chip to UsbBootConnection(chip, 12).also { it.verifyLoader() } }

    private fun switch(shelf: Shelf, p: Profile, flash: UsbBootConnection, target: Target, identity: FirmwareIdentity? = running) =
        switchConnected(shelf, p, identity, target, target.smk37?.bytes ?: shelf.readSave(requireNotNull(target.save)), flash) {}

    @Test
    fun smk37ProfilesAreMadeLikeTheFm1sAndKeepTheFm1FileFormat() {
        val shelf = library()
        val fm1 = shelf.profile("my FM-1", "old")
        assertFalse(String(shelf.bytes(fm1.dir.findFile("device.json")!!)).contains("board"))
        val smk = shelf.profile("my SMK-37", "smk37", board = "smk37")
        assertEquals("smk37", shelf.profiles().single { it.dir.name == "my SMK-37" }.board)
        // Made in instrument mode, an SMK-37 profile takes whichever part the unit carries; an FM-1 profile its own.
        assertTrue(shelf.chipMatches(smk, 0x856014L) && shelf.chipMatches(smk, Smk37.JEDEC))
        assertFalse(shelf.chipMatches(fm1, Smk37.JEDEC))
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "smk-unit")
        shelf.bind(smk, info)
        assertThrows(IllegalStateException::class.java) { shelf.bind(fm1, info) }
    }

    @Test
    fun anFm1ProfileRefusesAnSmk37AndTheOtherWayRound() {
        val shelf = library()
        val memory = unit()
        val (_, flash) = connected(memory)
        val fm1 = shelf.profile("my FM-1", "old")
        val record = shelf.create(fm1, "Live set")
        val failure = assertThrows(IllegalStateException::class.java) {
            backupConnected(shelf, fm1, null, record, flash) {}
        }
        assertEquals("This is an SMK-37. Choose an SMK-37 profile.", failure.message)
        assertTrue(shelf.history(record).isEmpty())
        // FM-1 firmware is refused on an SMK-37 profile before anything is written.
        val smk = shelf.profile("Elite", "smk37", board = "smk37")
        val fm1Package = File(env("JUKEBOX_SMK37_DUMPS"), "fm1/h1-fm1.fwsc").also { assumeTrue(it.exists()) }.readBytes()
        val before = memory.copyOf()
        val refused = assertThrows(IllegalStateException::class.java) {
            switch(shelf, smk, flash, Target(newName = "h1", smk37 = Smk37Package("h1", "h1", fm1Package)))
        }
        assertTrue(refused.message!!, refused.message!!.startsWith("No firmware was written."))
        assertArrayEquals(before, memory)
    }

    @Test
    fun aBackupSavesTheSmk37sModelAndPairsTheUnit() {
        val shelf = library()
        val memory = unit()
        val (chip, flash) = connected(memory)
        val p = shelf.profile("Elite", "smk37", board = "smk37")
        val record = shelf.create(p, "h1 festival")
        backupConnected(shelf, p, running, record, flash) {}
        // As on the FM-1: a setup no record knows yet gets a record of its own, named after its firmware.
        val saved = shelf.records(p).single { shelf.history(it).isNotEmpty() }
        val save = shelf.history(saved).single()
        assertEquals("SMK-37 Elite", save.info.getString("model"))
        assertEquals("SMK-37 Elite_400", save.info.getString("product"))
        assertArrayEquals(memory, shelf.readSave(save))
        assertEquals(flash.diagnostics!!.uid, shelf.boundUid(p))
        assertEquals(saved.id, shelf.activeMidiRecord(p, running))
        assertTrue(chip.restarts > 0)
    }

    @Test
    fun newRecordsAndSwitchesRoundTripThroughTheFm1sSwitch() {
        val shelf = library()
        val unit = unit()
        val memory = unit.copyOf()
        val (_, flash) = connected(memory)
        val p = shelf.profile("SMK-37 Elite", "smk37", board = "smk37")

        // The first new record: the setup already on the keyboard is saved into a record of its own first.
        val product = switch(shelf, p, flash, Target(newName = "Snoop37", smk37 = Smk37Package("Snoop37 1.0", "Snoop37", snoop())))
        assertEquals("SMK-37 Elite_900", product)
        assertEquals("SMK-37 Elite_900", Smk37Layout.analyze(memory, 0x980F).identity)
        val (first, snoopRecord) = shelf.records(p).partition { it.dir.name != "Snoop37" }.let { it.first.single() to it.second.single() }
        assertArrayEquals(unit, shelf.readSave(shelf.history(first).single()))
        assertEquals(snoopRecord.id, shelf.activeMidiRecord(p, FirmwareIdentity("SMK-37 Elite", "900")))
        assertEquals("SMK-37 Elite", shelf.history(snoopRecord).single().info.getString("model"))

        // Snoop37 changes a setting; a third record from Vector37 saves that into Snoop37's record first.
        memory[0x9D020] = 0x11
        val beforeVector = memory.copyOf()
        switch(shelf, p, flash, Target(newName = "Vector37", smk37 = Smk37Package("Vector37", "Vector37", vector())),
            FirmwareIdentity("SMK-37 Elite", "900"))
        assertArrayEquals(beforeVector, shelf.readSave(shelf.history(snoopRecord).first()))

        // Back to the first record: the unit is the original dump again, byte for byte.
        val running = FirmwareIdentity("SMK-37 Elite", Smk37Layout.analyze(memory, 0x980F).identity!!.substringAfterLast('_'))
        switch(shelf, p, flash, Target(record = first, save = shelf.latestSave(first)), running)
        assertArrayEquals(unit, memory)
        // And to Snoop37 with its saved setting.
        switch(shelf, p, flash, Target(record = snoopRecord, save = shelf.latestSave(snoopRecord)), this.running)
        assertArrayEquals(beforeVector, memory)
        assertEquals(setOf(first.dir.name, "Snoop37", "Vector37"), shelf.records(p).map { it.dir.name }.toSet())
    }

    @Test
    fun anotherUnitsRecordIsNotRestored() {
        val shelf = library()
        val memory = unit()
        val (_, flash) = connected(memory)
        val p = shelf.profile("Elite", "smk37", board = "smk37")
        val record = shelf.create(p, "borrowed")
        val info = requireNotNull(flash.diagnostics).copy(uid = "another unit")
        shelf.save(record, memory.copyOf().also { it[0x9D040] = 3 }, info, "x", "SMK-37 Elite_400", "", model = "SMK-37 Elite")
        val before = memory.copyOf()
        val failure = assertThrows(IllegalStateException::class.java) {
            switch(shelf, p, flash, Target(record = record, save = shelf.latestSave(record)))
        }
        assertTrue(failure.message!!, failure.message!!.contains("Backup device identity is missing or different"))
        assertArrayEquals(before, memory)
    }
}
