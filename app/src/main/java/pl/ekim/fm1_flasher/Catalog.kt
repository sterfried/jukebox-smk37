package pl.ekim.fm1_flasher

import android.util.AtomicFile
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

data class Release(
    val name: String,
    val version: String,
    val hash: String,
    val product: String,
    val chip: String,
    val repo: String = "",
    val url: String = "",
    val author: String = "",
    val local: DocumentFile? = null,
    val pickedFile: Boolean = false,
    val hubUrl: String = "",
    val website: String = "",
    val categories: Set<String> = emptySet(),
    val offlineReady: Boolean = local != null,
    val description: String = "",
) {
    val projectKey get() = "${repo.lowercase(java.util.Locale.ROOT)}|${name.lowercase(java.util.Locale.ROOT)}"

    internal val isShrub get() = name.equals("SHRUB", ignoreCase = true)

    val canInstall get() = local != null || url.isNotBlank() || hubUrl.isNotBlank()

    val title
        get() = "$name $version".trim()
}

class Catalog(private val shelf: Shelf, private val fetchHub: (() -> ByteArray)? = null) {
    private companion object {
        const val SHRUB_BUILD = "https://shrub.audio/editor/build.json"
        const val SHRUB_PACKAGE = "https://shrub.audio/editor/firmware/SHRUB.fwsc"
    }

    var needsRetry = false
        private set
    private val cache = AtomicFile(File(shelf.ctx.filesDir, "hub.json"))
    var hubCheckedAt = 0L
        private set
    var status = ""

    private fun download(address: String, limit: Int, binary: Boolean = false): ByteArray {
        val u = URL(address)
        require(
            u.protocol == "https" &&
                (u.host in setOf("api.github.com", "raw.githubusercontent.com", "thefirmwarehub.com", "github.com") ||
                    address in setOf(SHRUB_BUILD, SHRUB_PACKAGE, ShrubPresetBank.URL))
        )
        val c = u.openConnection() as HttpURLConnection
        try {
            if (u.host == "shrub.audio") {
                c.instanceFollowRedirects = false
                c.useCaches = false
            }
            c.connectTimeout = 8000
            c.readTimeout = 16000
            c.setRequestProperty("User-Agent", "jukebox-fm1/${BuildConfig.VERSION_NAME}")
            c.setRequestProperty(
                "Accept",
                if (binary) "application/octet-stream" else "application/json",
            )
            return c.inputStream.bounded(limit)
        } finally {
            c.disconnect()
        }
    }

    internal fun cachedHub(): List<Release>? =
        runCatching { parse(JSONObject(String(cache.readFully()))) }.getOrNull()

    private fun online(refresh: Boolean = false): List<Release> {
        val prefs = shelf.ctx.getSharedPreferences("catalog", 0)
        val now = System.currentTimeMillis()
        val cached = cachedHub()
        // v1 stored "attempt" before opening the connection, even when it was offline.
        // Only a complete usable catalog earns the daily refresh interval.
        val lastSuccess = prefs.getLong("success", cache.baseFile.lastModified())
        if (!refresh && !cached.isNullOrEmpty() && now - lastSuccess in 0 until 86_400_000L) {
            hubCheckedAt = lastSuccess
            return cached
        }
        return try {
            val bytes = fetchHub?.invoke() ?: download("https://thefirmwarehub.com/catalog.json", 6 * 1024 * 1024)
            val entries = parse(JSONObject(String(bytes)))
            check(entries.isNotEmpty()) { "Empty catalog" }
            val stream = cache.startWrite()
            try {
                stream.write(bytes)
                cache.finishWrite(stream)
            } catch (e: Exception) {
                cache.failWrite(stream)
                throw e
            }
            prefs.edit().putLong("success", now).remove("attempt").apply()
            hubCheckedAt = now
            entries
        } catch (e: Exception) {
            needsRetry = true
            status = if (cached.isNullOrEmpty()) "Couldn’t load The Firmware Hub. Connect to the internet and tap refresh."
                     else "Couldn’t refresh The Firmware Hub. Showing the saved catalog."
            cached.orEmpty()
        }
    }

    private fun parse(j: JSONObject): List<Release> {
        val rows = j.getJSONArray("firmwares")
        val result = mutableListOf<Release>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val repo = row.optString("repo")
            val asset = row.optString("asset").substringBefore(' ')
            val url =
                if (
                    repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) &&
                        asset.matches(Regex("[0-9]+"))
                )
                    "https://api.github.com/repos/$repo/releases/assets/$asset"
                else ""
            val path = row.optString("pkg").removePrefix("/")
            val hubUrl = if (path.matches(Regex("""fw/[A-Za-z0-9_./+-]+\.fwsc""", RegexOption.IGNORE_CASE)) &&
                path.split('/').none { it == "." || it == ".." }
            ) "https://thefirmwarehub.com/$path" else ""
            val website = runCatching { java.net.URI(row.optString("site")) }.getOrNull()
                ?.takeIf { it.scheme.equals("https", true) && it.host != null && it.userInfo == null }
                ?.toString() ?: repo.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) }
                ?.let { "https://github.com/$it" }.orEmpty()
            if (
                row.optString("product").matches(Regex("FM-1_[0-9]+")) &&
                    row.optString("sha256").matches(Regex("[0-9a-f]{64}"))
            )
                result +=
                    Release(
                        row.getString("name"),
                        row.optString("version"),
                        row.getString("sha256"),
                        row.getString("product"),
                        row.optString("chip"),
                        repo,
                        url,
                        row.optString("author"),
                        hubUrl = hubUrl,
                        website = website,
                        categories = firmwareTags(row.opt("kind"), row.opt("kinds")),
                        description = (row.opt("what") as? String).orEmpty().trim(),
                    )
        }
        j.optJSONObject("stock")?.let { row ->
            if (row.optString("sha256") == FlashWritePlan.STOCK_V15)
                result +=
                    Release(
                        "M-VAVE stock",
                        "015",
                        FlashWritePlan.STOCK_V15,
                        "FM-1_015",
                        "any",
                        "m-vave/fm1_open",
                        row.getString("source")
                            .replace("https://github.com/", "https://raw.githubusercontent.com/")
                            .replace("/blob/", "/"),
                        "M-VAVE",
                        website = "https://github.com/m-vave/fm1_open",
                    )
        }
        return result
    }

    // A catalog label is a display hint. It never authorizes a firmware update or a write.
    private val identityTitles by lazy {
        val bundled = shelf.ctx.assets.open("firmware-identities.json").bufferedReader().use { it.readText() }
        val saved = runCatching { parse(JSONObject(String(cache.readFully()))) }.getOrDefault(emptyList())
        (parse(JSONObject(bundled)) + saved).groupBy { it.product }
    }

    private fun releaseForProduct(product: String): Release? {
        if (product == "FM-1_015" || product == "FM-1_016") return null
        if (!product.matches(Regex("FM-1_[0-9]{4,16}"))) return null
        val matching = identityTitles[product].orEmpty().distinctBy { it.hash to it.title }
        return matching.singleOrNull()?.takeIf { it.name.isNotBlank() && it.version.isNotBlank() }
    }

    fun titleForProduct(product: String): String? = releaseForProduct(product)?.title

    fun nameForProduct(product: String): String? = when (product) {
        "FM-1_015", "FM-1_016" -> "M-VAVE stock"
        else -> releaseForProduct(product)?.name
    }

    private data class LocalInstaller(val hash: String, val product: String)

    private fun identifyInstaller(file: DocumentFile): LocalInstaller {
        val stamp = file.lastModified()
        val size = file.length()
        val index = shelf.ctx.getSharedPreferences("catalog-local-installers", 0)
        val key = file.uri.toString()
        if (stamp > 0 && size > 0) {
            val cached = runCatching { index.getString(key, null)?.let(::JSONObject) }.getOrNull()
            if (cached?.optLong("stamp") == stamp && cached.optLong("size") == size) {
                return LocalInstaller(cached.getString("hash"), cached.getString("product"))
            }
        }
        val pkg = FirmwarePackage.inspect(shelf.bytes(file))
        val product = pkg.identity.toString()
        if (stamp > 0 && size > 0) index.edit().putString(key, JSONObject()
            .put("stamp", stamp).put("size", size).put("hash", pkg.sha256).put("product", product).toString()).apply()
        return LocalInstaller(pkg.sha256, product)
    }

    fun list(chip: String?, refresh: Boolean = false): List<Release> {
        val hub = online(refresh)
        val shrub = if (fetchHub != null) null else runCatching { refreshShrub(refresh) }.getOrElse {
            cachedShrub()
        }
        return withLocalInstallers(hub + listOfNotNull(shrub))
            .filter { chip == null || it.chip != "old" || chip == "old" }
    }

    private fun shrubEntry(version: String, hash: String, product: String) = Release(
        "SHRUB", version, hash, product, "unknown", url = SHRUB_PACKAGE, author = "Steve Duda / Xfer Records",
        website = "https://shrub.audio/", categories = setOf("synth", "groove"),
        description = "A Serum-inspired wavetable synth with a sequencer, drum synth, bassline, and browser editor.",
    )

    private val shrubPrefs get() = shelf.ctx.getSharedPreferences("shrub-catalog", 0)

    internal fun cachedShrub(): Release? = runCatching {
        val row = JSONObject(shrubPrefs.getString("release", null) ?: return null)
        shrubEntry(row.getString("version"), row.getString("hash"), row.getString("product"))
    }.getOrNull()

    internal fun refreshShrub(force: Boolean, fetch: (String, Int, Boolean) -> ByteArray = ::download): Release {
        fun build() = JSONObject(fetch(SHRUB_BUILD, 16 * 1024, false).decodeToString())
        fun buildKey(row: JSONObject) = listOf(row.optString("firmware"), row.optString("commit"), row.optString("date"))
        val current = build()
        val version = current.getString("firmware")
        require(version.matches(Regex("""\d+(\.\d+)+"""))) { "SHRUB advertised an invalid version." }
        val key = buildKey(current)
        if (!force && shrubPrefs.getString("build", null) == key.joinToString("|")) {
            cachedShrub()?.let { return it }
        }
        val pkg = FirmwarePackage.inspect(fetch(SHRUB_PACKAGE, FirmwarePackage.MAX_SIZE, true))
        require(buildKey(build()) == key) { "SHRUB changed while refreshing. Try refreshing the list again." }
        PackageInstall(pkg)
        val row = JSONObject().put("version", version).put("hash", pkg.sha256).put("product", pkg.identity.toString())
        shrubPrefs.edit().putString("release", row.toString()).putString("build", key.joinToString("|")).apply()
        return shrubEntry(version, pkg.sha256, pkg.identity.toString())
    }

    internal fun withLocalInstallers(catalog: List<Release>): List<Release> {
        val published = catalog.associateBy { it.hash }
        val available = published.toMutableMap()
        val bundled = identityTitles.values.flatten().distinctBy { it.hash }
        val exact = bundled.associateBy { it.hash }
        val projects = (catalog + bundled).groupBy { firmwareNameKey(it.name) }
        val preference = compareBy<Release> { it.repo.isNotBlank() }
            .thenBy { firmwareNameKey(it.name) in projects }
            .thenBy { it.version.isNotBlank() }
            .thenBy { it.local?.parentFile?.uri?.let { parent -> parent != shelf.firmware.uri } == true }
        var invalid = 0
        for (file in shelf.firmwareFiles().filter { it.name?.endsWith(".fwsc", true) == true }) {
            val item = runCatching {
                val pkg = identifyInstaller(file)
                val known = published[pkg.hash] ?: exact[pkg.hash]
                describeLocal(file, pkg, known, projects)
            }.getOrNull()
            if (item == null) invalid++
            else {
                val previous = available[item.hash]
                if (previous?.local == null || preference.compare(item, previous) > 0) available[item.hash] = item
            }
        }
        if (invalid > 0) status += " $invalid unreadable package(s)."
        return available.values
            .sortedWith(compareBy<Release> { it.name.lowercase(java.util.Locale.ROOT) }.then(newestFirmwareFirst))
    }

    private fun storedRelease(hash: String, product: String): Release? = runCatching {
        val j = shelf.ctx.getSharedPreferences("packages", 0).getString(hash, null)?.let(::JSONObject) ?: return null
        Release(j.getString("name"), j.getString("version"), hash, product, j.getString("chip"),
            j.optString("repo"), author = j.optString("author"), website = j.optString("website"),
            categories = readFirmwareTags(j), description = j.optString("description"))
    }.getOrNull()

    private fun describeLocal(
        file: DocumentFile,
        pkg: LocalInstaller,
        exact: Release?,
        projects: Map<String, List<Release>>,
    ): Release {
        fun project(key: String): Release? {
            val matches = projects[key].orEmpty()
            val repos = matches.map { it.repo.lowercase(java.util.Locale.ROOT) }.filter(String::isNotBlank).distinct()
            return if (repos.size <= 1) matches.firstOrNull { it.repo.isNotBlank() } ?: matches.firstOrNull()
            else null
        }
        val (fileTitle, fileVersion) = installerNameAndVersion(requireNotNull(file.name), pkg.hash)
        val saved = storedRelease(pkg.hash, pkg.product)?.takeUnless {
            fileVersion.isNotBlank() && (it.version.isBlank() || it.version == pkg.product.substringAfter('_'))
        }
        val label = exact ?: saved ?: Release(fileTitle, fileVersion, pkg.hash, pkg.product, "unknown")
        val canonical = project(firmwareNameKey(label.name)) ?: if (exact == null && saved == null) {
            // Some installers omit the instrument suffix used in the catalog title.
            project(firmwareNameKey(label.name) + "1")
                ?: label.name.takeIf { Regex(".*[-_ ]1$").matches(it) }
                    ?.dropLast(2)?.let { project(firmwareNameKey(it)) }
                ?: if (LoomRelease.parse(FirmwareIdentity("FM-1", pkg.product.substringAfter('_'))) != null)
                    project("loom8") else null
        } else null
        val sameProject = canonical?.takeIf {
            label.repo.isBlank() || it.repo.isBlank() || label.repo.equals(it.repo, true)
        }
        return label.copy(
            name = sameProject?.name ?: label.name,
            repo = label.repo.ifBlank { sameProject?.repo.orEmpty() },
            author = label.author.ifBlank { sameProject?.author.orEmpty() },
            website = label.website.ifBlank { sameProject?.website.orEmpty() },
            categories = label.categories + sameProject?.categories.orEmpty(),
            description = label.description.ifBlank { sameProject?.description.orEmpty() },
            product = pkg.product,
            local = file,
        ).let { it.copy(offlineReady = offlineReady(pkg, it)) }
    }

    private fun offlineReady(pkg: LocalInstaller, release: Release): Boolean {
        val repo = release.repo
        fun has(folder: String, vararg files: String): Boolean {
            val directory = shelf.firmware.findFile(folder) ?: return false
            return files.all { directory.findFile(it)?.isFile == true }
        }
        if (release.isShrub) return has(shrubFolder(release), ShrubPresetBank.FILE)
        val vnl = runCatching { VnlReleases.version(pkg.hash, pkg.product, repo) }.getOrElse { return false }
        if (vnl != null) return has("VNL-1-$vnl", "vnl-1-$vnl-bank.bin")
        val loom = LoomRelease.parse(FirmwareIdentity("FM-1", pkg.product.substringAfter('_')))
        if (loom != null) {
            val known = knownLoomReleases()[pkg.hash]
            return has(loom.folder, "factory.bin") &&
                (known != null || has(loom.folder, "factory.json")) &&
                (known?.resource != true || has(loom.folder, "loom-${loom.label}-res.bin"))
        }
        if (pkg.product == "FM-1_123" || repo.equals("HistoryOfSky/m-pyre", true)) {
            if (pkg.hash == "aa6ed19b0cc13b703cfefb5fb972cb8e4f881a93894eba2d72944447e7430728")
                return has("M-PYRE-1.0.3", "soundpack.bin")
            val folder = shelf.firmware.findFile(safeName("M-PYRE-${release.version}")) ?: return false
            val receipt = folder.findFile("soundpack.json") ?: return false
            return folder.findFile("soundpack.bin")?.isFile == true &&
                runCatching { shelf.json(receipt).optString("firmware") == pkg.hash }.getOrDefault(false)
        }
        return true
    }

    // GitHub attests the asset digest. Chip support remains unknown unless the hub indexed these
    // exact bytes.
    fun earlier(current: Release, page: Int): Pair<List<Release>, Boolean> {
        require(page > 0 && Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(current.repo))
        val base = "https://api.github.com/repos/${current.repo}/releases"
        require(current.url.startsWith("$base/assets/"))
        val meta = JSONObject(String(download(current.url, 512 * 1024)))
        fun stem(filename: String) =
            filename
                .lowercase()
                .removeSuffix(".fwsc")
                .replace(Regex("""[-_. ]?v?\d+(?:[._-]\d+)+(?:[-_.]?\d+)*$"""), "")
                .trimEnd('-', '_', '.')
        val filename = meta.getString("name")
        val releases = JSONArray(String(download("$base?per_page=30&page=$page", 4 * 1024 * 1024)))
        val found = mutableListOf<Release>()
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val assets = release.getJSONArray("assets")
            for (a in 0 until assets.length()) {
                val asset = assets.getJSONObject(a)
                val file = asset.optString("name")
                val digest = asset.optString("digest").removePrefix("sha256:")
                if (
                    !file.endsWith(".fwsc", true) ||
                        stem(file) != stem(filename) ||
                        !digest.matches(Regex("[0-9a-f]{64}")) ||
                        asset.optLong("size") !in 960L..FirmwarePackage.MAX_SIZE.toLong()
                )
                    continue
                found +=
                    Release(
                        current.name,
                        release.getString("tag_name"),
                        digest,
                        "",
                        "unknown",
                        current.repo,
                        "$base/assets/${asset.getLong("id")}",
                        current.author,
                    )
            }
        }
        val indexed = cachedHub().orEmpty().associateBy { it.hash }
        return found.distinctBy { it.hash }.map { indexed[it.hash] ?: it } to
            (releases.length() == 30)
    }

    fun pickedPackage(file: DocumentFile, chip: String): Release {
        val bytes = shelf.bytes(file)
        val pkg = runCatching { FirmwarePackage.inspect(bytes) }.getOrElse { e ->
            // Profiles are FM-1s: say so plainly when the file is SMK-37 firmware.
            val other = runCatching { FirmwarePackage.inspectSmk37(bytes).identity }.getOrNull() ?: throw e
            Board.requireMatch(Board.FM1, Board.ofFirmware(other))
            throw e
        }
        val known = if (pkg.sha256 == FlashWritePlan.STOCK_V15)
            Release("M-VAVE stock", "015", pkg.sha256, pkg.identity.toString(), "any")
        else identityTitles[pkg.identity.toString()].orEmpty().lastOrNull { it.hash == pkg.sha256 }
        val shrub = cachedShrub()
        val projects = (cachedHub().orEmpty() + listOfNotNull(shrub) + identityTitles.values.flatten())
            .groupBy { firmwareNameKey(it.name) }
        val release = describeLocal(file, LocalInstaller(pkg.sha256, pkg.identity.toString()),
            known ?: shrub?.takeIf { it.hash == pkg.sha256 }, projects)
        require(release.chip != "old" || chip == "old") { "This firmware requires an old-chip FM-1." }
        return release.copy(local = file, pickedFile = true)
    }

    internal fun associateHistorical(releases: List<Release>, local: List<Release>): List<Release> {
        val byHash = local.filter { it.local != null }.associateBy { it.hash }
        return releases.map { release ->
            val saved = byHash[release.hash] ?: return@map release
            release.copy(
                product = release.product.ifBlank { saved.product },
                chip = release.chip.takeUnless { it == "unknown" } ?: saved.chip,
                local = saved.local,
                offlineReady = saved.offlineReady,
                author = release.author.ifBlank { saved.author },
                website = release.website.ifBlank { saved.website },
                categories = release.categories + saved.categories,
                description = release.description.ifBlank { saved.description },
            ).also(::rememberPackage)
        }
    }

    internal fun deleteOffline(versions: List<Release>) {
        val selected = versions.associateBy { it.hash }
        val files = shelf.firmwareFiles().mapNotNull { file ->
            if (file.name?.endsWith(".fwsc", true) != true) return@mapNotNull null
            val candidate = if (versions.any { it.local?.uri == file.uri }) true
                else runCatching { identifyInstaller(file).hash in selected }.getOrDefault(false)
            if (!candidate) return@mapNotNull null
            val hash = FirmwarePackage.sha256(shelf.bytes(file))
            val release = selected[hash] ?: return@mapNotNull null
            file to release
        }
        check(files.isNotEmpty()) { "The offline installer is no longer available." }
        for ((parent, copies) in files.groupBy { it.first.parentFile }) {
            val uris = copies.map { it.first.uri }.toSet()
            val release = copies.first().second
            val folderName = parent?.name.orEmpty()
            val identity = FirmwareIdentity("FM-1", release.product.substringAfter('_'))
            val vnl = runCatching { VnlReleases.version(release.hash, release.product, release.repo) }.getOrNull()
            val managed = archiveFolder(release, identity, vnl)
            val dedicated = parent != null && parent.uri != shelf.firmware.uri &&
                (folderName == managed ||
                    firmwareNameKey(folderName) == firmwareNameKey("${release.name} ${release.versionKey}"))
            val children = if (dedicated) requireNotNull(parent).listFiles().toList() else emptyList()
            val exclusive = children.isNotEmpty() && children.none {
                it.name?.endsWith(".fwsc", true) == true && it.uri !in uris
            }
            val companions = if (exclusive) children.filter {
                it.isFile && companionOf(folderName, it.name.orEmpty())
            } else emptyList()
            if (exclusive && children.all { it.uri in uris || it in companions }) {
                check(requireNotNull(parent).delete()) { "Could not delete $folderName." }
            } else {
                for (file in copies.map { it.first } + companions) {
                    check(file.delete()) { "Could not delete ${file.name}." }
                }
            }
        }
    }

    private fun companionOf(folder: String, file: String): Boolean = when {
        folder.startsWith("LOOM-8-") -> file in setOf("factory.bin", "factory.json",
            "loom-${folder.removePrefix("LOOM-8-")}-res.bin")
        folder.startsWith("VNL-1-") -> file == "vnl-1-${folder.removePrefix("VNL-1-")}-bank.bin"
        folder.startsWith("SHRUB-") -> file in setOf(
            ShrubPresetBank.FILE, "general-midi.shrubbank", "mental-modulations.shrubbank", "juneau.shrubbank",
        )
        folder.startsWith("M-PYRE-") -> file in setOf("soundpack.bin", "soundpack.json")
        else -> file.equals("soundpack.bin", true) || file.equals("factory.bin", true)
    }

    private fun archiveFolder(release: Release, identity: FirmwareIdentity, vnl: String?): String? =
        LoomRelease.parse(identity)?.folder ?: when {
            vnl != null -> "VNL-1-$vnl"
            release.isShrub -> shrubFolder(release)
            release.hash == "aa6ed19b0cc13b703cfefb5fb972cb8e4f881a93894eba2d72944447e7430728" -> "M-PYRE-1.0.3"
            identity.toString() == "FM-1_123" || release.repo.equals("HistoryOfSky/m-pyre", true) ->
                safeName("M-PYRE-${release.version}")
            else -> null
        }

    private fun shrubFolder(release: Release) = safeName("SHRUB-${release.versionKey}")

    internal fun prepareShrubBank(
        release: Release,
        fetch: (String) -> ByteArray = { download(it, ShrubPresetBank.MAX_BYTES, true) },
    ): ShrubPresetBank {
        require(release.isShrub)
        val folder = shelf.folder(shelf.firmware, shrubFolder(release))
        folder.findFile(ShrubPresetBank.FILE)?.let {
            return ShrubPresetBank(shelf.bytes(it, ShrubPresetBank.MAX_BYTES))
        }
        val data = fetch(ShrubPresetBank.URL)
        val bank = ShrubPresetBank(data)
        shelf.put(folder, ShrubPresetBank.FILE, data)
        return bank
    }

    private data class PublishedLoom(
        val version: String,
        val resource: Boolean,
        val snapshot: String,
        val bankHash: String,
    )

    private fun knownLoomReleases() = shelf.ctx.assets.open("loom/releases.tsv").bufferedReader().useLines { lines ->
        lines.map { it.split('\t') }.associate { (version, sha, external, snapshot, bankHash) ->
            sha to PublishedLoom(version, external == "1", snapshot, bankHash)
        }
    }

    internal fun prepareLoomResource(
        install: PackageInstall,
        fetch: (String, Int, Boolean) -> ByteArray = ::download,
    ): FlashResource? {
        val firmware = install.firmware
        val version = LoomRelease.parse(firmware.identity) ?: return null
        val release = knownLoomReleases()[firmware.sha256] ?: return null
        if (release.version != version.label || !release.resource) return null
        val folder = shelf.folder(shelf.firmware, version.folder)
        val name = "loom-${version.label}-res.bin"
        val existing = folder.findFile(name)
        val bytes = if (existing != null) shelf.bytes(existing, 0x16000)
            else fetch("https://github.com/charlesvestal/fm1-loom/releases/download/v${version.label}/$name", 0x16000, true)
        require(platformSha256(bytes) == "fc536ab774ee68cc22975d56d04f272d27f0e328962d1a904d5ffbacc65d8879") {
            "The LOOM-8 resource file does not match the release."
        }
        val resource = install.resource(FirmwarePackage.Part(101, "res.bin", 0xab000, bytes))
        if (existing == null) shelf.put(folder, name, bytes)
        return resource
    }

    internal fun prepareLoomBank(
        firmware: FirmwarePackage,
        fetch: (String, Int, Boolean) -> ByteArray = ::download,
    ): LoomBank? {
        val version = LoomRelease.parse(firmware.identity) ?: return null
        val folder = shelf.folder(shelf.firmware, version.folder)
        val bank = folder.findFile("factory.bin")
        val receipt = folder.findFile("factory.json")
        val known = knownLoomReleases()[firmware.sha256]?.takeIf { it.version == version.label }
        val limit = version.layout.capacity
        val cached = bank?.let { shelf.bytes(it, limit) }
        val repo = "charlesvestal/fm1-loom"
        fun snapshot(commit: String): String {
            require(commit.matches(Regex("[0-9a-f]{40}"))) { "Could not verify the LOOM-8 website snapshot." }
            return "https://raw.githubusercontent.com/$repo/$commit"
        }
        val data = when {
            known != null -> {
                val bytes = cached ?: fetch("${snapshot(known.snapshot)}/samples/factory.bin", limit, true)
                // The earlier local beta could save one of the source-built banks.
                val earlierBeta = when (version.layout) {
                    LoomBank.Layout.EARLY -> "a2f19523484870b119353ffaa0bfd6db538a7f2317611771fd03bf4d0e0768bf"
                    LoomBank.Layout.CURRENT -> "ad966ce12928e24263377811387d087a3724efc5384602a491e303a1fc055d01"
                }
                val hash = platformSha256(bytes)
                require(hash == known.bankHash || cached != null && version.label != "0.25" && hash == earlierBeta) {
                    "The LOOM-8 factory bank does not match the selected release."
                }
                bytes
            }
            cached != null && receipt != null -> {
                val meta = JSONObject(String(shelf.bytes(receipt, 4096)))
                require(meta.optString("firmware") == firmware.sha256 &&
                    meta.optString("bank") == platformSha256(cached)) { "The saved LOOM-8 bank no longer matches the installer." }
                cached
            }
            else -> {
                val ref = JSONObject(String(fetch("https://api.github.com/repos/$repo/git/ref/heads/gh-pages", 65536, false)))
                val commit = ref.getJSONObject("object").getString("sha")
                val root = snapshot(commit)
                val packageBytes = fetch("$root/firmware/loom-${version.label}.fwsc", FirmwarePackage.MAX_SIZE, true)
                require(platformSha256(packageBytes) == firmware.sha256) {
                    "The LOOM-8 website package differs from the selected installer."
                }
                val bytes = fetch("$root/samples/factory.bin", limit, true)
                LoomBank.factory(bytes, version.layout)
                check(cached == null || cached.contentEquals(bytes)) {
                    "A different factory.bin is already in ${version.folder}. Move it out and try again."
                }
                if (receipt == null) {
                    shelf.put(folder, "factory.json", JSONObject().put("firmware", firmware.sha256)
                        .put("bank", platformSha256(bytes)).put("website commit", commit).toString().toByteArray())
                }
                bytes
            }
        }
        val parsed = LoomBank.factory(data, version.layout)
        if (bank == null) shelf.put(folder, "factory.bin", data)
        return parsed
    }

    internal fun prepareVnlBank(
        firmware: FirmwarePackage,
        repo: String,
        fetch: (String, Int, Boolean) -> ByteArray = ::download,
    ): VnlBank? {
        val version = VnlReleases.version(firmware, repo) ?: return null
        val folder = shelf.folder(shelf.firmware, "VNL-1-$version")
        val name = "vnl-1-$version-bank.bin"
        val existing = folder.findFile(name)
        val bytes = if (existing != null) shelf.bytes(existing, VnlBank.SIZE)
            else fetch("https://github.com/${VnlReleases.REPO}/releases/download/v$version/$name", VnlBank.SIZE, true)
        require(platformSha256(bytes) == VnlReleases.BANK_HASH) {
            "The VNL-1 sample bank checksum does not match the release."
        }
        val bank = VnlBank(bytes)
        if (existing == null) shelf.put(folder, name, bytes)
        return bank
    }

    internal fun prepareSoundPack(r: Release, firmware: FirmwarePackage): SoundPack? {
        if (firmware.identity.toString() != "FM-1_123" &&
            !r.repo.equals("HistoryOfSky/m-pyre", true)) return null
        val authorRepo = "https://api.github.com/repos/HistoryOfSky/m-pyre/releases"
        val pinned = r.hash == "aa6ed19b0cc13b703cfefb5fb972cb8e4f881a93894eba2d72944447e7430728"
        val folder = shelf.folder(shelf.firmware, safeName(
            if (pinned) "M-PYRE-1.0.3" else "M-PYRE-${r.version}"
        ))
        val cached = folder.findFile("soundpack.bin")
        val metadata = folder.findFile("soundpack.json")
        val releaseAsset = if (pinned) null else if (cached != null && metadata != null) {
            JSONObject(String(shelf.bytes(metadata, 4096))).takeIf { it.optString("firmware") == r.hash }
        } else {
            val version = r.version.removePrefix("v")
            require(version.matches(Regex("[A-Za-z0-9._+-]+"))) { "The sound pack release is unknown." }
            val release = JSONObject(String(download("$authorRepo/tags/v$version", 512 * 1024)))
            val assets = release.getJSONArray("assets")
            val files = (0 until assets.length()).map(assets::getJSONObject)
            require(files.any { it.optString("name").endsWith(".fwsc", true) &&
                it.optString("digest") == "sha256:${r.hash}" }) { "The sound pack does not match this firmware release." }
            files.singleOrNull { it.optString("name") == "soundpack.bin" }
        }
        val digest = if (pinned) "a5ce2cdc28601891dfeec3c5d58387f24ee3ee4e19901a55c429bb891f2dbd34"
            else releaseAsset?.optString("digest")?.removePrefix("sha256:").orEmpty()
        require(digest.matches(Regex("[0-9a-f]{64}"))) { "No verified sound pack was published for this firmware." }
        val payload = if (cached != null) shelf.bytes(cached, SoundPack.SIZE) else {
            val source = if (pinned)
                "https://github.com/HistoryOfSky/m-pyre/releases/download/v1.0.3/soundpack.bin"
            else "$authorRepo/assets/${requireNotNull(releaseAsset).getLong("id")}"
            download(source, SoundPack.SIZE, true)
        }
        require(platformSha256(payload) == digest) { "The sound pack checksum does not match the release." }
        val pack = SoundPack(payload)
        if (cached == null) shelf.put(folder, "soundpack.bin", payload)
        if (!pinned && metadata == null) shelf.put(folder, "soundpack.json",
            JSONObject().put("firmware", r.hash).put("digest", "sha256:$digest").toString().toByteArray())
        return pack
    }

    internal data class PreparedInstaller(
        val bytes: ByteArray,
        val install: PackageInstall,
        val shrubPresets: Pair<ShrubPresetBank, String>?,
        val soundPack: SoundPack?,
        val loomBank: LoomBank?,
        val vnlBank: VnlBank?,
        val loomResource: FlashResource?,
    )

    internal fun prepareInstall(
        release: Release,
        update: Boolean,
        report: (String) -> Unit = {},
    ): PreparedInstaller {
        report("checking firmware")
        val bytes = prepare(release)
        val install = PackageInstall(FirmwarePackage.inspect(bytes))
        val firmware = install.firmware
        val shrubPresets = release.takeIf { it.isShrub && !update }?.let {
            check(firmware.parts.any { part -> part.type == 102 && part.name == "crcs.bin" } &&
                install.resources.any { resource -> resource.start == 0xea000 }) {
                "This installer does not match the SHRUB preset installation format."
            }
            report("checking the FjordLead 1 bank")
            prepareShrubBank(it) to it.versionKey
        }
        val soundPack = prepareSoundPack(release, firmware)
        if (LoomRelease.parse(firmware.identity) != null) report("checking the LOOM-8 factory sample bank")
        val loomBank = prepareLoomBank(firmware)
        val vnlBank = prepareVnlBank(firmware, release.repo)
        val loomResource = prepareLoomResource(install)
        return PreparedInstaller(bytes, install, shrubPresets, soundPack, loomBank, vnlBank, loomResource)
    }

    internal fun saveOffline(release: Release): List<Release> {
        val prepared = prepareInstall(release, update = false)
        val rows = recordPreparedInstaller(prepared.install.firmware)
        check(rows.any { it.hash == prepared.install.firmware.sha256 && it.offlineReady }) {
            "The firmware and its required files could not be saved for offline use."
        }
        return rows
    }

    fun prepare(r: Release): ByteArray =
        prepare(r) { download(it, FirmwarePackage.MAX_SIZE, true) }

    internal fun prepare(r: Release, fetch: (String) -> ByteArray): ByteArray {
        require(r.canInstall) { "No firmware package is available for this version." }
        fun verify(data: ByteArray) = data.also {
            if (r.url == SHRUB_PACKAGE && FirmwarePackage.sha256(data) != r.hash) {
                error("The SHRUB download changed. Tap refresh list and try again.")
            }
            FirmwarePackage.parse(
                data, r.hash, r.product.ifBlank { FirmwarePackage.productPrefix(data) },
            )
        }
        val data = when {
            r.local?.isFile == true -> verify(shelf.bytes(r.local))
            r.url.isBlank() -> verify(fetch(r.hubUrl))
            r.hubUrl.isBlank() -> verify(fetch(r.url))
            else -> try {
                verify(fetch(r.url))
            } catch (primary: Exception) {
                if (primary is InterruptedException || primary is java.util.concurrent.CancellationException) throw primary
                try {
                    verify(fetch(r.hubUrl))
                } catch (fallback: Exception) {
                    if (fallback !== primary) fallback.addSuppressed(primary)
                    throw fallback
                }
            }
        }
        val pkg = FirmwarePackage.inspect(data)
        val loom = LoomRelease.parse(pkg.identity)
        val vnl = VnlReleases.version(pkg, r.repo)
        var cached = r.local
        if (r.local?.isFile != true || r.pickedFile || loom != null || vnl != null || r.isShrub) {
            val name = loom?.let { "loom-${it.label}" }
                ?: safeName(if (r.pickedFile) r.local!!.name!!.substringBeforeLast('.') else r.title)
            val folder = archiveFolder(r, pkg.identity, vnl)?.let { shelf.folder(shelf.firmware, it) } ?: shelf.firmware
            val existing = folder.findFile("$name.fwsc")
            cached = if (existing == null || !shelf.bytes(existing).contentEquals(data)) {
                val file = if (existing == null) "$name.fwsc" else "$name-${r.hash}.fwsc"
                val same = folder.findFile(file)
                same?.also { check(shelf.bytes(it).contentEquals(data)) } ?: shelf.put(folder, file, data)
            } else existing
        }
        rememberPackage(r)
        runCatching {
            val ready = offlineReady(LocalInstaller(pkg.sha256, pkg.identity.toString()), r)
            CatalogSnapshot(shelf).putInstaller(r.copy(local = cached, pickedFile = false, offlineReady = ready))
        }
        return data
    }

    internal fun recordPreparedInstaller(pkg: FirmwarePackage) =
        CatalogSnapshot(shelf).update { releases ->
            releases.map {
                if (it.hash != pkg.sha256 || it.local == null) it
                else it.copy(offlineReady = offlineReady(LocalInstaller(pkg.sha256, pkg.identity.toString()), it))
            }
        }

    private fun rememberPackage(r: Release) {
        shelf.ctx
            .getSharedPreferences("packages", 0)
            .edit()
            .putString(
                r.hash,
                JSONObject()
                    .put("name", r.name)
                    .put("version", r.version)
                    .put("chip", r.chip)
                    .put("repo", r.repo)
                    .put("author", r.author).put("description", r.description)
                    .put("website", r.website).put("categories", JSONArray(r.categories))
                    .toString(),
            )
            .apply()
    }
}
