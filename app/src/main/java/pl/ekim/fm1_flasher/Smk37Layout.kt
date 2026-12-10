package pl.ekim.fm1_flasher

/**
 * The SMK-37's flash map, and full-image restore planning for it. Pure functions over 1 MiB images:
 * nothing here talks to a device, and no plan made here is accepted by UsbBootConnection.authorize
 * (that takes FM-1 FlashWritePlans only), so SMK-37 writes stay off on real hardware.
 *
 * Same format as the FM-1 (boot head, encrypted app area, chip key 0x980F) but other fixed areas.
 * fm1-base's board map (felucca-bsp boards/smk37/fm1_flash.h), the fm1-emu emulator and a real Elite's
 * dump agree on them:
 *
 *     0x000000-0x004000  boot head (uboot / m-bootloader, isd_config)        never written
 *     0x004000-0x09D000  app area (the update loader's window)               firmware
 *     0x09D000-0x0C0000  VM: the firmware's own settings                     unit data
 *     0x0C0000-0x0C2000  BTIF + USRTRIM: pairings, key calibration           this unit's, never written
 *     0x0C2000-0x0EB000  USRFLASH: presets                                   unit data
 *     0x0EB000-0x0F4000  outside the app table (h1 keeps its globals here)   unit data
 *     0x0F4000-0x0FE000  USR: factory sounds                                 never written
 *     0x0FF000-0x100000  key_mac                                             never written
 *
 * So a backup is the whole image (the firmwares keep data outside their app table), and a restore
 * writes [writable] sectors only; every other byte keeps the unit's current contents. m-bootloader's
 * calibration copy (`TRIMCOPY`, 0xFF000) sits in the never-written last sector.
 *
 * For any later write path (m-bootloader SPEC §5.5): the presets area also holds this unit's wheel
 * calibration (around 0xC2060 / 0xC2080), and stock firmware erases USRTRIM and BTIF when it finds USRFLASH
 * blank. Restoring a unit's own backup is fine; an install must never blank the presets area.
 */
object Smk37Layout {
    const val SIZE = FlashLayout.SIZE
    const val SECTOR = FlashLayout.SECTOR
    const val BOOT_END = FlashLayout.BOOT_END
    const val APP_END = 0x09D000
    const val UNIT_LO = 0x0C0000
    const val UNIT_HI = 0x0C2000
    const val SOUNDS_LO = 0x0F4000
    const val SOUNDS_HI = 0x0FE000
    const val FACTORY = FlashLayout.FACTORY

    /** A sector a restore may erase and program. */
    fun writable(address: Int) = address in BOOT_END until SOUNDS_LO && address !in UNIT_LO until UNIT_HI

    /** The app-table areas every SMK-37 firmware seen so far declares at these places. */
    private val fixedAreas = mapOf("BTIF" to (0x0C0000 to 0x1000), "USRTRIM" to (0x0C1000 to 0x1000), "USR" to (SOUNDS_LO to 0xA000))

    private val names =
        mapOf(
            "VM" to "settings",
            "BTIF" to "pairings",
            "USR" to "sounds",
            "SEQ64" to "sequences",
            "USRFLASH" to "presets",
            "USRTRIM" to "calibration",
        )

    data class Analysis(
        val regions: List<FlashLayout.Region>,
        val appValid: Boolean,
        val bootValid: Boolean,
        val bootloader: String?,
        val identity: String?,
        val layoutValid: Boolean,
    ) {
        /** An SMK-37 firmware on the SMK-37 map: what a record or a restore needs. */
        val smk37Evidence
            get() = layoutValid && appValid && identity?.let(Smk37Models::isProduct) == true
    }

    /**
     * The boot head's checksums (the uboot payload's, isd_config's and its key record's). Either the stock
     * loader or an m-bootloader build: FlashLayout.checkBoot's rule that a stock loader needs a long
     * isd_config is the FM-1's, and an SMK-37's m-bootloader names itself `smk37`, not `fm1`.
     */
    fun checkBoot(image: ByteArray) {
        val boot = FlashLayout.storedBoot(image)
        val e = FlashLayout.bootTable(image).singleOrNull { it.name == "isd_config.ini" } ?: error("Boot configuration missing")
        require(e.address >= 0xA0 + boot.size && e.length >= 34 && e.address + e.length <= BOOT_END) { "Boot configuration misplaced" }
        val config = image.copyOfRange(e.address, e.address + e.length)
        require(
            FirmwarePackage.crc16(config) == e.crc &&
                FirmwarePackage.crc16(config, 0, 32) == Protocol.uint(config, 32, 2).toInt()
        ) { "Boot configuration or key checksum failed" }
        val identity = FlashLayout.bootIdentity(boot)
        require(identity == null || identity.first == "smk37") { "Bootloader built for ${identity?.first}" }
    }

    fun analyze(image: ByteArray, key: Int): Analysis {
        require(image.size == SIZE)
        val sectors = MutableList(SIZE / SECTOR) { "tools_region_unknown" }
        val valid =
            runCatching {
                val table = FlashLayout.appTable(image, key)
                val files = table.filter { it.attr == 0x82 }
                require(files.isNotEmpty())
                val end = files.maxOf { BOOT_END.toLong() + it.address + it.length }.toInt()
                val protected = table.singleOrNull { it.name == "PRCT" }?.let {
                    require(it.address == 0 && it.length in BOOT_END..APP_END)
                    it.length
                } ?: end
                val firmwareEnd = maxOf(end, protected)
                require(firmwareEnd in BOOT_END..APP_END) { "Firmware past the app area" }
                fun mark(name: String, start: Int, stop: Int) {
                    require(start >= BOOT_END && stop > start && stop <= FACTORY)
                    for (i in start / SECTOR until (stop + SECTOR - 1) / SECTOR) {
                        require(sectors[i] == "tools_region_unknown") { "Conflicting regions" }
                        sectors[i] = name
                    }
                }
                mark("tools_region_firmware", BOOT_END, firmwareEnd)
                val areas = table.filter { it.attr in listOf(0x12, 0x92) && it.name != "PRCT" && it.length > 0 }
                for (e in areas) {
                    val fixed = fixedAreas[e.name]
                    if (fixed != null) require(e.address == fixed.first && e.length == fixed.second) { "${e.name} moved" }
                    else require((e.address until e.address + e.length step SECTOR).all(::writable)) { "${e.name} over a fixed area" }
                    mark(names[e.name]?.let { "tools_region_$it" } ?: "tools_region_reserved", e.address, e.address + e.length)
                }
                require(fixedAreas.keys.all { n -> areas.any { it.name == n } }) { "Missing SMK-37 fixed areas" }
            }.isSuccess
        if (!valid) sectors.fill("tools_region_unknown")
        for (i in 0 until BOOT_END / SECTOR) sectors[i] = "tools_region_boot"
        sectors[FACTORY / SECTOR] = "tools_region_factory"
        val regions = mutableListOf<FlashLayout.Region>()
        var start = 0
        while (start < sectors.size) {
            var end = start + 1
            while (end < sectors.size && sectors[end] == sectors[start]) end++
            regions += FlashLayout.Region(sectors[start], start * SECTOR, end * SECTOR)
            start = end
        }
        val boot = runCatching { FlashLayout.bootIdentity(FlashLayout.storedBoot(image)) }.getOrNull()
        return Analysis(
            regions,
            runCatching { FlashLayout.checkApp(image, key) }.isSuccess,
            runCatching { checkBoot(image) }.isSuccess,
            boot?.let { "m-bootloader ${it.second} (${it.first})" },
            Smk37.identity(image),
            valid,
        )
    }
}
