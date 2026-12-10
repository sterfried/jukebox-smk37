package pl.ekim.fm1_flasher

enum class FlashOperation {
    MBOOT,
    STOCK_BOOT,
    FIRMWARE,
    FRESH,
    UPDATE,
    RESTORE,
    IMPORT,
    RESTORE_BOOT,
    RESTORE_DATA,
}

/** Owns its bytes: a preview cannot be changed after validation. */
class FlashWritePlan
private constructor(
    val operation: FlashOperation,
    before: ByteArray,
    target: ByteArray,
    val diagnostics: DeviceDiagnostics,
    val inputHash: String,
    val layoutChanges: Boolean,
    private val dataRanges: List<IntRange>,
    internal val resourceRanges: List<IntRange>,
) {
    private val bytes = target.copyOf()
    val beforeHash = FirmwarePackage.sha256(before)
    val targetHash = FirmwarePackage.sha256(bytes)
    val changedSectors: List<Int> =
        (0 until FlashLayout.SIZE step FlashLayout.SECTOR).filter { a ->
            (a until a + FlashLayout.SECTOR).any { before[it] != bytes[it] }
        }

    fun targetImage() = bytes.copyOf()

    fun checkSector(address: Int) {
        require(address % FlashLayout.SECTOR == 0 && address in changedSectors) {
            "Flash sector 0x${address.toString(16)} is outside the authorized changes."
        }
        require(
            when (operation) {
                FlashOperation.MBOOT,
                FlashOperation.STOCK_BOOT -> address in 0 until FlashLayout.BOOT_END
                FlashOperation.FIRMWARE,
                FlashOperation.FRESH,
                FlashOperation.UPDATE,
                FlashOperation.IMPORT,
                FlashOperation.RESTORE -> address in FlashLayout.BOOT_END until FlashLayout.FACTORY
                FlashOperation.RESTORE_BOOT -> address in 0 until FlashLayout.FACTORY
                FlashOperation.RESTORE_DATA -> dataRanges.any { address in it }
            }
        ) {
            "Protected flash sector"
        }
    }

    companion object {
        const val STOCK_V15 = "db1642b2b6fa5c2cccb11ffd13878068bb28601678d3644049f99dc40e7edb8a"

        internal fun create(
            operation: FlashOperation,
            before: ByteArray,
            info: DeviceDiagnostics,
            input: ByteArray,
            inputHash: String,
            backupInfo: DeviceDiagnostics? = null,
            externalResource: FlashResource? = null,
        ): FlashWritePlan {
            require(
                before.size == FlashLayout.SIZE &&
                    info.capacity == FlashLayout.SIZE &&
                    info.chipKey == 0x980F &&
                    info.flashId in setOf(0x856014L, 0xB36014L)
            ) {
                "Unsupported hardware"
            }
            // Firmware for one board never goes on the other (Board): checked before anything else is. An
            // input whose board can't be told is refused by the checks below, with their own reasons.
            val device = Board.ofDevice(before, info.flashId)
            fun match(input: Board?, what: String) = input?.let { Board.requireMatch(device, it, what) }
            when (operation) {
                FlashOperation.MBOOT -> match(
                    runCatching { FlashLayout.bootIdentity(input)?.first }.getOrNull()?.let {
                        if (it == "smk37") Board.SMK37 else if (it == "fm1") Board.FM1 else null
                    }, "m-bootloader")
                FlashOperation.STOCK_BOOT, FlashOperation.FIRMWARE, FlashOperation.FRESH, FlashOperation.UPDATE ->
                    match(runCatching { Board.ofFirmware(FirmwarePackage.inspectAnyBoard(input).identity) }.getOrNull(), "firmware")
                FlashOperation.IMPORT -> match(Board.ofImage(input, info.chipKey), "flash image")
                FlashOperation.RESTORE, FlashOperation.RESTORE_BOOT -> match(Board.ofImage(input, info.chipKey), "backup")
                // A user-data backup is the FM-1's format only.
                FlashOperation.RESTORE_DATA -> match(Board.FM1, "user-data backup")
            }
            // An SMK-37 can carry the FM-1's flash parts, so the chip check above does not tell them apart.
            require(!Smk37.isSmk37Chip(info.flashId) && !Smk37.isSmk37Hardware(before) &&
                !Smk37Layout.analyze(before, info.chipKey).smk37Evidence) {
                "FM-1 write plans do not apply to an SMK-37"
            }
            require(FirmwarePackage.sha256(input) == inputHash) { "Input changed" }
            val analysis = FlashLayout.analyze(before, info.chipKey)
            require(analysis.fm1Evidence && analysis.layoutValid) { "Insufficient FM-1 evidence" }
            val target = before.copyOf()
            var dataRanges = emptyList<IntRange>()
            var resourceRanges = emptyList<IntRange>()
            when (operation) {
                FlashOperation.MBOOT -> FlashLayout.installBoot(before, input).copyInto(target)
                FlashOperation.STOCK_BOOT,
                FlashOperation.FIRMWARE,
                FlashOperation.FRESH,
                FlashOperation.UPDATE -> {
                    val pkg = FirmwarePackage.inspect(input)
                    require(pkg.identity.model == "FM-1")
                    FlashLayout.checkApp(pkg.flashImage, info.chipKey)
                    if (operation == FlashOperation.STOCK_BOOT) {
                        require(pkg.sha256 == STOCK_V15) { "Stock package is not approved" }
                        FlashLayout.checkBoot(pkg.flashImage)
                        pkg.flashImage.copyInto(target, 0, 0, FlashLayout.BOOT_END)
                    } else {
                        require(analysis.bootValid) { "Repair the bootloader first" }
                        require(
                            pkg.flashImage.size in (FlashLayout.BOOT_END + 1)..FlashLayout.FACTORY
                        )
                        if (operation == FlashOperation.FRESH) {
                            target.fill(0xff.toByte(), FlashLayout.BOOT_END, FlashLayout.FACTORY)
                        }
                        pkg.flashImage.copyInto(target, FlashLayout.BOOT_END, FlashLayout.BOOT_END)
                        if (operation == FlashOperation.FRESH) {
                            val nextLayout = FlashLayout.analyze(target, info.chipKey)
                            require(
                                nextLayout.appValid &&
                                    nextLayout.layoutValid &&
                                    nextLayout.fm1Evidence
                            ) {
                                "This firmware layout cannot be safely managed as a record."
                            }
                            for (region in analysis.regions) {
                                if (
                                    region.name in
                                        setOf(
                                            "tools_region_pairings",
                                            "tools_region_calibration",
                                        ) && region in nextLayout.regions
                                )
                                    before.copyInto(target, region.start, region.start, region.end)
                            }
                        }
                        if (operation == FlashOperation.UPDATE) {
                            val nextLayout = FlashLayout.analyze(target, info.chipKey)
                            require(
                                nextLayout.appValid &&
                                    nextLayout.layoutValid &&
                                    nextLayout.regions == analysis.regions
                            ) {
                                "Storage layout changed. Install this version in a new record."
                            }
                            // Keep all bytes outside the explicitly identified application region.
                            val code =
                                analysis.regions.single { it.name == "tools_region_firmware" }
                            before.copyInto(target, code.end, code.end)
                            FlashLayout.checkApp(target, info.chipKey)
                        }
                        if (operation == FlashOperation.FRESH || operation == FlashOperation.UPDATE) {
                            resourceRanges = PackageInstall(pkg, externalResource).applyResources(before, target, info.chipKey,
                                operation == FlashOperation.UPDATE)
                        }
                    }
                }
                FlashOperation.IMPORT -> {
                    require(info.uid != null && analysis.bootValid) { "Cannot verify destination identity and bootloader." }
                    validateImportedImage(input, info.chipKey)
                    input.copyInto(target, FlashLayout.BOOT_END, FlashLayout.BOOT_END, FlashLayout.FACTORY)
                    fun unitAreas(image: ByteArray) = FlashLayout.appTable(image, info.chipKey)
                        .filter { it.attr in setOf(0x12, 0x92) && it.length > 0 && it.name in setOf("BTIF", "USRTRIM") }
                        .groupBy { it.name }.mapValues { it.value.single() }
                    val incoming = unitAreas(input)
                    val current = unitAreas(before)
                    for ((name, area) in current) {
                        val next = incoming[name]
                        require(next != null && next.length == area.length) {
                            "The imported layout cannot preserve this unit’s $name data."
                        }
                        before.copyInto(target, next.address, area.address, area.address + area.length)
                    }
                    for ((name, area) in incoming) {
                        if (name !in current) target.fill(0xff.toByte(), area.address, area.address + area.length)
                    }
                    validateImportedImage(target, info.chipKey)
                }
                FlashOperation.RESTORE_DATA -> {
                    require(
                        info.uid != null &&
                            backupInfo?.uid == info.uid &&
                            backupInfo.flashId == info.flashId &&
                            backupInfo.chipKey == info.chipKey &&
                            backupInfo.capacity == info.capacity
                    ) {
                        "Backup device identity is missing or different"
                    }
                    dataRanges = UserDataBackup.restore(before, info.chipKey, input, target)
                }
                FlashOperation.RESTORE,
                FlashOperation.RESTORE_BOOT -> {
                    require(
                        input.size == FlashLayout.SIZE &&
                            info.uid != null &&
                            backupInfo?.uid == info.uid &&
                            backupInfo.flashId == info.flashId &&
                            backupInfo.chipKey == info.chipKey &&
                            backupInfo.capacity == info.capacity
                    ) {
                        "Backup device identity is missing or different"
                    }
                    require(
                        input
                            .copyOfRange(FlashLayout.FACTORY, FlashLayout.SIZE)
                            .contentEquals(
                                before.copyOfRange(FlashLayout.FACTORY, FlashLayout.SIZE)
                            )
                    ) {
                        "Factory data differs"
                    }
                    val saved = FlashLayout.analyze(input, info.chipKey)
                    require(saved.fm1Evidence && saved.layoutValid && saved.appValid) {
                        "Backup firmware is invalid"
                    }
                    if (operation == FlashOperation.RESTORE_BOOT) FlashLayout.checkBoot(input)
                    else require(analysis.bootValid) { "Retained bootloader is damaged" }
                    val start =
                        if (operation == FlashOperation.RESTORE_BOOT) 0 else FlashLayout.BOOT_END
                    input.copyInto(target, start, start, FlashLayout.FACTORY)
                }
            }
            val next = FlashLayout.analyze(target, info.chipKey)
            val result =
                FlashWritePlan(
                    operation,
                    before,
                    target,
                    info,
                    inputHash,
                    analysis.regions != next.regions,
                    dataRanges,
                    resourceRanges,
                )
            result.changedSectors.forEach(result::checkSector)
            require(
                before
                    .copyOfRange(FlashLayout.FACTORY, FlashLayout.SIZE)
                    .contentEquals(target.copyOfRange(FlashLayout.FACTORY, FlashLayout.SIZE))
            )
            return result
        }
    }
}
