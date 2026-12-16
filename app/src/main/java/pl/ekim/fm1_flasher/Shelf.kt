package pl.ekim.fm1_flasher

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.json.JSONObject

fun InputStream.bounded(limit: Int): ByteArray = use {
    val out = java.io.ByteArrayOutputStream()
    val block = ByteArray(16384)
    while (true) {
        val n = read(block)
        if (n < 0) break
        require(out.size() + n <= limit) { "File exceeds size limit" }
        out.write(block, 0, n)
    }
    out.toByteArray()
}

fun validName(value: String): String =
    value.trim().also {
        require(
            it.length in 1..90 &&
                !it.startsWith('.') &&
                it.none { c -> c.code < 32 || c in "/\\:*?\"<>|" }
        ) {
            "Choose a name of 1–90 characters without file separators."
        }
    }

fun safeName(value: String) =
    value.replace(Regex("""[^\p{L}\p{N} ._()+-]"""), "-").trim(' ', '.').take(88).ifBlank {
        "firmware"
    }

internal fun suggestRecordName(
    title: String,
    exists: (String) -> Boolean,
): String {
    val base = safeName(title)
    var name = base
    var suffix = 2
    while (exists(name)) name = "${base.take(80)} ${suffix++}"
    return name
}

internal fun titleWithoutVersion(title: String) =
    title.replace(Regex("""(?i)\s+v?\d+(?:[._-]\d+)+(?:[-+][\w.-]+)?$"""), "").trim()

/** [board]: "fm1", or "smk37" for an SMK-37 profile (device.json's "board"; absent on FM-1 profiles). */
data class Profile(val dir: DocumentFile, val chip: String, val board: String = "fm1")

data class Record(val dir: DocumentFile, val id: String)

data class Save(val file: DocumentFile, val info: JSONObject, val time: Long, val recognizedTitle: String? = null) {
    val label
        get() = recognizedTitle ?: info.optString("firmware name").ifBlank { info.optString("firmware") }
}

class Shelf(val ctx: Context, val root: DocumentFile) {
    constructor(
        ctx: Context,
        uri: Uri,
    ) : this(ctx, requireNotNull(DocumentFile.fromTreeUri(ctx, uri)))

    init {
        check(root.isDirectory && root.canWrite()) {
            "Choose a writable jukebox folder in settings."
        }
    }

    fun folder(parent: DocumentFile, name: String) =
        (parent.findFile(name) ?: parent.createDirectory(validName(name)))?.takeIf {
            it.isDirectory
        } ?: error("Cannot open folder $name")

    val firmware = folder(root, "firmware")
    val devices = folder(root, "records")

    internal fun firmwareFiles() =
        firmware.listFiles().flatMap { if (it.isDirectory) it.listFiles().toList() else listOf(it) }

    fun refreshGuide() {
        val name = "jukebox.txt"
        val old = root.findFile(name)
        val duplicates = root.listFiles().filter {
            it.name?.matches(Regex("""(?i)jukebox\s*\(\d+\)\.txt""")) == true &&
                runCatching { isLibraryGuide(String(bytes(it, 65536), Charsets.UTF_8)) }.getOrDefault(false)
        }
        check(old == null || isLibraryGuide(String(bytes(old, 65536), Charsets.UTF_8))) {
            "The selected folder already contains a different jukebox.txt."
        }
        val content = libraryGuide(BuildConfig.VERSION_NAME).toByteArray()
        val staged = put(root, "jukebox-guide-${UUID.randomUUID()}.txt", content)
        val retired = "jukebox-guide-before-${UUID.randomUUID()}.txt"
        try {
            check(old == null || old.renameTo(retired)) { "Could not replace the library guide." }
            check(staged.renameTo(name) && staged.name == name && bytes(staged, 65536).contentEquals(content)) {
                "Could not verify the library guide."
            }
        } catch (e: Exception) {
            staged.delete()
            if (old?.name == retired) check(old.renameTo(name)) { "Previous guide is saved as $retired." }
            throw e
        }
        old?.delete()
        duplicates.forEach { it.delete() }
    }

    fun bytes(doc: DocumentFile, limit: Int = FirmwarePackage.MAX_SIZE) =
        requireNotNull(ctx.contentResolver.openInputStream(doc.uri)).bounded(limit)

    fun json(doc: DocumentFile) = JSONObject(String(bytes(doc, 65536), Charsets.UTF_8))

    fun put(parent: DocumentFile, name: String, data: ByteArray): DocumentFile {
        check(parent.findFile(name) == null) { "File already exists: $name" }
        val mime = if (name.endsWith(".json")) "application/json" else if (name.endsWith(".txt")) "text/plain" else "application/octet-stream"
        val doc = parent.createFile(mime, name) ?: error("Cannot create $name")
        try {
            if (doc.name != name)
                check(parent.findFile(name) == null && doc.renameTo(name) && doc.name == name) {
                    "Storage provider changed the filename"
                }
            ctx.contentResolver.openFileDescriptor(doc.uri, "rwt")!!.use { fd ->
                val out = android.os.ParcelFileDescriptor.AutoCloseOutputStream(fd)
                out.use {
                    it.write(data)
                    it.flush()
                    fd.fileDescriptor.sync()
                }
            }
            check(bytes(doc, data.size).contentEquals(data)) { "Saved file did not verify: $name" }
            return doc
        } catch (e: Exception) {
            doc.delete()
            throw e
        }
    }

    private fun metadata(dir: DocumentFile, name: String, obj: JSONObject) =
        put(dir, name, obj.toString(2).toByteArray())

    private val usage = ctx.getSharedPreferences("profileUsage", 0)

    fun selectProfile(p: Profile) {
        val stamp = maxOf(System.currentTimeMillis(), usage.getLong("last", 0) + 1)
        usage.edit().putLong("last", stamp).putLong(p.dir.uri.toString(), stamp).apply()
    }

    fun profiles() =
        devices
            .listFiles()
            .filter { it.isDirectory && !stagedDuplicate.matches(it.name.orEmpty()) }
            .map { dir ->
                val meta = profileMetadata(dir)?.let { json(it) }
                Profile(dir, meta?.optString("chip", "unknown") ?: "unknown", meta?.optString("board", "fm1") ?: "fm1")
            }
            .sortedWith(compareByDescending<Profile> { usage.getLong(it.dir.uri.toString(), 0) }
                .thenBy { it.dir.name?.lowercase() })

    fun profile(name: String, chip: String, icon: String? = null, board: String = "fm1"): Profile {
        require(board in listOf("fm1", "smk37"))
        require(chip in listOf("old", "new") || board == "smk37" && chip == "smk37")
        val label = validName(name)
        val existing = devices.findFile(label)
        require(
            existing == null || existing.isDirectory && existing.findFile("device.json") == null
        ) {
            "Device name already exists"
        }
        val dir = folder(devices, label)
        val meta = JSONObject().put("chip", chip).put("device icon", icon)
        if (board != "fm1") meta.put("board", board)
        metadata(dir, "device.json", meta)
        return Profile(dir, chip, board)
    }

    // Recover an interrupted metadata replacement. The old copy is removed only after promotion.
    private fun profileMetadata(dir: DocumentFile) =
        recoverMetadata(dir, "device.json", ".jukebox-device-before.json")

    private fun recoverMetadata(dir: DocumentFile, name: String, previous: String): DocumentFile? {
        dir.findFile(name)?.let { return it }
        return dir.findFile(previous)?.also {
            check(it.renameTo(name)) { "Could not recover $name." }
        }
    }

    private fun replaceMetadata(dir: DocumentFile, name: String, previous: String, obj: JSONObject) {
        val old = recoverMetadata(dir, name, previous)
        val staged = metadata(dir, ".jukebox-${UUID.randomUUID()}.json", obj)
        try {
            dir.findFile(previous)?.let { check(it.delete()) }
            check(old == null || old.renameTo(previous)) { "Could not update $name." }
            if (!staged.renameTo(name)) {
                recoverMetadata(dir, name, previous)
                error("Could not save $name.")
            }
            old?.delete()
        } finally {
            if (staged.name != name) staged.delete()
        }
    }

    private fun recordMetadata(dir: DocumentFile) =
        recoverMetadata(dir, "record.json", ".jukebox-record-before.json")

    internal fun requireRecord(record: Record) {
        check(recordMetadata(record.dir)?.let { json(it).optString("id") } == record.id) {
            "The selected record no longer exists."
        }
    }

    internal fun findCachedRecord(profile: Profile, id: String, name: String): Record? {
        val dir = profile.dir.findFile(name)?.takeIf { it.isDirectory } ?: return null
        val metadata = dir.findFile("record.json") ?: return null
        return Record(dir, id).takeIf { json(metadata).optString("id") == id }
    }

    internal fun latestSave(record: Record): Save =
        history(record).firstOrNull()?.let(PackageLabels()::recognize)
            ?: error("No complete backup in this record.")

    fun deviceArt(p: Profile) = profileMetadata(p.dir)?.let { json(it).optString("device icon") }

    fun saveDeviceArt(p: Profile, id: String) {
        val obj = profileMetadata(p.dir)?.let(::json) ?: JSONObject()
        replaceMetadata(p.dir, "device.json", ".jukebox-device-before.json", obj.put("device icon", id))
    }

    internal fun recordArt(r: Record, scan: RecordLibraryScan? = null) =
        readRecordMetadata(r.dir, scan)?.optString("album art")

    private fun readRecordMetadata(dir: DocumentFile, scan: RecordLibraryScan?): JSONObject? {
        val child = scan?.children(dir)?.firstOrNull { it.name == "record.json" }
        return if (scan != null && child != null) scan.json(child) else recordMetadata(dir)?.let(::json)
    }

    fun saveRecordArt(r: Record, id: String) {
        val obj = recordMetadata(r.dir)?.let(::json) ?: JSONObject().put("id", r.id)
        replaceMetadata(r.dir, "record.json", ".jukebox-record-before.json", obj.put("album art", id))
    }

    fun activeLink(p: Profile) = profileMetadata(p.dir)?.let { json(it).optJSONObject("active record") }

    fun setActiveLink(p: Profile, link: JSONObject) {
        val obj = profileMetadata(p.dir)?.let(::json) ?: JSONObject()
        replaceMetadata(p.dir, "device.json", ".jukebox-device-before.json", obj.put("active record", link))
    }

    private fun checkDevice(p: Profile) {
        require(devices.listFiles().any { it.isDirectory && it.uri == p.dir.uri }) { "Device folder changed. Open the list again." }
    }

    fun editProfile(p: Profile, name: String, chip: String, icon: String? = null): Profile {
        checkDevice(p)
        val label = validName(name)
        require(chip in listOf("old","new") || p.board == "smk37" && chip == "smk37")
        val previousUri = p.dir.uri.toString()
        val previousName = requireNotNull(p.dir.name)
        if (label != previousName) {
            require(devices.listFiles().none { it.uri != p.dir.uri && it.name.equals(label,true) }) { "Device name already exists." }
            check(p.dir.renameTo(label)) { "Could not rename the device folder." }
        }
        try {
            val current = profileMetadata(p.dir)
            val meta = current?.let(::json) ?: JSONObject()
            if (chip != p.chip || (icon != null && icon != meta.optString("device icon"))) {
                meta.put("chip", chip)
                if (icon != null) meta.put("device icon", icon)
                replaceMetadata(p.dir, "device.json", ".jukebox-device-before.json", meta)
            }
            val nextUri = p.dir.uri.toString()
            if (previousUri != nextUri) {
                usage.edit().putLong(nextUri, usage.getLong(previousUri, 0)).remove(previousUri).apply()
            }
            return Profile(p.dir,chip,p.board)
        } catch (e: Exception) {
            if (previousName != label) p.dir.renameTo(previousName)
            throw e
        }
    }

    fun deleteProfile(p: Profile) {
        checkDevice(p)
        val uid = p.dir.findFile("unit.json")?.let { json(it).optString("unit id") }
        val key = p.dir.uri.toString()
        check(p.dir.delete()) { "Could not completely delete the device folder." }
        usage.edit().remove(key).apply()
        if (!uid.isNullOrBlank()) {
            val sessions = ctx.getSharedPreferences("sessions",0)
            val editor = sessions.edit()
            sessions.all.keys.filter { it.startsWith("$uid.") }.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    fun boundUid(profile: Profile) = profile.dir.findFile("unit.json")?.let { json(it).getString("unit id") }

    fun profileFor(info: DeviceDiagnostics): Profile? {
        val uid = requireNotNull(info.uid)
        val matches = profiles().filter { boundUid(it) == uid }
        check(matches.size <= 1) { "Multiple profiles are paired with this unit." }
        return matches.singleOrNull()
    }

    /** A profile's chip: the FM-1's "old" / "new", and on an SMK-37 its own part as "smk37". */
    fun chipLabel(board: String, flashId: Long) =
        if (board == "smk37" && Smk37.isSmk37Chip(flashId)) "smk37" else ChipDetector.classify(flashId).name.lowercase()

    /**
     * Whether a profile's chip fits this flash part. An SMK-37 profile made in instrument mode has chip "smk37",
     * which is any part an SMK-37 carries (its own, or one of the FM-1's).
     */
    fun chipMatches(profile: Profile, flashId: Long) =
        profile.chip == chipLabel(profile.board, flashId) || profile.board == "smk37" && profile.chip == "smk37" &&
            (Smk37.isSmk37Chip(flashId) || ChipDetector.classify(flashId) != FlashChip.UNKNOWN)

    fun bind(profile: Profile, info: DeviceDiagnostics) {
        val uid = requireNotNull(info.uid) { "The loader could not read the unit ID." }
        check(chipMatches(profile, info.flashId)) {
            "The chip differs from the selected profile."
        }
        val device = if (profile.board == "smk37") "SMK-37" else "FM-1"
        val known = profile.dir.findFile("unit.json")
        if (known != null)
            check(json(known).getString("unit id") == uid) {
                "This $device belongs to another profile."
            }
        else {
            check(
                profiles().none { p ->
                    p.dir.findFile("unit.json")?.let { json(it).optString("unit id") } == uid
                }
            ) {
                "This $device is already paired with another profile."
            }
            metadata(profile.dir, "unit.json", JSONObject().put("unit id", uid))
        }
    }

    private val stagedDuplicate = Regex("""\.jukebox-duplicate-[0-9a-f-]{36}""")

    internal fun records(profile: Profile, scan: RecordLibraryScan? = null): List<Record> {
        val dirs = scan?.children(profile.dir)?.filter { it.directory && !stagedDuplicate.matches(it.name) }
            ?.map { it.file }
            ?: profile.dir.listFiles().filter { it.isDirectory && !stagedDuplicate.matches(it.name.orEmpty()) }
        return dirs
            .map { dir ->
                val id =
                    readRecordMetadata(dir, scan)?.getString("id")
                        ?: UUID.randomUUID().toString().also {
                            metadata(dir, "record.json", JSONObject().put("id", it))
                        }
                Record(dir, id)
            }
            .also { list ->
                check(list.distinctBy { it.id }.size == list.size) {
                    "Duplicate record IDs. Move the duplicate folder outside this device."
                }
            }
            .sortedBy { (scan?.name(it) ?: it.dir.name).orEmpty().lowercase() }
    }

    internal fun activeMidiRecord(p: Profile, connected: FirmwareIdentity?): String? =
        activeMidiRecord(p, connected, boundUid(p))

    private fun activeMidiRecord(p: Profile, connected: FirmwareIdentity?, uid: String?): String? {
        if (connected == null) return null
        val sessions = ctx.getSharedPreferences("sessions", 0)
        val link = activeLink(p)?.takeIf { it.optString("unit id") == uid }
        return (link?.optString("id") ?: sessions.getString("$uid.active", null))?.takeIf {
            link?.optBoolean("pending") != true && !sessions.contains("$uid.pending") &&
                connected.matchesProduct(link?.optString("product") ?: sessions.getString("$uid.product", null))
        }
    }

    internal fun recordListing(
        p: Profile,
        connected: FirmwareIdentity?,
        recoveryHash: String? = null,
        scan: RecordLibraryScan? = null,
    ): Pair<String?, List<Pair<Record, Save?>>> {
        val uid = boundUid(p)
        val sessions = ctx.getSharedPreferences("sessions", 0)
        val labels = PackageLabels()
        val entries = records(p, scan).map { record ->
            val latest = recordHistory(record, scan).firstOrNull()
            record to latest?.let { if (scan == null) labels.recognize(it) else labels.catalogLabel(it) }
        }
        val active = if (recoveryHash == null) activeMidiRecord(p, connected, uid) else
            recoveryMatch(entries, recoveryHash, uid, sessions.getString("$uid.active", null))?.first?.id
        return active to entries.sortedWith(compareByDescending<Pair<Record, Save?>> { it.first.id == active }
            .thenByDescending { sessions.getLong("$uid.used.${it.first.id}", it.second?.time ?: 0L) })
    }

    internal fun activeRecordDetail(
        p: Profile, record: Record, recoveryHash: String?, scan: RecordLibraryScan? = null,
    ): Pair<String, Long?>? {
        if (recoveryHash != null) {
            val exact = recordHistory(record, scan).firstOrNull { it.info.optString("sha256") == recoveryHash } ?: return null
            val labels = PackageLabels()
            return (if (scan == null) labels.recognize(exact) else labels.catalogLabel(exact)).label to exact.time
        }
        val uid = boundUid(p) ?: return null
        val link = activeLink(p)?.takeIf { it.optString("id") == record.id && it.optString("unit id") == uid }
        val sessions = ctx.getSharedPreferences("sessions", 0)
        val title = link?.optString("title")?.takeIf { it.isNotBlank() }
            ?: sessions.getString("$uid.title", null)?.takeIf { it.isNotBlank() } ?: return null
        val matching = recordHistory(record, scan).firstOrNull { it.label == title }
        return title to matching?.time
    }

    internal fun recoveryMatch(
        entries: List<Pair<Record, Save?>>, hash: String, uid: String?, last: String?,
    ): Pair<Record, Save>? {
        if (uid == null) return null
        val matches = entries.mapNotNull { (record, save) ->
            if (save != null && save.info.optString("sha256").equals(hash, true) &&
                save.info.optString("unit id") == uid && runCatching { readSave(save) }.isSuccess)
                record to save else null
        }
        return matches.singleOrNull() ?: matches.firstOrNull { it.first.id == last }
    }

    fun create(profile: Profile, name: String): Record {
        val label = validName(name)
        require(profile.dir.findFile(label) == null) { "A record with this name already exists." }
        val dir = folder(profile.dir, label)
        val id = UUID.randomUUID().toString()
        metadata(dir, "record.json", JSONObject().put("id", id))
        return Record(dir, id)
    }

    fun duplicateName(profile: Profile, record: Record): String {
        val original = record.dir.name.orEmpty().ifBlank { "record" }
        return availableDuplicateName(original) { profile.dir.findFile(it) != null }
    }

    private fun availableDuplicateName(original: String, exists: (String) -> Boolean): String {
        var suffix = 2
        while (true) {
            val tail = " $suffix"
            val name = original.take(90 - tail.length).trimEnd() + tail
            if (!exists(name)) return name
            suffix++
        }
    }

    fun duplicateProfile(source: Profile, name: String, chip: String, icon: String): Profile {
        check(root.canWrite()) { "The library folder is no longer writable." }
        checkDevice(source)
        require(source.board == "fm1") { "SMK-37 profiles can't be duplicated." }
        require(chip in listOf("old", "new"))
        val requested = validName(name)
        val names = devices.listFiles().mapNotNull { it.name }
        fun exists(label: String) = names.any { it.equals(label, ignoreCase = true) }
        val label = if (exists(requested)) availableDuplicateName(requested, ::exists) else requested
        val staged = devices.createDirectory(".jukebox-duplicate-${UUID.randomUUID()}")
            ?: error("Cannot create the duplicate device profile.")
        try {
            val settings = profileMetadata(source.dir)?.let(::json) ?: JSONObject()
            settings.remove("active record")
            writeCopy(staged, "device.json") { it.write(settings.put("chip", chip).put("device icon", icon).toString(2).toByteArray()) }
            val destination = Profile(staged, chip)
            for (record in records(source)) {
                copyProfileRecord(destination, record)
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            check(devices.listFiles().none { it.name.equals(label, ignoreCase = true) } &&
                staged.renameTo(label) && staged.name == label) {
                "Could not finish the duplicate device profile. Check that its name is available."
            }
            return destination
        } catch (failure: Exception) {
            staged.delete()
            throw failure
        }
    }

    private fun copyProfileRecord(profile: Profile, record: Record) {
        val target = folder(profile.dir, requireNotNull(record.dir.name))
        val settings = recordMetadata(record.dir)?.let(::json) ?: JSONObject()
        settings.put("id", UUID.randomUUID().toString()).put("cross-device copy", true)
        writeCopy(target, "record.json") { it.write(settings.toString(2).toByteArray()) }
        val children = libraryChildren(ctx, record.dir).filterNot { it.directory }.associateBy { it.name }
        for ((name, backup) in children) {
            if (!name.endsWith(".bin", true)) continue
            val sidecar = children[name.substringBeforeLast('.') + ".json"] ?: continue
            for (source in listOf(backup, sidecar)) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                try {
                    writeCopy(target, source.name) { output ->
                        checkNotNull(ctx.contentResolver.openInputStream(source.file.uri)).use { it.copyTo(output, 64 * 1024) }
                    }
                } catch (failure: Exception) {
                    throw java.io.IOException("Could not copy ${source.name} in ${record.dir.name}.", failure)
                }
            }
        }
    }

    private fun writeCopy(parent: DocumentFile, name: String, write: (java.io.OutputStream) -> Unit) {
        val mime = if (name.endsWith(".json")) "application/json" else "application/octet-stream"
        val doc = parent.createFile(mime, name) ?: error("Cannot create $name")
        if (doc.name != name) {
            check(parent.findFile(name) == null && doc.renameTo(name) && doc.name == name) {
                "Storage provider changed the filename: $name"
            }
        }
        checkNotNull(ctx.contentResolver.openOutputStream(doc.uri, "wt")).use(write)
    }

    fun copyToDevice(profile: Profile, record: Record): Record {
        val from = requireNotNull(record.dir.parentFile) { "The record's device profile is missing." }
        val board = profileMetadata(from)?.let { json(it).optString("board", "fm1") } ?: "fm1"
        val device = if (board == "smk37") "SMK-37" else "FM-1"
        require(board == profile.board) { "${record.dir.name} is an $device record: it can only go to another $device profile." }
        val original = requireNotNull(record.dir.name)
        val name = original.takeIf { profile.dir.findFile(it) == null } ?: duplicateName(profile, record)
        return duplicate(profile, record, name, portable = true)
    }

    internal fun allowsCrossDeviceLoad(record: Record): Boolean =
        recordMetadata(record.dir)?.let { json(it).optBoolean("cross-device copy") } == true

    fun duplicate(profile: Profile, record: Record, name: String, portable: Boolean = false): Record {
        val label = validName(name)
        require(profile.dir.findFile(label) == null) { "A record with this name already exists." }
        val id = UUID.randomUUID().toString()
        val staged = profile.dir.createDirectory(".jukebox-duplicate-$id")
            ?: error("Cannot create the duplicate record.")
        try {
            val original = recordMetadata(record.dir)?.let(::json) ?: JSONObject()
            if (portable) original.put("cross-device copy", true)
            metadata(staged, "record.json", original.put("id", id))
            for (snapshot in history(record)) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val filename = requireNotNull(snapshot.file.name)
                val image = try {
                    readSave(snapshot)
                } catch (failure: IllegalArgumentException) {
                    throw IllegalArgumentException("A backup in ${record.dir.name} didn’t pass verification.", failure)
                }
                put(staged, filename, image)
                if (snapshot.info.optLong("captured", 0) <= 0)
                    snapshot.info.put("captured", snapshot.time)
                metadata(staged, filename.substringBeforeLast('.') + ".json", snapshot.info)
            }
            check(profile.dir.findFile(label) == null && staged.renameTo(label) && staged.name == label) {
                "Could not finish the duplicate record. Check that its name is available."
            }
            return Record(staged, id)
        } catch (failure: Exception) {
            staged.delete()
            throw failure
        }
    }

    // One index per library read, so newly added and removed packages are reflected on reopening.
    inner class PackageLabels {
        private val catalog = Catalog(this@Shelf)
        private val products = mutableMapOf<Pair<Int, String>, String>()
        private val byChip = mutableMapOf<Int, Map<String, Pair<String, String>>>()

        private fun index(key: Int): Map<String, Pair<String, String>> {
            val known = ctx.getSharedPreferences("packages", 0)
            val labels = mutableMapOf<String, Pair<String, String>>()
            val hashes = mutableMapOf<String, String>()
            for (file in firmwareFiles().sortedBy { it.name }) {
                val name = file.name ?: continue
                if (!name.endsWith(".fwsc", true)) continue
                runCatching {
                    val pkg = FirmwarePackage.inspect(bytes(file))
                    val code = appFingerprint(pkg.flashImage, key)
                    val previous = hashes.putIfAbsent(code, pkg.sha256)
                    if (previous == null) {
                        val meta = known.getString(pkg.sha256, null)?.let(::JSONObject)
                        val family = meta?.optString("name").orEmpty()
                        val title = if (family.isBlank()) name.dropLast(5)
                            else "$family ${meta?.optString("version").orEmpty()}".trim()
                        products[key to code] = pkg.identity.toString()
                        labels[code] = title to family
                    } else if (previous != pkg.sha256) {
                        // Distinct packages may share application code but bundle different resources.
                        products.remove(key to code)
                        labels.remove(code)
                    }
                }
            }
            return labels
        }

        fun match(fingerprint: String, key: Int) = byChip.getOrPut(key) { index(key) }[fingerprint]

        fun product(fingerprint: String, key: Int): String? {
            match(fingerprint, key)
            return products[key to fingerprint]
        }

        fun recognize(save: Save): Save {
            if (!save.label.matches(Regex("FM-1_[0-9]+"))) return save
            val title = runCatching {
                val key = save.info.getString("chip key").removePrefix("0x").toInt(16)
                val labels = byChip.getOrPut(key) { index(key) }
                if (labels.isEmpty()) return@runCatching null
                labels[appFingerprint(readSave(save), key)]?.first
            }.getOrNull() ?: return catalogLabel(save)
            return save.copy(recognizedTitle = title)
        }

        fun catalogLabel(save: Save): Save {
            if (!save.label.matches(Regex("FM-1_[0-9]+"))) return save
            val title = catalog.titleForProduct(save.info.optString("product").ifBlank { save.label }) ?: return save
            return save.copy(recognizedTitle = title)
        }
    }

    private fun recordHistory(record: Record, scan: RecordLibraryScan?): List<Save> {
        if (scan == null) return history(record)
        return scan.history(record) {
            val files = scan.children(record.dir).filterNot { it.directory }.associateBy { it.name }
            files.values.mapNotNull { bin ->
                if (!bin.name.endsWith(".bin", true)) return@mapNotNull null
                val side = files[bin.name.substringBeforeLast('.') + ".json"] ?: return@mapNotNull null
                saveFromMetadata(bin.file, scan.json(side)) { bin.modified }
            }.sortedByDescending { it.time }
        }
    }

    fun history(r: Record): List<Save> {
        val files = r.dir.listFiles().associateBy { it.name }
        return files.values
            .filter { it.name?.endsWith(".bin", true) == true }
            .mapNotNull { bin ->
                val side =
                    files[bin.name!!.substringBeforeLast('.') + ".json"] ?: return@mapNotNull null
                saveFromMetadata(bin, json(side), bin::lastModified)
            }
            .sortedByDescending { it.time }
    }

    private fun saveFromMetadata(bin: DocumentFile, info: JSONObject, modified: () -> Long): Save {
        val time = info.optLong("captured", 0).takeIf { it > 0 } ?: runCatching {
            java.time.LocalDateTime.parse(info.getString("saved"), DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrElse { modified() }
        return Save(bin, info, time)
    }

    fun save(
        record: Record,
        image: ByteArray,
        info: DeviceDiagnostics,
        title: String,
        product: String,
        family: String,
        liveLabel: String? = null,
        model: String = "FM-1",
    ): Save {
        require(image.size == FlashLayout.SIZE)
        val digest = platformSha256(image)
        // Unreadable history must never keep the new verified snapshot from being saved.
        val previous = runCatching { history(record).firstOrNull() }.getOrNull()
        val now = ZonedDateTime.now()
        val timestampedName =
            safeName(title) +
                "_" +
                now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss-SSSxx"))
        var stem = timestampedName
        var suffix = 2
        while (record.dir.findFile("$stem.bin") != null || record.dir.findFile("$stem.json") != null) {
            stem = "$timestampedName-${suffix++}"
        }
        val j =
            JSONObject()
                .put("model", model)
                .put("firmware", product)
                .put("firmware name", title)
                .put("editorFirmwareLabel", liveLabel)
                .put(
                    "bootloader",
                    FlashLayout.analyze(image, info.chipKey).bootloader ?: "stock or unknown",
                )
                .put("product", product)
                .put(
                    "app",
                    if (runCatching { FlashLayout.checkApp(image, info.chipKey) }.isSuccess) "OK"
                    else "unknown",
                )
                .put("chip key", "0x%04X".format(info.chipKey))
                .put("flash", "0x%06X".format(info.flashId))
                .put("unit id", info.uid)
                .put("loader", info.loader)
                .put("sha256", digest)
                .put("app fingerprint", runCatching { appFingerprint(image, info.chipKey) }.getOrNull())
                .put("saved", now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")))
                .put("captured", now.toInstant().toEpochMilli())
                .put("tool", "jukebox ${BuildConfig.VERSION_NAME}")
                .put("family", family)
        val bin = put(record.dir, "$stem.bin", image)
        try {
            metadata(record.dir, "$stem.json", j)
        } catch (e: Exception) {
            bin.delete()
            throw e
        }
        // Both new files have been flushed and read back by put() before retiring the old pair.
        if (previous != null && info.uid != null &&
            previous.info.optString("unit id").equals(info.uid, true) &&
            previous.info.optString("sha256").equals(digest, true)) {
            val oldSide = previous.file.name?.let { record.dir.findFile(it.substringBeforeLast('.') + ".json") }
            if (oldSide != null && runCatching { readSave(previous).contentEquals(image) }.getOrDefault(false)) {
                check(previous.file.delete() && oldSide.delete()) {
                    "New backup saved and verified. Could not remove the previous duplicate."
                }
            }
        }
        return Save(bin, j, j.getLong("captured"))
    }

    fun readSave(save: Save): ByteArray =
        bytes(save.file, FlashLayout.SIZE).also {
            require(
                it.size == FlashLayout.SIZE &&
                    platformSha256(it).equals(save.info.getString("sha256"), true)
            ) {
                "Backup checksum mismatch"
            }
        }
}
