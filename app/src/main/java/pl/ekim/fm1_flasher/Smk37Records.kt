package pl.ekim.fm1_flasher

import org.json.JSONObject

/**
 * SMK-37 profiles and records, in the library's records/ folder like the FM-1's: a profile (device.json with
 * "board": "smk37") paired with one unit by its ID, records in it, each record a history of whole-flash saves.
 * An SMK-37 is reached in download mode, so everything here starts from the flash just read there.
 *
 * Switching records: the current setup is saved into the record it belongs to, then the target record's latest
 * save is restored (Smk37WritePlan.restore: firmware, settings and presets; never the unit's fixed areas), and
 * the result saved into the target. A new record installs a package (Smk37WritePlan.install) after the same save.
 */
internal class Smk37Records(private val shelf: Shelf) {
    data class Listing(val profile: Profile, val records: List<Pair<Record, Save?>>, val current: Record?)

    /** This unit's SMK-37 profile, if it is paired. A unit paired to an FM-1 profile is an error. */
    fun profile(info: DeviceDiagnostics): Profile? {
        val p = shelf.profileFor(info) ?: return null
        check(p.board == "smk37") { "This unit is paired with an FM-1 profile (${p.dir.name}). Pair it again as an SMK-37." }
        return p
    }

    /** A name for what an image runs: its firmware's identity, or what is known of it. */
    fun label(image: ByteArray) = Smk37.identity(image) ?: "unknown firmware"

    private fun model(image: ByteArray) = Smk37.identity(image)?.substringBeforeLast('_') ?: "SMK-37"

    /** Pairs a new SMK-37 profile with this unit and keeps its current setup as the profile's first record. */
    fun pair(name: String, info: DeviceDiagnostics, image: ByteArray, firstRecord: String): Profile {
        require(Board.ofDevice(image, info.flashId) == Board.SMK37) { "Not an SMK-37" }
        require(profile(info) == null) { "This SMK-37 already has a profile." }
        val p = shelf.profile(name, shelf.chipLabel("smk37", info.flashId), board = "smk37")
        try {
            shelf.bind(p, info)
            val record = shelf.create(p, firstRecord)
            backup(p, record, image, info)
        } catch (e: Exception) {
            p.dir.delete()
            throw e
        }
        return p
    }

    fun listing(p: Profile, info: DeviceDiagnostics, image: ByteArray): Listing {
        val records = shelf.records(p).map { it to runCatching { shelf.history(it).firstOrNull() }.getOrNull() }
        return Listing(p, records, current(p, info, image, records.map { it.first }))
    }

    /**
     * The record on the unit: the one with a save of exactly this image, else the record last written for this
     * unit (its settings changed since).
     */
    fun current(p: Profile, info: DeviceDiagnostics, image: ByteArray, records: List<Record> = shelf.records(p)): Record? {
        val sha = platformSha256(image)
        records.firstOrNull { r -> shelf.history(r).any { it.info.optString("sha256").equals(sha, true) } }?.let { return it }
        val link = shelf.activeLink(p)?.takeIf { it.optString("unit id") == info.uid }
        return records.firstOrNull { it.id == link?.optString("id") }
    }

    /** The image into a record's history (a repeat of its latest save replaces it), and that record active. */
    fun backup(p: Profile, record: Record, image: ByteArray, info: DeviceDiagnostics): Save {
        val label = label(image)
        val save = shelf.save(record, image, info, label, label, "", model = model(image))
        shelf.setActiveLink(p, JSONObject().put("id", record.id).put("unit id", info.uid).put("board", "smk37")
            .put("sha256", platformSha256(image)).put("title", label))
        return save
    }

    /** The unit a save was made on, from its metadata. */
    fun saveInfo(save: Save): DeviceDiagnostics? {
        val flash = save.info.optString("flash").removePrefix("0x").toLongOrNull(16) ?: return null
        val key = save.info.optString("chip key").removePrefix("0x").toIntOrNull(16) ?: return null
        val uid = save.info.optString("unit id").takeIf { it.isNotBlank() } ?: return null
        return DeviceDiagnostics(flash, key, Smk37Layout.SIZE, uid)
    }

    /** The plan putting [save] back on the unit (its own save only: Smk37WritePlan.restore checks the unit). */
    fun restorePlan(image: ByteArray, info: DeviceDiagnostics, record: Record, save: Save): Smk37WritePlan =
        Smk37WritePlan.restore(image, info, shelf.readSave(save), saveInfo(save), "${record.dir.name} (${label(shelf.readSave(save))})")

    /**
     * The whole switch, once the user confirmed: the current setup saved first (into [from], when known), the plan
     * written by [write] (which returns the verified image), then that image saved into [to].
     */
    fun switch(p: Profile, info: DeviceDiagnostics, image: ByteArray, from: Record?, to: () -> Record,
               write: () -> ByteArray): Record {
        from?.let { backup(p, it, image, info) }
        val after = write()
        val target = to()
        backup(p, target, after, info)
        return target
    }
}
