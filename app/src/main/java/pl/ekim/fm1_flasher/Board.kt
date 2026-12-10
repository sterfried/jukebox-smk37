package pl.ekim.fm1_flasher

/**
 * Which board a device, a firmware or a flash image is for. The FM-1 and the SMK-37 share the chip, the
 * flash parts and the package format, so nothing at the USB or format level keeps one's firmware off the
 * other: every write path asks [requireMatch] first, and an unknown side is a refusal.
 */
enum class Board(val label: String) {
    FM1("FM-1"),
    SMK37("SMK-37");

    companion object {
        /**
         * The connected device. SMK-37 hardware is known by its own flash part, its calibration markers or its
         * m-bootloader whatever firmware it runs, and by an SMK-37 identity; an FM-1 by its flash part or its
         * identity once none of those is there. [image] is the device's whole flash, when it was read.
         */
        fun ofDevice(image: ByteArray?, flashId: Long?, identity: FirmwareIdentity? = null): Board? = when {
            flashId?.let(Smk37::isSmk37Chip) == true -> SMK37
            image != null && (Smk37.isSmk37Hardware(image) || ofImage(image) == SMK37) -> SMK37
            identity != null && Smk37Models.isSmk37(identity) -> SMK37
            flashId != null && ChipDetector.classify(flashId) != FlashChip.UNKNOWN -> FM1
            identity?.baseModel == "FM-1" -> FM1
            else -> null
        }

        /** A firmware, by the model its package or identity names. */
        fun ofFirmware(identity: FirmwareIdentity): Board? = when {
            identity.baseModel == "FM-1" -> FM1
            Smk37Models.isSmk37(identity) -> SMK37
            else -> null
        }

        /** A whole flash image (a backup, an import): SMK-37 by its markers or firmware, FM-1 by its firmware. */
        fun ofImage(image: ByteArray, key: Int = 0x980F): Board? = when {
            image.size != FlashLayout.SIZE -> null
            Smk37.isSmk37Hardware(image) -> SMK37
            Smk37.identity(image) != null -> SMK37
            FlashLayout.analyze(image, key).fm1Evidence -> FM1
            else -> null
        }

        fun requireMatch(device: Board?, firmware: Board?, what: String = "firmware") {
            require(device != null) { "Unrecognised device: nothing is written to it." }
            require(firmware != null) { "Unrecognised $what: it can't be matched to an FM-1 or an SMK-37." }
            require(device == firmware) {
                "This is ${firmware.label} $what and the device is an ${device.label}: " +
                    "${firmware.label} $what only goes on an ${firmware.label}."
            }
        }
    }
}
