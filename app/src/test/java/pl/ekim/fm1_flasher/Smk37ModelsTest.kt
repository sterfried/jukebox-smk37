package pl.ekim.fm1_flasher

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * SMK-37 identities: M-UPGRADE replies, community packages (JUKEBOX_SMK37_PACKAGES: a folder of SMK-37
 * .fwsc files) and the write paths, which must refuse every SMK-37 package, image and device.
 */
class Smk37ModelsTest {
    private fun reply(name: String) = Protocol.frame(0x11, name.toByteArray().copyOf(27))

    private fun packages(): List<File> {
        val d = System.getenv("JUKEBOX_SMK37_PACKAGES")
        assumeTrue("JUKEBOX_SMK37_PACKAGES not set", d != null)
        return File(d!!).listFiles { f -> f.name.endsWith(".fwsc") }!!.sorted().also { assertTrue(it.isNotEmpty()) }
    }

    private fun dump(name: String): ByteArray {
        val d = System.getenv("JUKEBOX_SMK37_DUMPS")
        assumeTrue("JUKEBOX_SMK37_DUMPS not set", d != null)
        val f = File(d!!, "$name.bin")
        assumeTrue("$name.bin missing", f.exists())
        return f.readBytes()
    }

    @Test
    fun smk37IdentityRepliesParseWithTheSpaceInTheModel() {
        assertEquals(FirmwareIdentity("SMK-37 Elite", "702"), Protocol.identity(reply("SMK-37 Elite_702")))
        assertEquals(FirmwareIdentity("SMK-37 Pro", "016"), Protocol.identity(reply("SMK-37 Pro_016")))
        assertEquals(FirmwareIdentity("MKE-P37", "702"), Protocol.identity(reply("MKE-P37_702")))
        val updater = requireNotNull(Protocol.identity(reply("ota-SMK-37 Elite_016")))
        assertTrue(updater.isLoader)
        assertEquals("SMK-37 Elite", updater.baseModel)
        assertTrue(Smk37Models.isSmk37(updater))
        // FM-1 names unchanged; two spaces or a trailing space are still no identity.
        assertEquals(FirmwareIdentity("FM-1", "016"), Protocol.identity(reply("FM-1_016")))
        assertFalse(Smk37Models.isSmk37(FirmwareIdentity("FM-1", "016")))
        assertNull(Protocol.identity(reply("SMK 37 Elite_702")))
        assertNull(Protocol.identity(reply("SMK-37 _702")))
    }

    @Test
    fun productsMatchTheirOwnModelOnly() {
        val elite = FirmwareIdentity("SMK-37 Elite", "4000401")
        assertTrue(elite.matchesProduct("SMK-37 Elite_4000401"))
        assertTrue(elite.matchesProduct("SMK-37 Elite_400")) // the three-digit family, as for the FM-1
        assertFalse(elite.matchesProduct("SMK-37 Pro_4000401"))
        assertFalse(elite.matchesProduct("FM-1_4000401"))
        assertFalse(FirmwareIdentity("FM-1", "702").matchesProduct("SMK-37 Elite_702"))
        assertTrue(FirmwareIdentity("FM-1", "016").matchesProduct("FM-1_016"))
    }

    @Test
    fun smk37PackagesParseForReadingAndNeverAsFm1() {
        for (file in packages()) {
            val raw = file.readBytes()
            val pkg = FirmwarePackage.inspectSmk37(raw)
            assertTrue(file.name, Smk37Models.isModel(pkg.identity.model))
            FlashLayout.checkApp(pkg.flashImage, 0x980F)
            println("${file.name}: ${pkg.identity}")
            assertThrows(IllegalArgumentException::class.java) { FirmwarePackage.inspect(raw) }
        }
        val names = packages().associate { it.name to FirmwarePackage.inspectSmk37(it.readBytes()).identity.toString() }
        names["noterush37-mke.fwsc"]?.let { assertEquals("MKE-P37_702", it) }
        names["noterush37.fwsc"]?.let { assertEquals("SMK-37 Pro_702", it) }
    }

    @Test
    fun aParsedPackageIsWhatTheEmulatorInstalls() {
        val file = packages().firstOrNull { it.name == "h1-smk37-elite-0.4.1.fwsc" }
        assumeTrue(file != null)
        val pkg = FirmwarePackage.inspectSmk37(file!!.readBytes())
        val installed = dump("h1-elite-fresh")
        val image = pkg.flashImage
        assertArrayEquals(installed.copyOfRange(0x4000, image.size), image.copyOfRange(0x4000, image.size))
    }

    @Test
    fun theUnitsFirmwareIsTheGabbaFestivalBuild() {
        val file = packages().firstOrNull { it.name == "h1-smk37-elite-gabba-festival2.fwsc" }
        assumeTrue(file != null)
        val image = FirmwarePackage.inspectSmk37(file!!.readBytes()).flashImage
        val unit = dump("unit-elite")
        assertEquals(appFingerprint(unit, 0x980F), appFingerprint(image, 0x980F))
    }

    @Test
    fun flashWritePlansRefuseAnSmk37EvenOnAnFm1FlashPart() {
        val unit = dump("unit-elite")
        val info = DeviceDiagnostics(0x856014L, 0x980F, FlashLayout.SIZE, "unit-1")
        val input = ByteArray(1024)
        for (op in listOf(FlashOperation.FRESH, FlashOperation.RESTORE, FlashOperation.IMPORT, FlashOperation.MBOOT)) {
            val e = assertThrows(IllegalArgumentException::class.java) {
                FlashWritePlan.create(op, unit, info, input, FirmwarePackage.sha256(input), info)
            }
            assertEquals(op.name, "FM-1 write plans do not apply to an SMK-37", e.message)
        }
    }

    @Test
    fun midiInstallsRefuseSmk37PackagesAndDevicesBeforeSendingAnything() {
        val file = packages().first()
        val pkg = FirmwarePackage.inspectSmk37(file.readBytes())
        val untouched = object : MidiConnection {
            override val endpoint = Endpoint(1, "usb", 1)
            override fun send(bytes: ByteArray) = fail("nothing may be sent")
            override fun receive(timeoutMs: Long): ByteArray? = fail("nothing may be read").let { null }
            override fun close() {}
        }
        val session = FlashSession({ _, _ -> fail("no reconnect").let { untouched } }, {})
        val e = assertThrows(IllegalArgumentException::class.java) {
            session.flash(pkg, untouched, FirmwareIdentity("FM-1", "016"))
        }
        assertEquals("This is SMK-37 firmware and the device is an FM-1: SMK-37 firmware only goes on an SMK-37.", e.message)
    }
}
