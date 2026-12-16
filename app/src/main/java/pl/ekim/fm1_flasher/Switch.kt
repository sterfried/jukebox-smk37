package pl.ekim.fm1_flasher

import android.app.*
import android.content.*
import android.hardware.usb.*
import android.media.midi.MidiManager
import android.os.*
import com.workeffortwaste.protocol.FirmwareIdentity as BackupIdentity
import java.util.concurrent.Executors

data class Target(
    val record: Record? = null,
    val save: Save? = null,
    val release: Release? = null,
    val newName: String = "",
    val update: Boolean = false,
    val imported: ImportedImage? = null,
    /** An SMK-37 package for a new record (from the SMK-37 firmware lists), in place of [release]. */
    val smk37: Smk37Package? = null,
)

/** An SMK-37 firmware package, checked against its list's SHA-256 when it was saved. */
data class Smk37Package(val title: String, val family: String, val bytes: ByteArray)

/** "FM-1" or "SMK-37": the profile's kind of device, for messages. */
internal val Profile.deviceName get() = if (board == "smk37") "SMK-37" else "FM-1"

class Instrument(private val ctx: Context) {
    fun recoveryDevice() = bootDevices().singleOrNull()?.takeIf { midi.devices().isEmpty() }

    fun recoveryStillAttached(attachmentId: Int) = bootDevices().any { it.deviceId == attachmentId }

    companion object {
        @Volatile private var verifiedLoaderId: Int? = null
    }

    private val usb = ctx.getSystemService(UsbManager::class.java)
    val midi =
        AndroidMidi(ctx.getSystemService(MidiManager::class.java), Handler(Looper.getMainLooper()))

    private fun <T> query(link: MidiConnection, packet: ByteArray, timeout: Long, parse: (ByteArray) -> T?): T? {
        link.send(packet)
        val end = SystemClock.elapsedRealtime() + timeout
        while (true) {
            val remaining = end - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            val reply = link.receive(remaining) ?: return null
            parse(reply)?.let { return it }
        }
    }

    internal fun backupLabel(link: MidiConnection, id: FirmwareIdentity, vendor: Int, product: Int): String? =
        BackupIdentity.query(
            includeLegacyEditor = vendor == 0x1209 && product == 1,
            knownMUpgradeIdentity = id.toString(),
            probeBuildCode = { false }, // Upstream reserves this probe for Pocket AMP.
        ) { packet, parse -> query(link, packet, 2000, parse) }.editorLabel

    fun identify(link: MidiConnection): FirmwareIdentity {
        repeat(3) {
            val standard = query(link, Protocol.identityQuery, 1200, Protocol::identity) ?: return@repeat
            if (Smk37Models.isSmk37(standard) && !standard.isLoader) return standard
            require(standard.model == "FM-1") { "Connect an FM-1 or SMK-37 running in instrument mode." }
            if (standard.version.length != 3) return standard
            val extended = query(link, Protocol.frame(0x11, byteArrayOf(1)), 450, Protocol::identity)
            return extended?.takeIf {
                it.model == standard.model && it.version.startsWith(standard.version)
            } ?: standard
        }
        error("The connected MIDI device did not identify as an FM-1 or SMK-37.")
    }

    fun single() = midi.devices().singleOrNull()

    private fun bootDevices() = usb.deviceList.values.filter(ChipDetector::supports)

    fun enter(
        shelf: Shelf,
        profile: Profile,
        port: UsbMidi,
        identity: FirmwareIdentity,
        report: (String) -> Unit,
    ): Pair<UsbBootConnection, String?> {
        val prompt = Transfer.recovery
        val name = profile.dir.name.orEmpty()
        val device = profile.deviceName
        val smk37 = profile.board == "smk37"
        var label: String? = null
        var sent = false
        var requestedReboot = false
        var changed = false
        try {
            if (single()?.endpoint == port.endpoint) midi.open(port).use { link ->
                val current = identify(link)
                if (current != identity) { changed = true; return@use }
                // (The editor label queries are the FM-1's.)
                if (!smk37) {
                    report("reading firmware label")
                    label = backupLabel(link, identity, port.usb.vendorId, port.usb.productId)
                }
                report("waiting for the $device to enter download mode…")
                requestedReboot = true
                link.send(Protocol.hex("F0 22 24 35 7D F7"))
                sent = true
            }
        } catch (e: Exception) {
            prompt.checkCancelled()
            if (e is InterruptedException) throw e
        }
        check(!changed) { "Instrument changed. Reconnect and choose its profile." }
        // Close MIDI before polling USB, even if the reboot interrupted the send.
        var recovered = if (requestedReboot) prompt.awaitAutomatic(::recoveryDevice) else null
        var rejected: Int? = null
        var reason = ""
        val expected = shelf.boundUid(profile)
        while (true) {
            prompt.checkCancelled()
            val device = recovered ?: run {
                report("waiting for the $device to enter download mode…")
                prompt.awaitManual(
                    { recoveryDevice()?.takeUnless { it.deviceId == rejected } },
                ) { missing ->
                    reason + (if (missing) "Still waiting for the $device in download mode.\n\n" else "") +
                        "The $device didn’t enter download mode automatically. If m-bootloader is installed, " +
                        "turn the $device off, then turn it back on while holding ${if (smk37) "SEQ REC" else "REC"}. " +
                        "Tap proceed when it’s ready."
                }
            }
            recovered = null
            prompt.phase = RecoveryPhase.CONNECTING
            val flash = openRecovery(device, report)
            try {
                prompt.checkCancelled()
                val info = requireNotNull(flash.diagnostics)
                val owner = shelf.profileFor(info)
                if ((expected != null && expected != info.uid) ||
                    (owner != null && owner.dir.uri != profile.dir.uri)) {
                    reason = "This isn’t $name. Reconnect the correct unit.\n\n"
                    rejected = flash.attachmentId ?: device.deviceId
                    sent = false
                    flash.close()
                    continue
                }
                if (expected == null) {
                    check(shelf.chipMatches(profile, info.flashId)) { "The chip differs from the selected profile." }
                    prompt.phase = RecoveryPhase.PAIR
                    report("Pair this unpaired unit (${info.uid}) with $name and continue?")
                    while (!prompt.paired) {
                        prompt.checkCancelled()
                        if (recoveryDevice()?.deviceId != flash.attachmentId) break
                        Thread.sleep(150)
                    }
                    if (recoveryDevice()?.deviceId != flash.attachmentId) {
                        prompt.paired = false
                        prompt.phase = RecoveryPhase.MANUAL
                        sent = false
                        flash.close()
                        continue
                    }
                }
                prompt.finishWait()
                return flash to label.takeIf { sent && !prompt.usedManual }
            } catch (e: Exception) { flash.close(); throw e }
        }
    }

    private fun awaitPackageMidi(
        previous: Endpoint?,
        wait: RecoveryWait,
        accept: (FirmwareIdentity) -> Boolean,
        report: (String) -> Unit,
    ): Pair<UsbMidi, FirmwareIdentity> {
        report("waiting for the FM-1 to reconnect over MIDI…")
        wait.phase = RecoveryPhase.MIDI_RECONNECT
        try {
            return waitFor(PACKAGE_MIDI_RECONNECT_MS, "The FM-1 did not reconnect over USB MIDI within five minutes.") {
                wait.checkCancelled()
                val port = single()?.takeUnless { it.endpoint == previous } ?: return@waitFor null
                if (usb.deviceList.values.singleOrNull()?.deviceId != port.usb.deviceId) return@waitFor null
                val identity = runCatching {
                    midi.open(port).use { link ->
                        val basic = query(link, Protocol.identityQuery, 1200, Protocol::identity)
                        if (basic?.model == "FM-1" && basic.version.length == 3 && !accept(basic)) {
                            query(link, Protocol.frame(0x11, byteArrayOf(1)), 800, Protocol::identity) ?: basic
                        } else basic
                    }
                }.getOrNull() ?: return@waitFor null
                if (accept(identity)) port to identity else null
            }
        } finally {
            wait.finishWait()
        }
    }

    internal fun completePackage(
        shelf: Shelf,
        profile: Profile,
        plan: PackageInstall,
        before: ByteArray,
        info: DeviceDiagnostics,
        first: RecordFlash,
        soundPack: SoundPack?,
        loomBank: LoomBank?,
        loomResource: FlashResource?,
        vnlBank: VnlBank?,
        shrubPresets: Pair<ShrubPresetBank, String>?,
        presetsLoaded: (Int) -> Unit,
        report: (String) -> Unit,
    ): ByteArray {
        val wait = Transfer.recovery
        val firmware = plan.firmware
        val expected = firmware.identity.toString()
        val productMatches: (FirmwareIdentity) -> Boolean = { it.matchesProduct(expected) }
        // The flash read in download mode tells the board even when the running firmware names another.
        Board.requireMatch(Board.ofDevice(before, info.flashId), Board.ofFirmware(firmware.identity))
        check(usb.deviceList.values.size == 1) { "Connect only the FM-1 while installing this package." }
        Transfer.stage(when {
            plan.needsMidi -> TransferStep.MIDI
            soundPack != null || loomBank != null || vnlBank != null -> TransferStep.BANK
            else -> TransferStep.PRESETS
        })
        report("restarting the FM-1 to finish installing")
        first.restart()
        (first as? AutoCloseable)?.close()
        var (port, identity) = awaitPackageMidi(null, wait, productMatches, report)
        var btVerified = false
        if (plan.needsMidi) {
            val installed = FlashSession(
                reconnect = { previous, loader ->
                    val (next, _) = awaitPackageMidi(previous, wait, { id ->
                        if (loader) id.baseModel == "FM-1" && id.isLoader else productMatches(id)
                    }, report)
                    midi.open(next)
                },
                report = report,
                validate = { endpoint ->
                    val attached = single()
                    check(attached?.endpoint == endpoint && usb.deviceList.values.size == 1) {
                        "The FM-1 USB MIDI connection changed during installation."
                    }
                },
                expectedLoaderVersion = "900",
            ).flash(firmware, midi.open(port), firmware.identity)
            val next = single() ?: error("The FM-1 disconnected after the updater finished.")
            port = next
            identity = installed
            if (plan.needsBluetoothCheck) {
                report("verifying the firmware’s Bluetooth component")
                btVerified = midi.open(port).use { link ->
                    val status = runCatching { EditorMidi(link).request(1, timeout = 2500, attempts = 3) }.getOrNull()
                    val n = status?.size ?: 0
                    status != null && n >= 10 && status[n - 10] == 0x58.toByte() && status[n - 9] == 1.toByte() &&
                        status[n - 8] == 1.toByte() && status[n - 7] == 0x43.toByte() &&
                        status[n - 6] == 2.toByte() && status[n - 3] == 0x59.toByte()
                }
            }
        }
        if (soundPack != null || loomBank != null || vnlBank != null) Transfer.stage(TransferStep.BANK)
        if (soundPack != null) {
            report("checking the sound pack slots")
            midi.open(port).use { soundPack.install(EditorMidi(it), before, report) }
        }
        if (loomBank != null) {
            report("checking the LOOM-8 sample bank")
            midi.open(port).use { loomBank.install(EditorMidi(it), before, report) }
        }
        if (vnlBank != null) {
            if (plan.needsMidi || !vnlBank.matches(before)) {
                midi.open(port).use { link ->
                    check(identify(link).matchesProduct(expected)) { "The connected firmware changed before the sample bank install." }
                    vnlBank.install(link, report)
                }
                Transfer.completedLabel(TransferStep.BANK, "sample bank uploaded")
            } else {
                Transfer.completedLabel(TransferStep.BANK, "sample bank already installed")
            }
        }
        if (shrubPresets != null) {
            Transfer.stage(TransferStep.PRESETS)
            val (bank, version) = shrubPresets
            val count = midi.open(port).use { link ->
                bank.install(link, version, checkConnection = {
                    check(single()?.endpoint == port.endpoint && usb.deviceList.values.size == 1) {
                        "The FM-1 USB MIDI connection changed while loading presets."
                    }
                }, report = report)
            }
            if (count == 0) Transfer.completedLabel(TransferStep.PRESETS, "existing presets kept")
            presetsLoaded(count)
        }
        Transfer.stage(TransferStep.VERIFY)
        // Re-enter download mode so the saved record contains the actual installed flash.
        val confirmed = midi.open(port).use(::identify)
        check(confirmed.sameAs(identity) || confirmed.matchesProduct(expected)) { "The FM-1 changed after the updater." }
        val finalFlash = enter(shelf, profile, port, confirmed, report).first
        finalFlash.use { verifiedFlash ->
            try {
                val (afterInfo, after) = readVerifiedFlash(shelf, profile, confirmed, verifiedFlash) {
                    report(it.replace("current record", "installed firmware").replace("checking backup", "verifying the full flash"))
                }
                report("verifying the installed firmware components")
                check(afterInfo == info) { "The FM-1 hardware identity changed during installation." }
                check(after.copyOfRange(0, FlashLayout.BOOT_END).contentEquals(before.copyOfRange(0, FlashLayout.BOOT_END)) &&
                    after.copyOfRange(FlashLayout.FACTORY, FlashLayout.SIZE)
                        .contentEquals(before.copyOfRange(FlashLayout.FACTORY, FlashLayout.SIZE))) {
                    "The updater changed the bootloader or factory area."
                }
                check(appFingerprint(after, info.chipKey) == appFingerprint(before, info.chipKey)) {
                    "The installed application differs from the verified firmware."
                }
                plan.checkMidiComponents(after, btVerified)
                check((plan.resources + listOfNotNull(loomResource)).all { resource ->
                    resource.bytes.indices.all { after[resource.start + it] == resource.bytes[it] }
                }) { "The full flash readback did not match the installed firmware resources." }
                soundPack?.verifyFlash(after)
                loomBank?.verifyFlash(after)
                check(vnlBank == null || vnlBank.matches(after)) { "The VNL-1 sample bank did not verify on the FM-1." }
                verifiedFlash.restart()
                return after
            } catch (e: Exception) {
                runCatching { verifiedFlash.restart() }
                throw e
            }
        }
    }

    internal fun awaitBootloaderStartup(expected: FirmwareIdentity): Pair<UsbMidi, FirmwareIdentity> =
        waitFor(20_000, "The FM-1 did not restart into its previous firmware after the bootloader install.") {
            val port = single() ?: return@waitFor null
            val running = runCatching { midi.open(port).use(::identify) }.getOrNull() ?: return@waitFor null
            check(running.sameAs(expected)) { "A different firmware answered after the bootloader restart." }
            verifiedLoaderId = null
            port to running
        }

    fun openRecovery(device: UsbDevice, report: (String) -> Unit): UsbBootConnection {
        fun openSession(expected: UsbDevice?): UsbBootConnection {
            val current =
                bootDevices().singleOrNull()
                    ?: throw java.io.IOException("Waiting for one recovery USB interface.")
            require(expected == null || expected.deviceId == current.deviceId) {
                "Recovery device changed before RAM upload."
            }
            ensurePermission(current)
            return UsbBootConnection(
                com.workeffortwaste.protocol.BotTransport(
                    com.workeffortwaste.AndroidUsb.open(usb, current)
                ), current.deviceId
            )
        }
        if (device.deviceId == verifiedLoaderId) {
            val session = openSession(device)
            try { session.verifyLoader(); return session } catch (e: Exception) {
                session.close()
                // The loader started earlier no longer answers (its session was closed): only a replug helps.
                verifiedLoaderId = null
                throw java.io.IOException("This device’s download-mode session has ended. Unplug it, then plug it back in download mode.", e)
            }
        }
        val loader = ctx.assets.open("mflr-loader-a.bin").use { it.readBytes() }
        return connectAfterMidiReboot(
            loader,
            { openSession(device) },
            { openSession(null) },
            report,
        ).also { verifiedLoaderId = it.attachmentId }
    }

    private fun ensurePermission(device: UsbDevice) {
        if (!usb.hasPermission(device)) {
            val intent = Intent("app.jukebox.fm1.USB_ACCESS").setPackage(ctx.packageName)
            val pending =
                PendingIntent.getBroadcast(
                    ctx,
                    device.deviceId,
                    intent,
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            usb.requestPermission(device, pending)
            waitFor(45000, "USB access was not granted. Reconnect the device and allow access.") {
                check(bootDevices().singleOrNull()?.deviceId == device.deviceId) {
                    "Device disconnected"
                }
                true.takeIf { usb.hasPermission(device) }
            }
        }
        check(bootDevices().singleOrNull()?.deviceId == device.deviceId && midi.devices().isEmpty())
    }

    private fun <T : Any> waitFor(ms: Long, failure: String, poll: () -> T?): T {
        val end = SystemClock.elapsedRealtime() + ms
        do {
            poll()?.let {
                return it
            }
            Thread.sleep(180)
        } while (SystemClock.elapsedRealtime() < end)
        error(failure)
    }
}

enum class RecoveryPhase { NONE, AUTOMATIC, MANUAL, CONNECTING, PAIR, BOOTLOADER, BACKUP_DESTINATION, MIDI_RECONNECT }

internal enum class BootloaderChoice { INSTALL, IGNORE, IGNORE_ALWAYS }

internal object BootloaderOffer {
    const val ASSET = "fm1-uboot-2.4.boot"
    const val HASH = "677ae52a11721b1811b2688b45f6f0cfae51882810e0a4f4b409da08ce5b49e4"
    // Official FM-1 V15 and V16 boot payloads, respectively.
    private val stock = setOf(
        "730e54f0a439f58d147be4364ad21e19566945ada9d3a7bbc8371dce5068d3ef",
        "b88747cb72afc554d6ca078594a89f4fdcea5a74d26345b633f8e2524e7e3415",
    )

    fun eligible(image: ByteArray, id: Long): Boolean {
        if (ChipDetector.classify(id) == FlashChip.UNKNOWN) return false
        // Never the FM-1's m-bootloader on SMK-37 hardware, whatever firmware it runs.
        if (Smk37.isSmk37Hardware(image)) return false
        return runCatching {
            FlashLayout.checkBoot(image)
            val boot = FlashLayout.storedBoot(image)
            FlashLayout.bootIdentity(boot) == null && FirmwarePackage.sha256(boot) in stock
        }.getOrDefault(false)
    }
}

internal data class BackupDestination(val record: Record? = null, val newName: String = "")
internal data class BackupPrompt(val title: String, val records: List<Record>, val suggestedName: String, val reservedName: String, val existingNames: List<String>)

class RecoveryWait {
    @Volatile var usedManual = false
        private set
    @Volatile var phase = RecoveryPhase.NONE
        set(value) { if (value == RecoveryPhase.MANUAL) usedManual = true; field = value }
    @Volatile private var proceedRequested = false
    @Volatile var manualMessage = ""
        private set
    @Volatile var paired = false
    @Volatile var cancelled = false
    @Volatile private var bootloaderChoice: BootloaderChoice? = null

    @Volatile internal var backupPrompt: BackupPrompt? = null
        private set
    @Volatile private var backupDestination: BackupDestination? = null

    @Synchronized
    internal fun chooseBackup(destination: BackupDestination) {
        if (phase == RecoveryPhase.BACKUP_DESTINATION && backupDestination == null && !cancelled)
            backupDestination = destination
    }

    internal fun awaitBackup(prompt: BackupPrompt, attached: () -> Boolean): BackupDestination {
        backupDestination = null
        backupPrompt = prompt
        phase = RecoveryPhase.BACKUP_DESTINATION
        try {
            while (true) {
                checkCancelled()
                check(attached()) { "FM-1 disconnected before the backup was saved." }
                backupDestination?.let { return it }
                Thread.sleep(100)
            }
        } finally {
            phase = RecoveryPhase.NONE
            backupPrompt = null
        }
    }

    @Synchronized
    internal fun chooseBootloader(choice: BootloaderChoice) {
        if (phase == RecoveryPhase.BOOTLOADER && bootloaderChoice == null && !cancelled) {
            bootloaderChoice = choice
        }
    }

    internal fun awaitBootloaderChoice(attached: () -> Boolean, report: (String) -> Unit): BootloaderChoice {
        bootloaderChoice = null
        report("waiting for an m-bootloader decision…")
        phase = RecoveryPhase.BOOTLOADER
        val deadline = SystemClock.elapsedRealtime() + 120_000
        try {
            while (true) {
                checkCancelled()
                check(attached()) { "FM-1 disconnected before the bootloader decision." }
                bootloaderChoice?.let { return it }
                check(SystemClock.elapsedRealtime() < deadline) { "The bootloader prompt timed out." }
                Thread.sleep(100)
            }
        } finally {
            phase = RecoveryPhase.NONE
        }
    }

    fun <T : Any> awaitAutomatic(
        find: () -> T?,
        clock: () -> Long = SystemClock::elapsedRealtime,
        pause: (Long) -> Unit = Thread::sleep,
    ): T? {
        val end = clock() + 5000
        phase = RecoveryPhase.AUTOMATIC
        while (true) {
            checkCancelled()
            find()?.let { return it }
            val remaining = end - clock()
            if (remaining <= 0) return null
            pause(minOf(150, remaining))
        }
    }

    @Synchronized
    fun proceed() {
        if (phase == RecoveryPhase.MANUAL && !cancelled) proceedRequested = true
    }

    fun <T : Any> awaitManual(
        find: () -> T?,
        pause: (Long) -> Unit = Thread::sleep,
        prompt: (Boolean) -> String,
    ): T {
        proceedRequested = false
        manualMessage = prompt(false)
        phase = RecoveryPhase.MANUAL
        while (true) {
            checkCancelled()
            if (proceedRequested) {
                proceedRequested = false
                find()?.let { return it }
                manualMessage = prompt(true)
            }
            pause(150)
        }
    }

    fun checkCancelled() {
        if (cancelled) throw java.util.concurrent.CancellationException()
    }
    @Synchronized fun cancel() {
        if (phase != RecoveryPhase.NONE) cancelled = true
    }
    @Synchronized fun finishWait() {
        checkCancelled()
        phase = RecoveryPhase.NONE
    }
}

// Browsing owns the verified USB session until a transfer claims it once.
/** [board]: "fm1" or "smk37", from the flash read; [smk37Model]: an SMK-37's model, from its firmware. */
class RecoveryUnit(connection: UsbBootConnection, val imageHash: String, val board: String = "fm1",
                   val smk37Model: String? = null) : java.io.Closeable {
    val attachment = requireNotNull(connection.attachmentId)
    val info = requireNotNull(connection.diagnostics)
    private val idle = java.util.concurrent.atomic.AtomicReference<UsbBootConnection?>(connection)

    fun claim(currentAttachment: Int?, pairedUid: String?): UsbBootConnection {
        require(currentAttachment == attachment && pairedUid != null && pairedUid == info.uid) {
            "Recovery unit changed. Reopen recovery mode."
        }
        val flash = checkNotNull(idle.getAndSet(null)) { "Recovery session ended. Reopen recovery mode." }
        try {
            check(flash.readUnitId() == pairedUid) { "Physical unit changed. Reopen recovery mode." }
            return flash
        } catch (e: Exception) {
            flash.close()
            throw e
        }
    }

    override fun close() { idle.getAndSet(null)?.close() }
}

internal const val STARTING_WRITE = "starting device write…"
internal const val PACKAGE_MIDI_RECONNECT_MS = 5 * 60_000L
internal const val FLASH_VERIFIED = "saving the verified record"

internal sealed interface TransferMilestone {
    data class BackupVerified(val backup: OutgoingBackup) : TransferMilestone
    data class FlashVerified(val product: String, val usedMidi: Boolean = false) : TransferMilestone
    data class BackupOnlySaved(val product: String?) : TransferMilestone
    data class BootloaderOnlyVerified(val product: String?, val attachmentId: Int? = null) : TransferMilestone
}

internal enum class TransferAction(val title: String, val completion: String) {
    SWITCH("switching records", "Record loaded and verified."),
    BACKUP("backing up record", "Backup saved and verified."),
    BOOTLOADER("installing m-bootloader", "m-bootloader 2.4 installed and verified."),
}

object Transfer {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile
    var running = false
        private set

    @Volatile
    var message = ""
        private set

    @Volatile var recovery = RecoveryWait()
        private set
    @Volatile internal var milestone: TransferMilestone? = null
        private set
    @Volatile internal var progress = TransferProgress.forAction(TransferAction.SWITCH)
        private set

    internal fun stage(step: TransferStep) { progress = progress.at(step) }
    internal fun addStep(before: TransferStep, step: TransferStep) { progress = progress.add(before, step) }
    internal fun completedLabel(step: TransferStep, label: String) {
        progress = progress.copy(completedLabels = progress.completedLabels + (step to label))
    }

    internal fun advance(next: TransferMilestone) {
        when (next) {
            is TransferMilestone.BackupVerified -> CabinetSession.backupVerified(next.backup)
            is TransferMilestone.FlashVerified -> CabinetSession.flashVerified()
            is TransferMilestone.BackupOnlySaved, is TransferMilestone.BootloaderOnlyVerified -> stage(TransferStep.RECONNECT)
        }
        milestone = next
    }
    @Volatile var result: String? = null
    @Volatile internal var shrubPresetsInstalled = false
    @Volatile internal var action = TransferAction.SWITCH
        private set

    @Synchronized
    internal fun launch(ctx: Context, action: TransferAction, detail: String? = null, block: ((String) -> Unit) -> Unit) {
        check(!running)
        this.action = action
        recovery = RecoveryWait()
        progress = TransferProgress.forAction(action)
        running = true
        milestone = null
        result = null
        shrubPresetsInstalled = false
        message = "preparing"
        val app = ctx.applicationContext
        try {
            app.startForegroundService(Intent(app, TransferService::class.java))
        } catch (e: Exception) {
            running = false
            throw e
        }
        worker.execute {
            val power = app.getSystemService(PowerManager::class.java)
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jukebox:switch")
            try {
                lock.acquire(20 * 60 * 1000L)
                block { status -> message = status }
                result = action.completion
            } catch (e: java.util.concurrent.CancellationException) {
                result = if (milestone == null) "Backup cancelled. No firmware was written."
                    else "Switch cancelled."
            } catch (e: Exception) {
                ErrorLog.record(app, action.title, message, e, detail)
                result =
                    "Stopped while $message.\n${e.message ?: "Transfer interrupted."}\n\nDetails are available in settings → error log."
            } finally {
                if (lock.isHeld) lock.release()
                running = false
                app.stopService(Intent(app, TransferService::class.java))
            }
        }
    }
}

class TransferService : Service() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("transfer", "Record switches", NotificationManager.IMPORTANCE_LOW)
        )
        val ui =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, Jukebox::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        startForeground(
            1,
            Notification.Builder(this, "transfer")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("jukebox")
                .setContentText("Switching records. Keep the device connected.")
                .setContentIntent(ui)
                .setOngoing(true)
                .build(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onBind(intent: Intent?) = null
}

fun switchRecord(
    shelf: Shelf,
    profile: Profile,
    instrument: Instrument,
    port: UsbMidi?,
    identity: FirmwareIdentity?,
    recoveryUnit: RecoveryUnit?,
    target: Target,
    report: (String) -> Unit,
) {
    val prepared = target.release?.let { Catalog(shelf).prepareInstall(it, target.update, report) }
    val pkg = prepared?.bytes
    val packageInstall = prepared?.install
    val shrubPresets = prepared?.shrubPresets
    var shrubPresetsLoaded = 0
    val soundPack = prepared?.soundPack
    val loomBank = prepared?.loomBank
    val vnlBank = prepared?.vnlBank
    val loomResource = prepared?.loomResource
    var loomUpload = loomBank
    if (prepared != null && (soundPack != null || loomBank != null || vnlBank != null || shrubPresets != null)) {
        runCatching { Catalog(shelf).recordPreparedInstaller(prepared.install.firmware) }
    }
    if (packageInstall?.needsMidi == true) Transfer.addStep(TransferStep.VERIFY, TransferStep.MIDI)
    if (soundPack != null || loomBank != null || vnlBank != null)
        Transfer.addStep(TransferStep.VERIFY, TransferStep.BANK)
    if (shrubPresets != null) Transfer.addStep(TransferStep.VERIFY, TransferStep.PRESETS)
    val saved = target.save?.let(shelf::readSave)
    val input = pkg ?: target.smk37?.bytes ?: target.imported?.bytes ?: requireNotNull(saved)
    if (target.record == null)
        require(profile.dir.findFile(validName(target.newName)) == null) {
            "Record name already exists."
        }
    val (connection, label) = connectForTransfer(shelf, profile, instrument, port, identity, recoveryUnit, report)
    val wait = Transfer.recovery
    val initialIdentity = identity.takeUnless { wait.usedManual }
    var activeFlash: UsbBootConnection? = connection
    try {
        switchConnected(
            shelf, profile, initialIdentity, target, input, connection, label,
            milestone = Transfer::advance,
            chooseBootloader = initialIdentity?.let {
                { wait.awaitBootloaderChoice(
                    { instrument.recoveryDevice()?.deviceId == connection.attachmentId }, report,
                ) }
            },
            restartAfterBootloader = initialIdentity?.let { before ->
                {
                    report("checking startup after installing m-bootloader")
                    connection.restart()
                    activeFlash = null
                    connection.close()
                    val (endpoint, running) = instrument.awaitBootloaderStartup(before)
                    instrument.enter(shelf, profile, endpoint, running, report).first.also {
                        activeFlash = it
                    }
                }
            },
            chooseBackup = { prompt -> wait.awaitBackup(prompt) {
                instrument.recoveryDevice()?.deviceId == connection.attachmentId
            } },
            externalResource = loomResource,
            checkPackage = { image ->
                if (target.update) {
                    soundPack?.checkUpdate(image)
                    loomUpload = loomBank?.withUserSamples(image)
                }
            },
            stage = Transfer::stage,
            planBootloader = { Transfer.addStep(TransferStep.WRITE, TransferStep.BOOTLOADER) },
            finishPackage = packageInstall?.takeIf {
                it.needsMidi || soundPack != null || loomBank != null || vnlBank != null || shrubPresets != null
            }?.let { install ->
                { first, intended, info ->
                    instrument.completePackage(
                        shelf, profile, install, intended, info, first, soundPack, loomUpload, loomResource, vnlBank,
                        shrubPresets, { shrubPresetsLoaded = it }, report,
                    )
                }
            },
            report = report,
        )
        Transfer.shrubPresetsInstalled = shrubPresetsLoaded > 0
    } finally {
        activeFlash?.close()
    }
}

private fun connectForTransfer(
    shelf: Shelf,
    profile: Profile,
    instrument: Instrument,
    port: UsbMidi?,
    identity: FirmwareIdentity?,
    recoveryUnit: RecoveryUnit?,
    report: (String) -> Unit,
): Pair<UsbBootConnection, String?> {
    Transfer.stage(TransferStep.CONNECT)
    report("connecting to flash memory")
    return if (recoveryUnit == null) {
        instrument.enter(shelf, profile, requireNotNull(port), requireNotNull(identity), report)
    } else {
        report("checking physical unit on the open recovery connection")
        recoveryUnit.claim(instrument.recoveryDevice()?.deviceId, shelf.boundUid(profile)) to null
    }
}

internal fun backupRecord(
    shelf: Shelf,
    profile: Profile,
    instrument: Instrument,
    port: UsbMidi?,
    identity: FirmwareIdentity?,
    recoveryUnit: RecoveryUnit?,
    record: Record,
    report: (String) -> Unit,
) {
    val (connection, label) = connectForTransfer(shelf, profile, instrument, port, identity, recoveryUnit, report)
    connection.use {
        Transfer.stage(TransferStep.BACKUP)
        backupConnected(
            shelf, profile, identity.takeUnless { Transfer.recovery.usedManual }, record, it, label,
            Transfer::advance,
            chooseBackup = { prompt -> Transfer.recovery.awaitBackup(prompt) {
                instrument.recoveryDevice()?.deviceId == connection.attachmentId
            } },
            report = report,
        )
    }
}

interface RecordFlash : RecoveryFlash {
    val diagnostics: DeviceDiagnostics?

    fun authorize(plan: FlashWritePlan)

    fun restart()
}

private fun readVerifiedFlash(
    shelf: Shelf,
    profile: Profile,
    identity: FirmwareIdentity?,
    flash: RecordFlash,
    report: (String) -> Unit,
): Pair<DeviceDiagnostics, ByteArray> {
    val info = requireNotNull(flash.diagnostics)
    require(info.chipKey == 0x980F && info.capacity == FlashLayout.SIZE)
    val bound = shelf.boundUid(profile)
    check(bound == null || bound == info.uid) { "This ${profile.deviceName} belongs to another profile." }
    checkNotNull(info.uid) { "The ${profile.deviceName} did not report a physical unit ID." }
    report("reading current record")
    val before = Recovery.readAll(flash) { report("reading current record · $it%") }
    report("checking backup")
    check(Recovery.readAll(flash) { report("checking backup · $it%") }.contentEquals(before)) {
        "The two backup reads differ."
    }
    // SMK-37 firmware only on an SMK-37 profile, FM-1 firmware only on an FM-1 one: the flash read decides.
    val board = Board.ofDevice(before, info.flashId)
    if (profile.board == "smk37") {
        check(board == Board.SMK37) { "This is not an SMK-37. Choose its own profile." }
        require(Smk37Layout.analyze(before, info.chipKey).bootValid) { "The SMK-37's boot area does not verify." }
    } else {
        check(board != Board.SMK37) { "This is an SMK-37. Choose an SMK-37 profile." }
        if (identity == null) require(FlashLayout.analyze(before, info.chipKey).fm1Evidence) {
            "Recovery flash does not identify a supported FM-1."
        }
    }
    return info to before
}

internal fun backupConnected(
    shelf: Shelf,
    profile: Profile,
    identity: FirmwareIdentity?,
    record: Record,
    flash: RecordFlash,
    liveLabel: String? = null,
    milestone: (TransferMilestone) -> Unit = {},
    chooseBackup: ((BackupPrompt) -> BackupDestination)? = null,
    report: (String) -> Unit,
) {
    var saved = false
    try {
        val (info, image) = readVerifiedFlash(shelf, profile, identity, flash, report)
        check(shelf.records(profile).any { it.id == record.id }) { "The selected record no longer exists." }
        shelf.bind(profile, info)
        val current = identifyCurrentRecord(shelf, profile, identity, info, image, liveLabel)
        val product = current.product
        val destination = prepareBackupDestination(shelf, profile, current, chooseBackup)
        report("saving verified backup")
        val backedUp = saveCurrentRecord(shelf, profile, current, image, info, liveLabel, destination)
        rememberActive(shelf, profile, info, backedUp, current.fingerprint, product, current.title, current.family)
        saved = true
        milestone(TransferMilestone.BackupOnlySaved(product.takeIf { it.isNotBlank() }))
        report("restarting instrument")
        flash.restart()
    } catch (e: Exception) {
        if (!saved) {
            runCatching { flash.restart() }
            throw e
        }
        throw IllegalStateException("Backup saved and verified. The FM-1 restart could not be confirmed.", e)
    }
}

private data class CurrentRecord(
    val record: Record?,
    val title: String,
    val product: String,
    val family: String,
    val suggestedName: String,
    val fingerprint: String,
    val candidates: List<Record>,
)

private fun identifyCurrentRecord(
    shelf: Shelf,
    profile: Profile,
    identity: FirmwareIdentity?,
    info: DeviceDiagnostics,
    before: ByteArray,
    liveLabel: String?,
): CurrentRecord {
    val prefs = shelf.ctx.getSharedPreferences("sessions", 0)
    val uid = requireNotNull(info.uid)
    val fingerprint = appFingerprint(before, info.chipKey)
    val records = shelf.records(profile)
    val labels = shelf.PackageLabels()
    val histories = records.associateWith { runCatching { shelf.history(it) }.getOrDefault(emptyList()) }
    val portable = shelf.activeLink(profile)?.takeIf { it.optString("unit id") == uid }
    val rememberedId = portable?.optString("id") ?: prefs.getString("$uid.active", null)
    val rememberedCode = portable?.optString("code") ?: prefs.getString("$uid.code", null)
    val hash = platformSha256(before)
    val exactMatches = histories.mapNotNull { (record, history) ->
        history.firstOrNull {
            it.info.optString("unit id").equals(uid, true) &&
                it.info.optString("sha256").equals(hash, true) &&
                runCatching { shelf.readSave(it) }.isSuccess
        }?.let { record to labels.recognize(it) }
    }
    val exact = exactMatches.singleOrNull()
    val linked = records.singleOrNull { it.id == rememberedId }?.takeIf {
        portable?.optBoolean("pending") != true && !prefs.contains("$uid.pending") &&
            rememberedCode != null && rememberedCode == fingerprint
    }
    val linkedTitle = portable?.optString("title") ?: prefs.getString("$uid.title", null)
        ?: linked?.let { histories[it]?.firstOrNull()?.let(labels::recognize)?.label }
    val linkedProduct = portable?.optString("product") ?: prefs.getString("$uid.product", null)
    val competingRecord = linked != null && histories.any { (record, history) ->
        record.id != linked?.id && history.any {
            it.info.optString("app fingerprint") == fingerprint ||
                (!linkedTitle.isNullOrBlank() && labels.recognize(it).label.equals(linkedTitle, true)) ||
                (!linkedProduct.isNullOrBlank() && it.info.optString("product") == linkedProduct &&
                    it.info.optString("app fingerprint").isBlank() &&
                    runCatching { appFingerprint(shelf.readSave(it), info.chipKey) == fingerprint }.getOrDefault(false))
        }
    }
    val previous = exact?.first ?: linked?.takeUnless { competingRecord || exactMatches.isNotEmpty() }
    val previousTitle = (linkedTitle?.takeIf { linked != null && linked.id == previous?.id }
        ?: exact?.second?.label)
        ?.takeUnless { it.isBlank() || it.matches(Regex("FM-1_[0-9]+")) }
    val identified = if (previousTitle == null)
        shelf.PackageLabels().match(fingerprint, info.chipKey)
    else null
    val productBefore = identity?.toString() ?: exact?.second?.info?.optString("product")?.takeIf { it.isNotBlank() } ?: previous?.let { portable?.optString("product") ?: prefs.getString("$uid.product", null) } ?: "unknown firmware"
    val catalog = Catalog(shelf)
    val exactTitle = exactMatches.map { it.second.label }.distinctBy { it.lowercase() }.singleOrNull()
    val sourceTitle = previousTitle ?: liveLabel?.takeIf { titleWithoutVersion(it) != it }
        ?: identified?.first ?: exactTitle
        ?: catalog.titleForProduct(productBefore) ?: liveLabel ?: productBefore
    val family = (exact?.second?.info?.optString("family") ?: previous?.let { portable?.optString("family") ?: prefs.getString("$uid.family", null) })?.takeIf { it.isNotBlank() }
        ?: identified?.second.orEmpty()
    val name = if (records.isEmpty()) {
        family.takeIf { it.isNotBlank() } ?: liveLabel?.let(::titleWithoutVersion)
            ?: catalog.nameForProduct(productBefore)
            ?: sourceTitle.takeUnless { it == "unknown firmware" }?.let(::titleWithoutVersion).orEmpty()
    } else "Saved $sourceTitle"
    val hasVersion = Regex("""(?i)\s+v?\d[\w.+_-]*$""").containsMatchIn(sourceTitle)
    val candidates = if (hasVersion) histories.filterValues { history ->
        history.any { labels.recognize(it).label.equals(sourceTitle, ignoreCase = true) }
    }.keys.toList() else emptyList()
    return CurrentRecord(previous, sourceTitle, productBefore, family, name, fingerprint, candidates)
}

private fun prepareBackupDestination(
    shelf: Shelf, profile: Profile, current: CurrentRecord,
    chooseBackup: ((BackupPrompt) -> BackupDestination)?, reservedName: String = "",
): BackupDestination {
    (current.record ?: current.candidates.singleOrNull())?.let { return BackupDestination(record = it) }
    val suggest = { title: String ->
        suggestRecordName(title) { profile.dir.findFile(it) != null || it.equals(reservedName, true) }
    }
    if (chooseBackup == null) return BackupDestination(newName = suggest(current.suggestedName))
    val choice = chooseBackup(BackupPrompt(current.title, current.candidates, suggest(titleWithoutVersion(current.title)), reservedName,
        profile.dir.listFiles().mapNotNull { it.name }))
    if (choice.record != null) {
        check(current.candidates.any { it.id == choice.record.id }) { "Backup destination changed." }
    } else {
        val name = validName(choice.newName)
        check(!name.equals(reservedName, true) && shelf.records(profile).none { it.dir.name.equals(name, true) }) {
            "A record with this name already exists."
        }
    }
    return choice
}

private fun saveCurrentRecord(
    shelf: Shelf, profile: Profile, current: CurrentRecord, image: ByteArray,
    info: DeviceDiagnostics, liveLabel: String?, destination: BackupDestination,
): Record {
    val record = destination.record ?: shelf.create(profile, destination.newName)
    shelf.save(record, image, info, current.title, current.product, current.family, liveLabel, saveModel(profile, image))
    return record
}

/** The sidecar's "model": the FM-1's, or an SMK-37's own (from its firmware). */
internal fun saveModel(profile: Profile, image: ByteArray) =
    if (profile.board == "smk37") Smk37.identity(image)?.substringBeforeLast('_') ?: "SMK-37" else "FM-1"

private fun rememberActive(
    shelf: Shelf, profile: Profile, info: DeviceDiagnostics, record: Record,
    code: String, product: String, title: String, family: String, pending: Boolean = false,
) {
    shelf.setActiveLink(profile, org.json.JSONObject().put("unit id", info.uid)
        .put("id", record.id).put("code", code).put("product", product)
        .put("title", title).put("family", family).put("pending", pending))
    if (!pending) {
        val uid = requireNotNull(info.uid)
        check(shelf.ctx.getSharedPreferences("sessions", 0).edit()
            .putLong("$uid.used.${record.id}", System.currentTimeMillis())
            .remove("$uid.pending").commit()) { "Could not finish marking the active record." }
    }
}

private fun bootloaderPlan(shelf: Shelf, before: ByteArray, info: DeviceDiagnostics): FlashWritePlan {
    val payload = shelf.ctx.assets.open(BootloaderOffer.ASSET).use { it.readBytes() }
    return FlashWritePlan.create(FlashOperation.MBOOT, before, info, payload, BootloaderOffer.HASH)
}

private fun writeBootloader(
    flash: RecordFlash,
    info: DeviceDiagnostics,
    before: ByteArray,
    plan: FlashWritePlan,
    report: (String) -> Unit,
    beforeVerify: () -> Unit = {},
) {
    report("installing m-bootloader 2.4")
    flash.authorize(plan)
    DeviceToolsWriter.apply(
        flash, info, before, plan,
        { report("installing m-bootloader 2.4 · $it%") },
        beforeFinalRead = {
            beforeVerify()
            report("verifying m-bootloader and the full flash")
        },
    )
}

internal fun installBootloaderOnly(
    shelf: Shelf,
    profile: Profile,
    instrument: Instrument,
    port: UsbMidi?,
    identity: FirmwareIdentity?,
    recoveryUnit: RecoveryUnit?,
    report: (String) -> Unit,
) {
    val (connection, label) = connectForTransfer(shelf, profile, instrument, port, identity, recoveryUnit, report)
    connection.use {
        Transfer.stage(TransferStep.BACKUP)
        installBootloaderConnected(
            shelf, profile, identity.takeUnless { Transfer.recovery.usedManual }, it, label,
            milestone = { Transfer.advance(it.copy(attachmentId = connection.attachmentId)) },
            stage = Transfer::stage,
            chooseBackup = { prompt -> Transfer.recovery.awaitBackup(prompt) {
                instrument.recoveryDevice()?.deviceId == connection.attachmentId
            } },
            report = report,
        )
    }
}

internal fun installBootloaderConnected(
    shelf: Shelf,
    profile: Profile,
    identity: FirmwareIdentity?,
    flash: RecordFlash,
    liveLabel: String? = null,
    milestone: (TransferMilestone.BootloaderOnlyVerified) -> Unit = {},
    stage: (TransferStep) -> Unit = {},
    chooseBackup: ((BackupPrompt) -> BackupDestination)? = null,
    report: (String) -> Unit,
) {
    var writing = false
    var verified = false
    try {
        val (info, before) = readVerifiedFlash(shelf, profile, identity, flash, report)
        val installed = FlashLayout.analyze(before, info.chipKey).bootloader
        check(installed == null) { "$installed is already installed." }
        check(BootloaderOffer.eligible(before, info.flashId)) {
            "The FM-1 does not have a recognized stock V15 or V16 bootloader."
        }
        val plan = bootloaderPlan(shelf, before, info)
        shelf.bind(profile, info)
        val current = identifyCurrentRecord(shelf, profile, identity, info, before, liveLabel)
        val destination = prepareBackupDestination(shelf, profile, current, chooseBackup)
        report("saving verified backup")
        val record = saveCurrentRecord(shelf, profile, current, before, info, liveLabel, destination)
        rememberActive(shelf, profile, info, record, current.fingerprint, current.product, current.title, current.family, pending = true)
        writing = true
        stage(TransferStep.BOOTLOADER)
        writeBootloader(flash, info, before, plan, report) { stage(TransferStep.VERIFY) }
        verified = true
        rememberActive(shelf, profile, info, record, current.fingerprint, current.product, current.title, current.family)
        val product = current.product.takeIf { it.matches(Regex("FM-1_[0-9]+")) }
        milestone(TransferMilestone.BootloaderOnlyVerified(product))
        if (product != null) {
            val uid = requireNotNull(info.uid)
            check(shelf.ctx.getSharedPreferences("sessions", 0).edit()
                .putString("$uid.active", record.id)
                .putString("$uid.code", current.fingerprint)
                .putString("$uid.product", product)
                .putString("$uid.title", current.title)
                .putString("$uid.family", current.family)
                .putLong("$uid.used.${record.id}", System.currentTimeMillis())
                .remove("$uid.pending")
                .commit()) { "The verified record could not be marked as current." }
        }
        report("restarting instrument")
        flash.restart()
    } catch (e: Exception) {
        if (!writing) {
            runCatching { flash.restart() }
            throw e
        }
        val message = if (verified) "m-bootloader verified. The original full backup is saved."
            else "The m-bootloader write did not verify. The original full backup is saved."
        throw IllegalStateException("$message ${e.message.orEmpty()}", e)
    }
}

internal fun switchConnected(
    shelf: Shelf,
    profile: Profile,
    identity: FirmwareIdentity?,
    target: Target,
    input: ByteArray,
    flash: RecordFlash,
    liveLabel: String? = null,
    milestone: (TransferMilestone) -> Unit = {},
    chooseBootloader: (() -> BootloaderChoice)? = null,
    restartAfterBootloader: (() -> RecordFlash)? = null,
    chooseBackup: ((BackupPrompt) -> BackupDestination)? = null,
    externalResource: FlashResource? = null,
    checkPackage: ((ByteArray) -> Unit)? = null,
    finishPackage: ((RecordFlash, ByteArray, DeviceDiagnostics) -> ByteArray)? = null,
    stage: (TransferStep) -> Unit = {},
    planBootloader: () -> Unit = {},
    report: (String) -> Unit,
): String {
    val prefs = shelf.ctx.getSharedPreferences("sessions", 0)
    val smk37 = profile.board == "smk37"
    val isPackage = target.release != null || target.smk37 != null
    var writing = false
    var verified = false
    var installingBootloader = false
    try {
        if (target.imported != null) require(
            target.record == null && target.save == null && !isPackage && !target.update && target.newName.isNotBlank()
        )
        // An SMK-37 takes its own records' saves and SMK-37 packages; an FM-1 never takes an SMK-37 package.
        if (smk37) require(target.release == null && target.imported == null && !target.update) {
            "An SMK-37 only takes SMK-37 firmware and its own records."
        } else require(target.smk37 == null) { "SMK-37 firmware only goes on an SMK-37." }
        stage(TransferStep.BACKUP)
        val (info, before) = readVerifiedFlash(shelf, profile, identity, flash, report)
        val uid = requireNotNull(info.uid)
        report("preparing the record switch")
        shelf.bind(profile, info)
        val current = identifyCurrentRecord(shelf, profile, identity, info, before, liveLabel)
        val previous = current.record
        val family = current.family
        if (target.update)
            require(
                previous?.id == target.record?.id &&
                    family == target.release?.name &&
                    family.isNotEmpty()
            ) {
                "Update requires the active record and its original firmware family."
            }
        checkPackage?.invoke(before)
        val destination = prepareBackupDestination(shelf, profile, current, chooseBackup, target.newName)
        val metadata = target.save?.info
        val savedInfo =
            metadata?.let {
                DeviceDiagnostics(
                    it.getString("flash").removePrefix("0x").toLong(16),
                    it.getString("chip key").removePrefix("0x").toInt(16),
                    FlashLayout.SIZE,
                    it.getString("unit id").lowercase(),
                )
            }
        val copiedFromAnotherUnit = savedInfo != null && !savedInfo.uid.equals(uid, true) &&
            target.record?.let(shelf::allowsCrossDeviceLoad) == true
        val importing = target.imported != null || copiedFromAnotherUnit
        val bootPrefs = shelf.ctx.getSharedPreferences("bootloader-offers", 0)
        val bootPlan = if (
            chooseBootloader != null && restartAfterBootloader != null &&
            !bootPrefs.getBoolean(uid, false) && BootloaderOffer.eligible(before, info.flashId)
        ) {
            when (chooseBootloader()) {
                BootloaderChoice.IGNORE -> null
                BootloaderChoice.IGNORE_ALWAYS -> {
                    check(bootPrefs.edit().putBoolean(uid, true).commit()) { "Could not save the bootloader preference." }
                    null
                }
                BootloaderChoice.INSTALL -> {
                    planBootloader()
                    bootloaderPlan(shelf, before, info)
                }
            }
        } else null
        val firmwareBefore = bootPlan?.targetImage() ?: before
        // The SMK-37's own plan: an install writes the app area only; a restore needs this unit's own save.
        val smk37Plan = if (!smk37) null else if (target.smk37 != null) Smk37WritePlan.install(before, info, input)
            else Smk37WritePlan.restore(before, info, input, savedInfo, target.record?.dir?.name ?: "a backup")
        val plan = if (smk37) null else
            FlashWritePlan.create(
                if (target.update) FlashOperation.UPDATE
                else if (isPackage) FlashOperation.FRESH
                else if (importing) FlashOperation.IMPORT else FlashOperation.RESTORE,
                firmwareBefore,
                info,
                input,
                platformSha256(input),
                savedInfo,
                externalResource,
            )
        if (target.update && plan != null) {
            val region =
                FlashLayout.analyze(before, info.chipKey).regions.single {
                    it.name == "tools_region_firmware"
                }
            require(
                !plan.layoutChanges &&
                    plan.changedSectors.all {
                        (it >= region.start && it + FlashLayout.SECTOR <= region.end) ||
                            plan.resourceRanges.any { range -> it in range && it + FlashLayout.SECTOR - 1 in range }
                    }
            ) {
                "This update changes the storage layout. Create a new record instead."
            }
        }
        report("saving verified backup")
        val outgoing = saveCurrentRecord(shelf, profile, current, before, info, liveLabel, destination)
        rememberActive(shelf, profile, info, outgoing, current.fingerprint, current.product, current.title, current.family, pending = true)
        val backup = OutgoingBackup(uid, platformSha256(before))
        val firmwareFlash = if (bootPlan != null) {
            installingBootloader = true
            writing = true
            milestone(TransferMilestone.BackupVerified(backup))
            stage(TransferStep.BOOTLOADER)
            writeBootloader(flash, info, before, bootPlan, report)
            checkNotNull(restartAfterBootloader).invoke().also {
                check(it.diagnostics == info) { "The FM-1 hardware identity changed after restart." }
            }
        } else flash
        val title = target.release?.title ?: target.smk37?.title ?: target.imported?.title ?: target.save!!.label
        val newFamily = target.release?.name ?: target.smk37?.family ?: target.imported?.family ?: metadata!!.optString("family")
        val product =
            target.release?.product?.ifBlank { FirmwarePackage.productPrefix(input) }
                ?: target.smk37?.let { FirmwarePackage.inspectAnyBoard(input).identity.toString() }
                ?: target.imported?.product ?: metadata!!.optString("product", metadata.optString("firmware"))
        check(prefs.edit().putString("$uid.pending", target.record?.id.orEmpty()).commit())
        if (bootPlan == null) milestone(TransferMilestone.BackupVerified(backup))
        installingBootloader = false
        stage(TransferStep.WRITE)
        report(STARTING_WRITE)
        writing = true
        val readback = if (smk37Plan != null) {
            val connection = firmwareFlash as? UsbBootConnection ?: error("The SMK-37 is written over its USB connection only.")
            Smk37Writer.apply(connection, before, smk37Plan, { report("loading and verifying · $it%") }) {
                stage(TransferStep.VERIFY)
                report("verifying the full flash")
            }
        } else {
            val fm1Plan = requireNotNull(plan)
            firmwareFlash.authorize(fm1Plan)
            DeviceToolsWriter.apply(
                firmwareFlash,
                info,
                firmwareBefore,
                fm1Plan,
                { report("loading and verifying · $it%") },
                beforeFinalRead = {
                    if (finishPackage == null) stage(TransferStep.VERIFY)
                    report("verifying the full flash")
                },
            )
            if (finishPackage == null) fm1Plan.targetImage()
            else finishPackage(firmwareFlash, fm1Plan.targetImage(), info)
        }
        verified = true
        val dest = target.record ?: shelf.create(profile, target.newName)
        milestone(TransferMilestone.FlashVerified(product, usedMidi = finishPackage != null))
        report(FLASH_VERIFIED)
        if (isPackage || importing) shelf.save(dest, readback, info, title, product, newFamily, model = saveModel(profile, readback))
        check(
            prefs
                .edit()
                .putLong("$uid.used.${dest.id}", System.currentTimeMillis())
                .putString("$uid.active", dest.id)
                .putString("$uid.code", appFingerprint(readback, info.chipKey))
                .putString("$uid.product", product)
                .putString("$uid.title", title)
                .putString("$uid.family", newFamily)
                .remove("$uid.pending")
                .commit()
        )
        rememberActive(shelf, profile, info, dest, appFingerprint(readback, info.chipKey),
            product, title, newFamily)
        report("restarting instrument")
        stage(TransferStep.RECONNECT)
        if (finishPackage == null) firmwareFlash.restart()
        return product
    } catch (e: Exception) {
        if (installingBootloader) throw IllegalStateException(
            "The firmware switch stopped during the m-bootloader step. The original full backup is saved. " +
                (e.message ?: "Check the device before retrying."),
            e,
        )
        if (!writing) {
            runCatching { flash.restart() }
            if (e is java.util.concurrent.CancellationException) throw e
            throw IllegalStateException("No firmware was written. ${e.message ?: "Could not prepare the switch."}", e)
        }
        if (verified) {
            runCatching { flash.restart() }
            throw IllegalStateException("Flash verified. ${e.message ?: "Could not finish the switch."}", e)
        }
        val message = if (e is java.util.concurrent.CancellationException)
            "Installation cancelled while waiting for the FM-1."
        else e.message ?: "Flash verification did not finish."
        throw IllegalStateException("$message The outgoing backup is saved.", e)
    }
}
