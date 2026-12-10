package pl.ekim.fm1_flasher

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * The SMK-37 firmware list from two sources, merged by package SHA-256:
 *
 * - mutant.cloud (konsumer/mutantcloud), the FM-1 / SMK-37 hub where makers manage their own listings. Its
 *   /firmware.json lists each firmware's current release and prerelease with their packages, each with its
 *   product (`SMK-37 Elite_992`), SHA-256 and size, mostly on the makers' own GitHub releases.
 * - genkigenki's SMK-37 install page (below), whose SMK-37 builds are not all on mutant.cloud as the same files.
 *
 * The SMK-37 firmware list, from genkigenki's SMK-37 install page (genkigenki.github.io/smk37), the list the
 * fm1-emu emulator's SMK-37 page also uses. The page carries a machine-readable list (`const FW = [...]`): each
 * firmware with one package per model (SMK-37 Pro, SMK-37 Elite, MKE-P37), each pinned by SHA-256 and size, and
 * a card per firmware naming its author, its SMK-37 porter and its source. The page's FM-1 entries are left out
 * (jukebox lists FM-1 firmware from The Firmware Hub). Packages belong to their makers (GPL-3.0 ports).
 *
 * Downloading only: a package is checked (size, SHA-256, its product, the SMK-37 board) and kept in the
 * library's smk37/firmware/ folder, out of the FM-1 firmware list's way. Nothing here installs.
 */
object Smk37Catalog {
    const val SITE = "https://genkigenki.github.io/smk37/"
    const val MUTANT = "https://mutant.cloud/firmware.json"
    const val CREDIT = "SMK-37 firmware lists from mutant.cloud and genkigenki's SMK-37 install page " +
        "(genkigenki.github.io/smk37). Packages belong to their makers."
    private const val HOST = "genkigenki.github.io"
    private const val LIST_LIMIT = 16 * 1024 * 1024

    /** Hosts the lists and packages may come from, redirects included (GitHub release downloads redirect). */
    private fun allowedHost(host: String) = host == "mutant.cloud" || host == "github.com" ||
        host.endsWith(".githubusercontent.com") || host.endsWith(".github.io")

    /** The page's model keys, by model name. */
    val modelKeys = linkedMapOf("SMK-37 Elite" to "elite", "SMK-37 Pro" to "pro", "MKE-P37" to "mke")

    data class Package(val model: String, val product: String, val url: String, val sha256: String, val size: Int) {
        /** The name it is published under. */
        val publishedName
            get() = url.substringAfterLast('/')

        /** The saved name: the published name plus the start of the SHA-256 (different packages share names). */
        val fileName
            get() = url.substringAfterLast('/').removeSuffix(".fwsc") + "-" + sha256.take(8) + ".fwsc"
    }

    data class Release(
        val id: String,
        val name: String,
        val version: String,
        val author: String?,
        val porter: String?,
        val source: String?,
        val about: String,
        val packages: Map<String, Package>,
        /** Where it is listed: mutant.cloud, genkigenki. */
        val listedOn: String = "genkigenki",
        /** The packages are a prerelease's (mutant.cloud lists one when the release has none for a model). */
        val prerelease: Boolean = false,
    ) {
        val credit
            get() = listOfNotNull(author?.let { "by $it" }, porter?.takeIf { it != author }?.let { "SMK-37 port by $it" })
                .joinToString(", ")
    }

    private fun text(html: String) = html.replace(Regex("<[^>]+>"), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#x27;", "'").replace("&#39;", "'")
        .replace("&quot;", "\"").replace(Regex("\\s+"), " ").trim()

    private class Card(val author: String?, val porter: String?, val source: String?, val about: String)

    /** The firmware cards: "new firmware · AUTHOR", or "based on BASE by AUTHOR · ...<br>SMK-37 port: <a>owner/repo</a>". */
    private fun cards(page: String): Map<String, Card> {
        val out = mutableMapOf<String, Card>()
        val article = Regex("<article class=\"card fw[^\"]*\"[^>]*? data-fw=\"([^\"]+)\"[^>]*>(.*?)</article>", RegexOption.DOT_MATCHES_ALL)
        for (m in article.findAll(page)) {
            val body = m.groupValues[2]
            val from = Regex("<div class=\"from\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1).orEmpty()
            val lines = from.split(Regex("<br\\s*/?>"))
            val first = lines[0]
            val second = lines.getOrElse(1) { "" }
            val origin = text(first.split(" · ")[0])
            val own = Regex("^GitHub: <a href=\"([^\"]+)\">([^<\\/]+)/").find(first)
            val port = if (Regex("SMK-37 (port|build)").containsMatchIn(second))
                Regex("<a href=\"([^\"]+)\">([^<]+)</a>").find(second) else null
            val author = when {
                own != null -> own.groupValues[2]
                first.startsWith("new firmware") -> text(first).split("·").last().trim()
                else -> Regex("^(?:new firmware|.*?\\bby) (.+)$").find(origin)?.groupValues?.get(1)
            }
            out[m.groupValues[1]] = Card(
                // (the name only: "Quixotic7, with the SMK-37 stock-mapping fix", "AntonioAltea, on zvenson's Dinghy")
                author?.substringBefore(", ")?.trim()?.takeIf { it.isNotBlank() },
                port?.groupValues?.get(2)?.substringBefore('/'),
                port?.groupValues?.get(1) ?: own?.groupValues?.get(1)
                    ?: Regex("<h3><a href=\"([^\"]+)\"").find(body)?.groupValues?.get(1),
                text(Regex("<p>(.*?)</p>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1).orEmpty()),
            )
        }
        return out
    }

    /** The SMK-37 firmwares the page lists: those with at least one SMK-37 board package. */
    fun parse(page: String): List<Release> {
        val list = Regex("const FW = (\\[.*?\\]);\\n", RegexOption.DOT_MATCHES_ALL).find(page)?.groupValues?.get(1)
            ?: error("The SMK-37 firmware list was not found on the page.")
        val json = JSONArray(list)
        val cards = cards(page)
        val releases = mutableListOf<Release>()
        for (i in 0 until json.length()) {
            val f = json.getJSONObject(i)
            val v = f.optJSONObject("v") ?: continue
            val packages = linkedMapOf<String, Package>()
            for ((model, key) in modelKeys) {
                val p = v.optJSONObject(key) ?: continue
                val product = p.optString("product")
                val sha = p.optString("sha256").lowercase()
                val pkg = p.optString("pkg")
                // Only well-formed entries for the model they are filed under.
                if (product.substringBeforeLast('_') != model || !Smk37Models.isProduct(product) ||
                    !sha.matches(Regex("[0-9a-f]{64}")) || pkg.isBlank()) continue
                val url = URL(URL(SITE), pkg)
                if (url.protocol != "https" || url.host != HOST) continue
                packages[model] = Package(model, product, url.toString(), sha, p.optInt("size"))
            }
            if (packages.isEmpty()) continue
            val id = f.optString("id")
            val card = cards[id]
            releases += Release(
                id,
                f.optString("name").replace(Regex(" — SMK-37 build$"), "").replace(Regex(" \\(SLOOP for the SMK-37\\)$"), ""),
                f.optString("version"),
                card?.author,
                card?.porter,
                card?.source,
                card?.about.orEmpty(),
                packages,
            )
        }
        return releases
    }

    private fun asset(a: JSONObject): Package? {
        val product = a.optString("product")
        val model = product.substringBeforeLast('_')
        val sha = a.optString("sha256").lowercase()
        val url = runCatching { URL(a.optString("url")) }.getOrNull() ?: return null
        if (!Smk37Models.isProduct(product) || !sha.matches(Regex("[0-9a-f]{64}")) || url.protocol != "https" ||
            !allowedHost(url.host) || !url.path.endsWith(".fwsc", true)) return null
        return Package(model, product, url.toString(), sha, a.optInt("size"))
    }

    /** mutant.cloud's /firmware.json: its SMK-37 firmwares (not tools, not archived) with SMK-37 packages. */
    fun parseMutant(json: String): List<Release> {
        val entries = JSONObject(json).getJSONArray("entries")
        val releases = mutableListOf<Release>()
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            if (e.optBoolean("archived") || e.optString("kind") != "firmware") continue
            val devices = e.optJSONArray("devices") ?: continue
            if ((0 until devices.length()).none { devices.optString(it) == "smk37" }) continue
            fun packages(key: String): Pair<String, Map<String, Package>>? {
                val r = e.optJSONObject(key) ?: return null
                val assets = r.optJSONArray("assets") ?: return null
                val out = linkedMapOf<String, Package>()
                for (j in 0 until assets.length()) asset(assets.getJSONObject(j))?.let { out.putIfAbsent(it.model, it) }
                return r.optString("version") to out
            }
            val repo = e.optString("repo").takeIf { it.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) }
            val source = repo?.let { "https://github.com/$it" } ?: e.optString("homepage").takeIf { it.startsWith("https://") }
            fun release(version: String, pkgs: Map<String, Package>, pre: Boolean) = Release(
                "mutant:" + e.optString("id"), e.optString("name"), version.removePrefix("v"),
                e.optString("author").takeIf { it.isNotBlank() }, null, source,
                e.optString("description").replace(Regex("\\s+"), " ").trim().take(600), pkgs, "mutant.cloud", pre,
            )
            val stable = packages("release")
            val pre = packages("prerelease")
            if (stable != null && stable.second.isNotEmpty()) releases += release(stable.first, stable.second, false)
            // A prerelease only for the models the release has no package for.
            val missing = pre?.second?.filterKeys { stable?.second?.containsKey(it) != true }.orEmpty()
            if (pre != null && missing.isNotEmpty()) releases += release(pre.first, missing, true)
        }
        return releases
    }

    /**
     * Both lists, each package once (by SHA-256): mutant.cloud's first (some of its entries list the same file),
     * then genkigenki's packages that are not on it. A release left without packages is dropped.
     */
    fun merge(mutant: List<Release>, genkigenki: List<Release>): List<Release> {
        val seen = mutableSetOf<String>()
        val out = (mutant + genkigenki).mapNotNull { r ->
            r.packages.filterValues { seen.add(it.sha256) }.takeIf { it.isNotEmpty() }?.let { r.copy(packages = it) }
        }
        return out.sortedWith(compareBy({ it.name.lowercase() }, { it.prerelease }))
    }

    /** A downloaded package, checked: its size and hash as listed, its product the listed one, an SMK-37 board's. */
    fun verify(pkg: Package, bytes: ByteArray): FirmwarePackage {
        require(pkg.size <= 0 || bytes.size == pkg.size) { "${pkg.fileName}: size differs from the list" }
        require(FirmwarePackage.sha256(bytes) == pkg.sha256) { "${pkg.fileName}: SHA-256 differs from the list" }
        val parsed = FirmwarePackage.inspectSmk37(bytes)
        require(parsed.identity.toString() == pkg.product) { "${pkg.fileName}: names ${parsed.identity}, listed as ${pkg.product}" }
        Board.requireMatch(Board.SMK37, Board.ofFirmware(parsed.identity))
        return parsed
    }

    /**
     * A list or a package: https only, from [allowedHost], bounded. Redirects are followed by hand (at most five),
     * each to an allowed host: GitHub's release downloads redirect to its asset storage.
     */
    fun fetch(address: String, limit: Int = LIST_LIMIT): ByteArray {
        var u = URL(address)
        repeat(6) {
            require(u.protocol == "https" && allowedHost(u.host)) { "Not an SMK-37 list or package site: $u" }
            val c = u.openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8000
                c.readTimeout = 16000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", "jukebox-fm1/${BuildConfig.VERSION_NAME}")
                when (val code = c.responseCode) {
                    200 -> return c.inputStream.bounded(limit)
                    301, 302, 303, 307, 308 -> u = URL(u, requireNotNull(c.getHeaderField("Location")) { "Redirect without a target" })
                    else -> error("HTTP $code for $u")
                }
            } finally {
                c.disconnect()
            }
        }
        error("Too many redirects for $address")
    }
}
