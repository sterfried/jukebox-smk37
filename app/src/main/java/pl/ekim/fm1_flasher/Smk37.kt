package pl.ekim.fm1_flasher

/**
 * M-VAVE SMK-37 Elite, read-only spike: recognise the unit in download mode, read its whole flash
 * and describe what is on it. Nothing here erases or programs: the write paths stay FM-1 only
 * (FlashWritePlan accepts only the FM-1's flash parts) and [ReadOnlyFlash] refuses both operations.
 *
 * The SMK-37 has the FM-1's chip and flash format (boot head, encrypted app area, 1 MiB part) but its
 * own flash part and its own fixed areas. The map is fm1-base's (felucca-bsp boards/smk37/fm1_flash.h);
 * the emulator fm1-emu models the same part (JEDEC EB 60 14).
 */
object Smk37 {
    const val JEDEC = 0xEB6014L

    fun isSmk37Chip(id: Long) = id == JEDEC

    /**
     * Signs of SMK-37 hardware whatever firmware is installed (m-bootloader SPEC §8, "strong SMK evidence"):
     * the unit's key calibration record (`trimdat` at 0xC1224), m-bootloader's calibration copy (`TRIMCOPY` at
     * 0xFF000), or an SMK-37 m-bootloader. An SMK-37 running an FM-1 firmware would otherwise pass for an FM-1.
     */
    fun hardwareEvidence(image: ByteArray): List<String> {
        if (image.size != FlashLayout.SIZE) return emptyList()
        fun at(address: Int, text: String) =
            image.copyOfRange(address, address + text.length).contentEquals(text.toByteArray(Charsets.US_ASCII))
        return listOfNotNull(
            "key calibration record".takeIf { at(0xC1224, "trimdat\u0000") },
            "m-bootloader calibration copy".takeIf { at(0xFF000, "TRIMCOPY") },
            "SMK-37 m-bootloader".takeIf {
                runCatching { FlashLayout.bootIdentity(FlashLayout.storedBoot(image))?.first == "smk37" }.getOrDefault(false)
            },
        )
    }

    fun isSmk37Hardware(image: ByteArray) = hardwareEvidence(image).isNotEmpty()

    /** Download mode on an SMK-37 with m-bootloader (its README): hold SEQ REC while switching on. */
    const val DOWNLOAD_MODE_HINT = "hold SEQ REC while switching it on (needs m-bootloader)"

    /**
     * Whether the chip alone sends download mode to the read-only dump: the SMK-37's own part, or a chip
     * key other than the FM-1's. SMK-37s also use the FM-1's parts (fm1-base accepts EB6014, 856014 and
     * B36014 on the SMK), so for those the flash's contents decide (FlashLayout.analyze's FM-1 evidence).
     */
    fun readOnlyByChip(flashId: Long, chipKey: Int) = isSmk37Chip(flashId) || chipKey != 0x980F

    /** Areas no firmware or tool may write on an SMK-37: per unit, or the factory's. */
    val fixed =
        listOf(
            FlashLayout.Region("boot head", 0x000000, 0x004000),
            FlashLayout.Region("BTIF + USRTRIM (pairings, key calibration)", 0x0C0000, 0x0C2000),
            FlashLayout.Region("USR (factory sounds)", 0x0F4000, 0x0FE000),
            FlashLayout.Region("key_mac", 0x0FF000, 0x100000),
        )


    data class Report(
        val sha256: String,
        val flashId: Long?,
        val chipKey: Int,
        val bootValid: Boolean,
        /** Why the FM-1 boot check failed, when it did. */
        val bootProblem: String?,
        val appValid: Boolean,
        val bootloader: String?,
        val identity: String?,
        val entries: List<FlashLayout.Entry>,
        val usedSectors: Int,
        /** Each area of the app table, and which fixed area it overlaps, if any. */
        val areas: List<Pair<FlashLayout.Region, String?>>,
        /** The flash on the SMK-37 map (Smk37Layout). */
        val layout: Smk37Layout.Analysis,
        /** [hardwareEvidence]. */
        val hardware: List<String>,
    ) {
        val looksLikeSmk37
            get() = identity?.let(Smk37Models::isProduct) == true || hardware.isNotEmpty()
    }

    fun identity(image: ByteArray): String? =
        runCatching {
            // (all-zero versions are placeholders: NOTE RUSH 37 carries `SMK-37 Elite_000` beside its own)
            com.workeffortwaste.protocol.FlashAppIdentity.extract(image) {
                Smk37Models.isProduct(it) && !it.substringAfterLast('_').all { c -> c == '0' }
            }
        }.getOrNull()

    fun describe(image: ByteArray, chipKey: Int, flashId: Long? = null): Report {
        require(image.size == FlashLayout.SIZE) { "An SMK-37 flash image is 1 MiB" }
        val entries = runCatching { FlashLayout.appTable(image, chipKey) }.getOrDefault(emptyList())
        val areas =
            entries
                // (PRCT spans the whole protected image from 0 by design: not an overlap)
                .filter { it.attr in listOf(0x12, 0x92) && it.length > 0 && it.name != "PRCT" }
                .map { e ->
                    val r = FlashLayout.Region(e.name, e.address, e.address + e.length)
                    r to fixed.firstOrNull { it.start < r.end && r.start < it.end }?.name
                }
        val used =
            (0 until FlashLayout.SIZE step FlashLayout.SECTOR).count { at ->
                (at until at + FlashLayout.SECTOR).any { image[it] != 0xFF.toByte() }
            }
        val boot = runCatching { FlashLayout.bootIdentity(FlashLayout.storedBoot(image)) }.getOrNull()
        val bootCheck = runCatching { FlashLayout.checkBoot(image) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        return Report(
            platformSha256(image),
            flashId,
            chipKey,
            bootCheck == null,
            bootCheck,
            runCatching { FlashLayout.checkApp(image, chipKey) }.isSuccess,
            boot?.let { "m-bootloader ${it.second} (${it.first})" },
            identity(image),
            entries,
            used,
            areas,
            Smk37Layout.analyze(image, chipKey),
            hardwareEvidence(image),
        )
    }

    fun text(r: Report): String = buildString {
        appendLine("Flash dump (read only)${if (r.looksLikeSmk37) ": SMK-37" else ""}")
        appendLine("sha256      ${r.sha256}")
        r.flashId?.let { appendLine("flash part  ${FlashLayout.hex(it)}${when (ChipDetector.classify(it)) { FlashChip.OLD -> " (FM-1 old-chip part)"; FlashChip.NEW -> " (FM-1 new-chip part)"; else -> if (isSmk37Chip(it)) " (SMK-37 Pro part)" else " (unknown part)" }}") }
        appendLine("chip key    ${FlashLayout.hex(r.chipKey.toLong(), 4)}")
        appendLine("identity    ${r.identity ?: "not found"}")
        appendLine("hardware    ${if (r.hardware.isEmpty()) "no SMK-37 markers" else "SMK-37: " + r.hardware.joinToString(", ")}")
        appendLine("boot head   ${if (r.bootValid) "valid" else "not FM-1 style (${r.bootProblem})"}${r.bootloader?.let { ", $it" } ?: ""}")
        appendLine("SMK-37 boot ${if (r.layout.bootValid) "valid" else "INVALID"} (checksums; stock loader or an smk37 m-bootloader)")
        appendLine("app area    ${if (r.appValid) "valid" else "INVALID"}")
        appendLine("SMK-37 map  ${if (r.layout.layoutValid) "matches" else "DOES NOT MATCH"}")
        appendLine("used        ${r.usedSectors} of ${FlashLayout.SIZE / FlashLayout.SECTOR} sectors")
        appendLine("app table")
        for (e in r.entries)
            appendLine("  %-14s %s  %8d B  attr %02x".format(e.name, FlashLayout.hex(e.address.toLong()), e.length, e.attr))
        appendLine("regions")
        for (g in r.layout.regions)
            appendLine("  %-12s %s..%s".format(g.name.removePrefix("tools_region_"), FlashLayout.hex(g.start.toLong()), FlashLayout.hex(g.end.toLong())))
        appendLine("areas")
        for ((a, over) in r.areas)
            appendLine("  %-10s %s..%s%s".format(a.name, FlashLayout.hex(a.start.toLong()), FlashLayout.hex(a.end.toLong()),
                over?.let { "  (fixed: $it)" } ?: ""))
    }
}

/**
 * The models on the SMK-37 board, as their packages, flash and M-UPGRADE identity replies name them:
 * `SMK-37 Elite_702`, `SMK-37 Pro_702`, `MKE-P37_702` (NOTE RUSH 37's three builds; h1 and genkigenki's ports
 * use the same names), and their updaters `ota-SMK-37 Elite_016`. Unlike the FM-1's, a model name can hold a
 * space. jukebox installs none of them: every write path checks for the FM-1 model.
 */
object Smk37Models {
    val models = listOf("SMK-37 Elite", "SMK-37 Pro", "MKE-P37")
    private val product = Regex("(SMK-37 Elite|SMK-37 Pro|MKE-P37)_[0-9]{1,16}")

    fun isModel(model: String) = model in models

    /** A firmware identity such as `SMK-37 Elite_702` (not an updater's). */
    fun isProduct(identity: String) = product.matches(identity)

    /** The model a device or package names, its updater's (`ota-...`) included. */
    fun isSmk37(identity: FirmwareIdentity) = isModel(identity.baseModel)
}

/** A flash that can only be read: every erase or program fails before reaching the device. */
class ReadOnlyFlash(private val inner: RecoveryFlash) : RecoveryFlash {
    override val flashId
        get() = inner.flashId

    override val chipKey
        get() = inner.chipKey

    override fun read(address: Int, length: Int) = inner.read(address, length)

    override fun eraseSector(address: Int): Unit = error("SMK-37 support is read-only (erase $address refused)")

    override fun programSector(address: Int, data: ByteArray): Unit =
        error("SMK-37 support is read-only (program $address refused)")
}
