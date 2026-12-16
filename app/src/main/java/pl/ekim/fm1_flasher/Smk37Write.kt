package pl.ekim.fm1_flasher

/**
 * Writes to an SMK-37 in download mode: a plan, made and checked from the flash as it was just read, then the
 * writer, which erases and programs that plan's sectors only and reads everything back.
 *
 * What a plan may change ([Smk37WritePlan.allowed]):
 * - INSTALL: the app area (0x4000-0x9D000) only, from an SMK-37 package for this unit's model. Settings,
 *   presets and everything else stay as they are (an install must never blank the presets: m-bootloader
 *   SPEC §5.5).
 * - RESTORE: [Smk37Layout.writable] sectors, from this unit's own dump.
 * Never, in either: the boot head (m-bootloader: SEQ REC download mode stays a way back), calibration and
 * pairings, factory sounds, the last sector (calibration copy, key_mac).
 */
class Smk37WritePlan private constructor(
    val kind: Kind,
    before: ByteArray,
    target: ByteArray,
    val diagnostics: DeviceDiagnostics,
    /** What it writes, for the confirmation: a package's product, or a dump's name. */
    val label: String,
) {
    enum class Kind { INSTALL, RESTORE }

    private val bytes = target.copyOf()
    val beforeHash = platformSha256(before)
    val targetHash = platformSha256(bytes)
    val changedSectors: List<Int> =
        (0 until Smk37Layout.SIZE step Smk37Layout.SECTOR).filter { a ->
            (a until a + Smk37Layout.SECTOR).any { before[it] != bytes[it] }
        }

    fun allowed(address: Int) = Smk37Layout.writable(address) && when (kind) {
        Kind.INSTALL -> address in Smk37Layout.BOOT_END until Smk37Layout.APP_END
        Kind.RESTORE -> true
    }

    fun targetImage() = bytes.copyOf()

    fun sector(address: Int): ByteArray {
        checkSector(address)
        return bytes.copyOfRange(address, address + Smk37Layout.SECTOR)
    }

    fun checkSector(address: Int) {
        require(address % Smk37Layout.SECTOR == 0 && address in changedSectors) {
            "Flash sector ${FlashLayout.hex(address.toLong())} is outside the authorized changes."
        }
        require(allowed(address)) { "Protected flash sector ${FlashLayout.hex(address.toLong())}" }
    }

    companion object {
        private fun common(before: ByteArray, info: DeviceDiagnostics): Board? {
            require(before.size == Smk37Layout.SIZE && info.capacity == Smk37Layout.SIZE && info.chipKey == 0x980F &&
                (ChipDetector.classify(info.flashId) != FlashChip.UNKNOWN || Smk37.isSmk37Chip(info.flashId))) {
                "Unsupported hardware"
            }
            require(info.uid != null) { "The unit's ID is unknown." }
            return Board.ofDevice(before, info.flashId)
        }

        private fun finish(kind: Kind, before: ByteArray, target: ByteArray, info: DeviceDiagnostics, label: String): Smk37WritePlan {
            val plan = Smk37WritePlan(kind, before, target, info, label)
            plan.changedSectors.forEach(plan::checkSector)
            for (a in 0 until Smk37Layout.SIZE step Smk37Layout.SECTOR)
                if (!plan.allowed(a)) check((a until a + Smk37Layout.SECTOR).all { before[it] == target[it] }) { "Protected flash sector" }
            val next = Smk37Layout.analyze(target, info.chipKey)
            check(next.smk37Evidence && next.bootValid) { "The written image would not be a valid SMK-37 image" }
            check(Smk37.isSmk37Hardware(target)) { "The written image would lose the SMK-37's markers" }
            return plan
        }

        /** This unit's own dump back onto it: see [Smk37RestorePlan]. */
        fun restore(before: ByteArray, info: DeviceDiagnostics, backup: ByteArray, backupInfo: DeviceDiagnostics?,
                    label: String = "a dump"): Smk37WritePlan {
            val device = common(before, info)
            Board.requireMatch(device, Board.ofImage(backup, info.chipKey), "backup")
            require(device == Board.SMK37) { "Not an SMK-37" }
            require(
                backupInfo != null && backupInfo.uid == info.uid && backupInfo.flashId == info.flashId &&
                    backupInfo.chipKey == info.chipKey && backupInfo.capacity == info.capacity
            ) { "Backup device identity is missing or different" }
            require(backup.copyOfRange(Smk37Layout.FACTORY, Smk37Layout.SIZE)
                .contentEquals(before.copyOfRange(Smk37Layout.FACTORY, Smk37Layout.SIZE))) { "Factory data differs" }
            require(Smk37Layout.analyze(before, info.chipKey).bootValid) { "Retained bootloader is damaged" }
            require(Smk37Layout.analyze(backup, info.chipKey).smk37Evidence) { "The backup is not a valid SMK-37 image" }
            val target = before.copyOf()
            for (a in 0 until Smk37Layout.SIZE step Smk37Layout.SECTOR)
                if (Smk37Layout.writable(a)) backup.copyInto(target, a, a, a + Smk37Layout.SECTOR)
            return finish(Kind.RESTORE, before, target, info, label)
        }

        /**
         * An SMK-37 package's app area onto this unit. The package must be for this unit's model (its current
         * firmware's), install by its flash image alone (no resource region, no parts sent over MIDI), and fit the
         * app area.
         */
        fun install(before: ByteArray, info: DeviceDiagnostics, raw: ByteArray): Smk37WritePlan {
            val device = common(before, info)
            val pkg = FirmwarePackage.inspectAnyBoard(raw)
            Board.requireMatch(device, Board.ofFirmware(pkg.identity))
            val current = Smk37Layout.analyze(before, info.chipKey)
            require(current.bootValid) { "Retained bootloader is damaged" }
            val model = current.identity?.substringBeforeLast('_')
                ?: error("This SMK-37's model is unknown (no SMK-37 firmware on it): restore one of its dumps instead.")
            require(pkg.identity.model == model) {
                "This package is for the ${pkg.identity.model} and this keyboard is an $model."
            }
            val install = PackageInstall(pkg)
            require(install.resources.isEmpty() && !install.needsMidi) {
                "This package installs more than its flash image (resources or MIDI parts): not supported on the SMK-37 yet."
            }
            val image = pkg.flashImage
            require(image.size in (Smk37Layout.BOOT_END + 1)..Smk37Layout.APP_END) { "The package's image does not fit the app area." }
            FlashLayout.checkApp(image, info.chipKey)
            val target = before.copyOf()
            // The whole app area: the package's image, then erased flash to the area's end.
            target.fill(0xFF.toByte(), Smk37Layout.BOOT_END, Smk37Layout.APP_END)
            image.copyInto(target, Smk37Layout.BOOT_END, Smk37Layout.BOOT_END, image.size)
            val plan = finish(Kind.INSTALL, before, target, info, pkg.identity.toString())
            check(Smk37Layout.analyze(target, info.chipKey).identity == pkg.identity.toString()) {
                "The written image would not name ${pkg.identity}"
            }
            return plan
        }
    }
}

/** The restore planner's earlier name: a [Smk37WritePlan] of kind RESTORE. */
object Smk37RestorePlan {
    fun create(before: ByteArray, info: DeviceDiagnostics, backup: ByteArray, backupInfo: DeviceDiagnostics?) =
        Smk37WritePlan.restore(before, info, backup, backupInfo)
}

/** Applies an [Smk37WritePlan] over its own USB session, as DeviceToolsWriter does for the FM-1. */
internal object Smk37Writer {
    fun apply(flash: UsbBootConnection, before: ByteArray, plan: Smk37WritePlan, report: (Int) -> Unit = {},
              beforeFinalRead: () -> Unit = {}): ByteArray {
        val info = requireNotNull(flash.diagnostics)
        require(info == plan.diagnostics) { "The connected SMK-37 does not match the write plan." }
        require(platformSha256(before) == plan.beforeHash) { "The dump does not match the write plan." }
        val target = plan.targetImage()
        require(platformSha256(target) == plan.targetHash) { "The planned image changed before writing." }
        check(Recovery.readAll(flash) {}.contentEquals(before)) { "The flash changed since it was read: read it again." }
        flash.authorizeSmk37(plan)
        try {
            for ((index, address) in plan.changedSectors.withIndex()) {
                val bytes = plan.sector(address)
                flash.eraseSector(address)
                flash.programSector(address, bytes)
                check(flash.read(address, bytes.size).contentEquals(bytes)) {
                    "Sector ${FlashLayout.hex(address.toLong())} did not verify"
                }
                report((index + 1) * 100 / maxOf(1, plan.changedSectors.size))
            }
        } finally {
            flash.authorizeSmk37(null)
        }
        beforeFinalRead()
        val after = Recovery.readAll(flash) {}
        check(after.contentEquals(target)) { "Full flash verification failed" }
        return after
    }
}
