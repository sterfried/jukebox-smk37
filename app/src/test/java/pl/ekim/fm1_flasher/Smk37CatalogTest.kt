package pl.ekim.fm1_flasher

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The SMK-37 firmware list. JUKEBOX_SMK37_CATALOG: a saved copy of genkigenki's page; JUKEBOX_SMK37_ELITE: the
 * Elite packages it lists, downloaded. Without them only the parser's own checks run, on a page made here.
 */
@RunWith(RobolectricTestRunner::class)
class Smk37CatalogTest {
    private fun env(name: String): File {
        val d = System.getenv(name)
        assumeTrue("$name not set", d != null)
        return File(d!!).also { assumeTrue("$d missing", it.exists()) }
    }

    private fun page() = env("JUKEBOX_SMK37_CATALOG").readText()

    private val sha = "a".repeat(64)

    private fun made(entries: String, cards: String = "") = """
        <html><body>$cards<script>
        const FW = [$entries];
        </script></body></html>
    """.trimIndent()

    @Test
    fun theParserKeepsOnlyWellFormedSmk37PackagesFromTheSite() {
        val page = made("""
            {"id":"good","name":"Good — SMK-37 build","version":"1.0","v":{
              "elite":{"product":"SMK-37 Elite_901","pkg":"firmware/good-elite.fwsc","sha256":"$sha","size":10},
              "pro":{"product":"SMK-37 Elite_901","pkg":"firmware/wrong-model.fwsc","sha256":"$sha","size":10},
              "mke":{"product":"MKE-P37_901","pkg":"https://example.com/elsewhere.fwsc","sha256":"$sha","size":10}}},
            {"id":"badsha","name":"Bad","version":"1","v":{"elite":{"product":"SMK-37 Elite_1","pkg":"firmware/b.fwsc","sha256":"xyz","size":1}}},
            {"id":"fm1-only","name":"FM-1 thing","version":"2","v":{"fm1":{"product":"FM-1_900","pkg":"firmware/f.fwsc","sha256":"$sha","size":1}}}
        """, """<article class="card fw" data-fw="good"><h3><a href="https://github.com/a/good">Good</a></h3>
            <div class="from">based on Good 2 by Alice · site<br>SMK-37 port: <a href="https://github.com/bob/good">bob/good</a></div>
            <p>Plays &amp; sings.</p></article>""")
        val list = Smk37Catalog.parse(page)
        assertEquals(listOf("good"), list.map { it.id })
        val good = list.single()
        assertEquals("Good", good.name)
        assertEquals(listOf("SMK-37 Elite"), good.packages.keys.toList()) // wrong model and other host dropped
        assertEquals("https://genkigenki.github.io/smk37/firmware/good-elite.fwsc", good.packages.getValue("SMK-37 Elite").url)
        assertEquals("Alice", good.author)
        assertEquals("bob", good.porter)
        assertEquals("https://github.com/bob/good", good.source)
        assertEquals("Plays & sings.", good.about)
        assertEquals("by Alice, SMK-37 port by bob", good.credit)
        assertThrows(IllegalStateException::class.java) { Smk37Catalog.parse("<html>no list</html>") }
    }

    @Test
    fun genkigenkisPageListsItsSmk37FirmwareForEveryModel() {
        val list = Smk37Catalog.parse(page())
        assertEquals(22, list.size)
        assertTrue(list.none { it.id.startsWith("fm1-") })
        for (r in list) {
            assertEquals(r.id, Smk37Catalog.modelKeys.keys, r.packages.keys)
            assertTrue(r.id, r.packages.values.all { it.url.startsWith(Smk37Catalog.SITE) && it.size > 0 })
            assertFalse(r.id, r.author.isNullOrBlank())
        }
        val snoop = list.single { it.id == "snoop37" }
        assertEquals("Snoop37", snoop.name)
        assertEquals("isod89", snoop.author)
        assertEquals("genkigenki", snoop.porter)
        assertEquals("SMK-37 Elite_900", snoop.packages.getValue("SMK-37 Elite").product)
        list.forEach { println("${it.name} ${it.version} — ${it.credit}") }
    }

    @Test
    fun mutantCloudsListMergesWithGenkigenkisWithoutLosingOrDoublingAPackage() {
        val mutantFile = File(env("JUKEBOX_SMK37_CATALOG").parentFile, "mutant-firmware.json")
        assumeTrue(mutantFile.exists())
        val mutant = Smk37Catalog.parseMutant(mutantFile.readText())
        val elite = mutant.filter { "SMK-37 Elite" in it.packages }
        assertTrue("mutant.cloud lists over 100 Elite firmwares", elite.size > 100)
        assertTrue(mutant.all { r -> r.packages.values.all { it.url.startsWith("https://") && Smk37Models.isProduct(it.product) } })
        assertEquals("SMK-37 Elite_4000401", mutant.single { it.id == "mutant:h1-smk37-elite" }.packages.getValue("SMK-37 Elite").product)
        assertEquals("SMK-37 Elite_702", mutant.single { it.id == "mutant:noterush37-sterfried" }.packages.getValue("SMK-37 Elite").product)
        // Prereleases only where the release has no package for that model.
        for (pre in mutant.filter { it.prerelease }) {
            val stable = mutant.singleOrNull { it.id == pre.id && !it.prerelease }
            assertTrue(pre.id, stable == null || pre.packages.keys.none { it in stable.packages })
        }
        val genki = Smk37Catalog.parse(page())
        val merged = Smk37Catalog.merge(mutant, genki)
        val shas = merged.flatMap { r -> r.packages.values.map { it.sha256 } }
        assertEquals("no package twice", shas.size, shas.toSet().size)
        assertTrue("every genkigenki package kept", genki.all { r -> r.packages.values.all { it.sha256 in shas } })
        assertTrue("every mutant.cloud package kept", mutant.all { r -> r.packages.values.all { it.sha256 in shas } })
        val names = merged.flatMap { r -> r.packages.values.map { it.fileName } }
        assertEquals("saved names are unique", names.size, names.toSet().size)
        println("mutant.cloud: ${mutant.size} SMK-37 releases (${elite.size} with Elite packages); merged: ${merged.size}")
    }

    @Test
    fun everyListedElitePackageVerifiesAndATamperedOneDoesNot() {
        val dir = env("JUKEBOX_SMK37_ELITE")
        val list = Smk37Catalog.parse(page())
        for (r in list) {
            val pkg = r.packages.getValue("SMK-37 Elite")
            val bytes = File(dir, pkg.publishedName).readBytes()
            val parsed = Smk37Catalog.verify(pkg, bytes)
            assertEquals(Board.SMK37, Board.ofFirmware(parsed.identity))
            FlashLayout.checkApp(parsed.flashImage, 0x980F)
        }
        val pkg = list.first().packages.getValue("SMK-37 Elite")
        val bytes = File(dir, pkg.publishedName).readBytes()
        val tampered = bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertTrue(assertThrows(IllegalArgumentException::class.java) { Smk37Catalog.verify(pkg, tampered) }
            .message!!.contains("SHA-256 differs"))
        // Listed under another product than the package names: refused even with the right hash.
        val mislabelled = pkg.copy(product = "SMK-37 Pro_999")
        assertTrue(assertThrows(IllegalArgumentException::class.java) { Smk37Catalog.verify(mislabelled, bytes) }
            .message!!.contains("listed as SMK-37 Pro_999"))
    }
}
