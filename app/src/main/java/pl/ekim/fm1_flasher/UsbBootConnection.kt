package pl.ekim.fm1_flasher

import com.workeffortwaste.protocol.Fm1Protocol
import com.workeffortwaste.protocol.ScsiTransport
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit

// Initialize the selected ROM attachment; verify the RAM loader on a fresh handle.
internal fun connectAfterMidiReboot(
    loader: ByteArray,
    openRom: () -> UsbBootConnection,
    reopen: () -> UsbBootConnection,
    report: (String) -> Unit,
    pause: (Long) -> Unit = Thread::sleep,
): UsbBootConnection {
    require(
        FirmwarePackage.sha256(loader) ==
            "ae0cdf4965cc2438a362e933ccf11d41159322d67f2dc630a61ab84cc58e04d7"
    )
    report("checking recovery inquiry")
    openRom().use { it.requireRom() }
    var jumpError: IOException? = null
    openRom().use { rom ->
        rom.requireRom()
        report("starting the RAM loader")
        rom.uploadRam(loader)
        try {
            rom.jumpToLoader()
        } catch (e: IOException) {
            jumpError = e
        }
    }
    pause(500)
    report("reconnecting and verifying RAM loader")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    var failure: IOException?
    do {
        try {
            val session = reopen()
            try {
                session.verifyLoader()
                return session
            } catch (e: Exception) {
                session.close()
                throw e
            }
        } catch (e: IOException) {
            failure = e
            pause(250)
        }
    } while (System.nanoTime() < deadline)
    throw IOException(
        "RAM loader did not verify: ${failure?.message}. Jump: ${jumpError?.message ?: "acknowledged"}",
        failure,
    )
}

class UsbBootConnection internal constructor(private val transport: ScsiTransport, val attachmentId: Int? = null) :
    RecordFlash, Closeable {
    private val protocol = Fm1Protocol(transport)
    private var writePlan: FlashWritePlan? = null
    /** An SMK-37 plan (Smk37Writer): never at the same time as an FM-1 one. */
    private var smkPlan: Smk37WritePlan? = null
    override var diagnostics: DeviceDiagnostics? = null
        private set

    override val flashId
        get() = requireNotNull(diagnostics).flashId

    override val chipKey
        get() = requireNotNull(diagnostics).chipKey

    companion object {
        private const val LOADER_ADDRESS = 0x01C20000

        internal fun be(value: Int, size: Int) =
            ByteArray(size) { (value ushr (8 * (size - it - 1))).toByte() }

        internal fun writeArgs(address: Int, data: ByteArray) =
            be(address, 4) +
                be(data.size, 2) +
                byteArrayOf(0) +
                Protocol.little(ChipDetector.crc16(data).toLong(), 2)
    }

    internal fun requireRom() {
        require(protocol.identify().needsLoader) {
            "Expected a freshly rebooted WL82 ROM. Power-cycle the FM-1 and reconnect."
        }
    }

    internal fun uploadRam(image: ByteArray) {
        for (offset in image.indices step 512) {
            val block =
                ChipDetector.scramble(image.copyOfRange(offset, minOf(offset + 512, image.size)))
            transport.execute(
                ChipDetector.cdb(0xFB06, writeArgs(LOADER_ADDRESS + offset, block)),
                output = block,
            )
        }
    }

    internal fun jumpToLoader() {
        protocol.response(0xFB08, be(LOADER_ADDRESS, 4) + be(1, 2))
    }

    internal fun verifyLoader() {
        protocol.identify()
        val identity = protocol.response(0xFC40)
        require(
            String(identity, 0, 4) == "MFLR" &&
                java.nio.ByteBuffer.wrap(identity, 8, 4).int == LOADER_ADDRESS
        ) {
            "Unexpected RAM loader. Reconnect the device in normal mode."
        }
        val flash = protocol.probeLoader() // JEDEC, NOR type/capacity, then a full 256-byte sample.
        // The SMK-37's part is let through for reading only: FlashWritePlan accepts FM-1 parts alone.
        require(ChipDetector.classify(flash.id) != FlashChip.UNKNOWN || Smk37.isSmk37Chip(flash.id)) {
            "Unrecognized flash chip ${FlashLayout.hex(flash.id)}"
        }
        val key = protocol.response(0xFC09, be(0xAC6900, 4))
        val chipKey =
            Protocol.uint(ChipDetector.scramble(byteArrayOf(key[5], key[4])), 0, 2).toInt()
        require(identity[12].toInt() and 2 != 0) { "Loader does not report unit identity" }
        val uid = readUnitId()
        diagnostics =
            DeviceDiagnostics(
                flash.id,
                chipKey,
                Recovery.FLASH_SIZE,
                uid,
                String(identity, 4, 3),
                "ROM",
            )
    }

    internal fun readUnitId(): String =
        requireNotNull(DeviceDiagnostics.uid(protocol.response(0xFC42).copyOfRange(0, 8))) {
            "Invalid physical unit ID"
        }

    override fun read(address: Int, length: Int): ByteArray {
        require(address >= 0 && length > 0 && address.toLong() + length <= Recovery.FLASH_SIZE)
        val result = ByteArray(length)
        for (i in result.indices step 256) protocol
            .readFlash((address + i).toLong(), minOf(256, length - i))
            .copyInto(result, i)
        return result
    }

    override fun authorize(plan: FlashWritePlan) {
        require(plan.diagnostics == diagnostics) { "The flash write plan belongs to a different USB session." }
        check(smkPlan == null) { "An SMK-37 write plan is authorized." }
        writePlan = plan
    }

    internal fun authorizeSmk37(plan: Smk37WritePlan?) {
        if (plan != null) {
            require(plan.diagnostics == diagnostics) { "The write plan belongs to a different USB session." }
            check(writePlan == null) { "An FM-1 write plan is authorized." }
        }
        smkPlan = plan
    }

    override fun eraseSector(address: Int) {
        smkPlan?.let { it.checkSector(address); protocol.eraseSector(address.toLong()); return }
        val plan = checkNotNull(writePlan) { "No flash write plan was authorized." }
        plan.checkSector(address)
        if (plan.operation == FlashOperation.MBOOT) protocol.eraseBootSector(address.toLong())
        else protocol.eraseSector(address.toLong())
    }

    override fun programSector(address: Int, data: ByteArray) {
        require(data.size == Recovery.SECTOR_SIZE) { "A flash sector must be 4 KiB." }
        smkPlan?.let { smk ->
            smk.checkSector(address)
            require(data.contentEquals(smk.sector(address))) { "Data differs from the authorized plan." }
            for (i in data.indices step 256) {
                val page = data.copyOfRange(i, i + 256)
                if (page.any { it != 0xff.toByte() }) protocol.writeFlash((address + i).toLong(), page)
            }
            return
        }
        val plan = checkNotNull(writePlan) { "No flash write plan was authorized." }
        plan.checkSector(address)
        for (i in data.indices step 256) {
            val page = data.copyOfRange(i, i + 256)
            if (page.all { it == 0xff.toByte() }) continue
            val offset = (address + i).toLong()
            if (plan.operation == FlashOperation.MBOOT) protocol.writeBootPage(offset, page)
            else protocol.writeFlash(offset, page)
        }
    }

    // M-Flasher restart routine. The watchdog resets the unit before the jump reply on some units.
    override fun restart() {
        val identity = protocol.response(0xFC40)
        val at = java.nio.ByteBuffer.wrap(identity, 8, 4).int
        val address = if (at == 0x01C28000) 0x01C20000 else 0x01C28000
        val program =
            ChipDetector.scramble(
                Protocol.hex(
                    "c4 ff 80 fd c7 01 41 20 c1 60 c1 61 c1 62 c1 63 20 00 60 e0 80 4b 41 60 42 30 21 19 c1 60 20 00 f7 9f"
                )
            )
        transport.execute(ChipDetector.cdb(0xFB06, writeArgs(address, program)), output = program)
        runCatching { protocol.response(0xFB08, be(address, 4) + be(1, 2)) }
    }

    override fun close() {
        (transport as Closeable).close()
    }
}
