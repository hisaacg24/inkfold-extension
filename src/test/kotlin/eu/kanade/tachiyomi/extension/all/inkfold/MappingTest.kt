package eu.kanade.tachiyomi.extension.all.inkfold

import eu.kanade.tachiyomi.source.model.SManga
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class MappingTest {

    private fun loadFixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader(StandardCharsets.UTF_8).readText()

    private fun loadSampleSnapshot(): CatalogSnapshot {
        val seeds = Mapping.json.decodeFromString<List<SeedBookDto>>(loadFixture("library_sample.json"))
            .associateBy { it.id }
        val stream = javaClass.classLoader!!.getResourceAsStream("catalog_sample.json")!!
        return Mapping.parseCatalogStream(stream, seeds)
    }

    @Test
    fun pinnedSourceIdMatchesHttpSourceFormula() {
        val key = "inkfold/all/1"
        val digest = MessageDigest.getInstance("MD5").digest(key.toByteArray(StandardCharsets.UTF_8))
        val computed = (0..7).map { (digest[it].toLong() and 0xffL) shl (8 * (7 - it)) }.reduce(Long::or) and Long.MAX_VALUE
        assertEquals(6240198877786736055L, computed)
        assertEquals(BuildConfig.SOURCE_ID, computed)
    }

    @Test
    fun streamParsesRealCatalogAndMergesSeeds() {
        val snapshot = loadSampleSnapshot()
        assertEquals(31, snapshot.items.size)
        assertEquals(31, snapshot.byId.size)

        // Chainsaw Man (seeded in library_sample.json)
        val csm = snapshot.byId["116778"]
        assertNotNull(csm)
        assertEquals("Chainsaw Man", csm!!.name)
        assertEquals("https://mangakatana.com/imgs/cover/09c/0a/070e9.jpg", csm.coverUrl)
        assertEquals("", csm.provider)
        assertEquals("en", csm.lang)
        assertEquals(SManga.COMPLETED, Mapping.mapStatus(csm.status))
        assertTrue(snapshot.genresFor(csm).contains("Action"))

        // Naruto Cyrillic alias
        val naruto = snapshot.byId["11"]
        assertNotNull(naruto)
        assertTrue(naruto!!.searchKey.contains("наруто"))

        // MangaDex provider ("D") relative cover resolves against mnim.app
        val mdItem = snapshot.items.first { it.provider == "D" }
        assertTrue(mdItem.coverUrl.startsWith("https://mnim.app/manga/covers/"))
        assertEquals("MangaDex", mdItem.providerDisplayName())

        // MangaBat provider ("K") covers resolve cleanly whether relative or absolute https://
        val kbItems = snapshot.items.filter { it.provider == "K" }
        assertTrue(kbItems.isNotEmpty())
        assertTrue(kbItems.all { it.coverUrl.startsWith("https://") })
    }

    @Test
    fun queryFiltersSortsAndPaginates() {
        val snapshot = loadSampleSnapshot()

        // Search by Japanese alternate title
        val (jpMatch, jpMore) = Mapping.queryCatalog(snapshot, SearchParams(query = "ベルセルク"), page = 1)
        assertEquals(1, jpMatch.size)
        assertEquals("Berserk", jpMatch.first().name)
        assertFalse(jpMore)

        // Search by exact ID
        val (idMatch, _) = Mapping.queryCatalog(snapshot, SearchParams(query = "id:13"), page = 1)
        assertEquals(1, idMatch.size)
        assertEquals("One Piece", idMatch.first().name)

        // Filter by provider + language
        val (esMd, _) = Mapping.queryCatalog(snapshot, SearchParams(provider = "D", language = "es-la"), page = 1)
        assertTrue(esMd.isNotEmpty())
        assertTrue(esMd.all { it.provider == "D" && it.lang == "es-la" })

        // Filter by multi-genre AND
        val (multiGenre, _) = Mapping.queryCatalog(
            snapshot,
            SearchParams(genres = setOf("Action", "Adventure")),
            page = 1,
        )
        assertTrue(multiGenre.isNotEmpty())
        assertTrue(multiGenre.all {
            val g = snapshot.genresFor(it)
            "Action" in g && "Adventure" in g
        })

        // Sort A-Z and pagination
        val (p1, hasNext1) = Mapping.queryCatalog(snapshot, SearchParams(sort = SortMode.TITLE_AZ), page = 1, pageSize = 5)
        val (p2, _) = Mapping.queryCatalog(snapshot, SearchParams(sort = SortMode.TITLE_AZ), page = 2, pageSize = 5)
        assertEquals(5, p1.size)
        assertTrue(hasNext1)
        assertTrue(p1.last().name.compareTo(p2.first().name, ignoreCase = true) <= 0)
    }

    @Test
    fun chaptersAreReversedAndSupportPrimaryMirrorAndBothModes() {
        val dto = BookDetailsDto(
            primary = BookSourceDto(
                nums = listOf("1", "2", "2.5", "3"),
                labels = mapOf("2.5" to "Ch. 2.5 - Omake"),
            ),
            mirror = BookSourceDto(
                nums = listOf("1", "2"),
            ),
        )

        val primary = Mapping.parseChapters("116778", dto, provider = "", lang = "en", mode = ChapterSourceMode.PRIMARY_B)
        assertEquals(4, primary.size)
        assertEquals("Ch. 3", primary[0].name)
        assertEquals(3f, primary[0].chapterNumber)
        assertEquals("Ch. 2.5 - Omake", primary[1].name)
        assertEquals(2.5f, primary[1].chapterNumber)
        assertEquals("MangaKatana", primary[0].scanlator)

        val ref = Mapping.parseChapterRef(primary[1].url)
        assertEquals("116778", ref.bookId)
        assertEquals("B", ref.sourceKey)
        assertEquals("2.5", ref.chapterNum)

        val mirror = Mapping.parseChapters("116778", dto, provider = "", lang = "en", mode = ChapterSourceMode.MIRROR_A)
        assertEquals(2, mirror.size)
        assertEquals("MangaPill", mirror[0].scanlator)
        assertEquals("A", Mapping.parseChapterRef(mirror[0].url).sourceKey)

        val both = Mapping.parseChapters("116778", dto, provider = "D", lang = "ja", mode = ChapterSourceMode.BOTH)
        assertEquals(6, both.size)
        assertEquals("MangaDex · JA", both[0].scanlator)
        assertEquals("MangaPill · JA", both[4].scanlator)
    }

    @Test
    fun parsesBothArrayAndObjectPagesPayloads() {
        // MangaKatana array payload
        val arrayPayload = """["https://cdn.example/1.jpg","/manga/img/2.jpg"]"""
        val parsedArray = Mapping.parsePagesPayload(arrayPayload)
        assertEquals(
            listOf("https://cdn.example/1.jpg", "https://mnim.app/manga/img/2.jpg"),
            parsedArray.urls,
        )
        assertTrue(parsedArray.fallbacks.isEmpty())

        // MangaDex object payload with fallback URLs
        val objPayload = """{
            "urls": ["https://uploads.mangadex.org/data/a/1.png", "https://uploads.mangadex.org/data/a/2.png"],
            "fallback": ["https://uploads.mangadex.org/data-saver/a/1.jpg", "https://uploads.mangadex.org/data-saver/a/2.jpg"],
            "link": "https://mangadex.org/chapter/123",
            "by": "ScanGroup"
        }"""
        val parsedObj = Mapping.parsePagesPayload(objPayload)
        assertEquals(2, parsedObj.urls.size)
        assertEquals(
            "https://uploads.mangadex.org/data-saver/a/1.jpg",
            parsedObj.fallbacks["https://uploads.mangadex.org/data/a/1.png"],
        )
    }

    @Test
    fun extractsImagesFromExternalMangaPillAndMangaBatHtml() {
        val mangapillHtml = """
            <html><body>
              <chapter-page><picture><img class="js-page" data-src="https://cdn.readdetectiveconan.com/p1.jpeg" /></picture></chapter-page>
              <chapter-page><picture><img class="js-page" src="https://cdn.readdetectiveconan.com/p2.jpeg" /></picture></chapter-page>
            </body></html>
        """.trimIndent()
        val mpImages = Mapping.extractExternalReaderImages(mangapillHtml, "https://mangapill.com/chapters/1-1/test")
        assertEquals(
            listOf("https://cdn.readdetectiveconan.com/p1.jpeg", "https://cdn.readdetectiveconan.com/p2.jpeg"),
            mpImages,
        )

        val mangabatHtml = """
            <html><body>
              <div class="container-chapter-reader">
                <img src="https://img.2xstorage.com/ch1/01.webp" />
                <img data-src="https://img.2xstorage.com/ch1/02.webp" />
              </div>
            </body></html>
        """.trimIndent()
        val mbImages = Mapping.extractExternalReaderImages(mangabatHtml, "https://www.mangabats.com/manga/test/chapter-1")
        assertEquals(
            listOf("https://img.2xstorage.com/ch1/01.webp", "https://img.2xstorage.com/ch1/02.webp"),
            mbImages,
        )
    }

    @Test
    fun parsesPassFlowPayloadsAndBuildsPostBody() {
        // Responses captured from Inkfold's /manga/pass/{post,visit,return} endpoints
        val posted = Mapping.json.decodeFromString<PassStateDto>(
            """{"step":2,"expires":1798408928,"key":"d03d8222-84dc-45b7-95e2-177d38f938b2","visited":false}""",
        )
        assertEquals(2, posted.step)
        assertEquals("d03d8222-84dc-45b7-95e2-177d38f938b2", posted.key)
        assertFalse(posted.visited)

        val visited = Mapping.json.decodeFromString<PassStateDto>(
            """{"step":2,"expires":1798408928,"key":"d03d8222-84dc-45b7-95e2-177d38f938b2","visited":true,"attempt":"f70c1991670c684430d75f72","early":false,"fast":0,"waitMs":5000,"fallbackMs":12000}""",
        )
        assertEquals("f70c1991670c684430d75f72", visited.attempt)
        assertEquals(5000L, visited.waitMs)

        val done = Mapping.json.decodeFromString<PassStateDto>(
            """{"step":3,"expires":1798408928,"key":null,"visited":false}""",
        )
        assertEquals(3, done.step)

        assertEquals(
            """{"post":"https://x.com/Mnilax/status/2136880714830246237"}""",
            Mapping.buildPassPostBody("https://x.com/Mnilax/status/2136880714830246237"),
        )
        assertEquals("""{"post":"a\"b"}""", Mapping.buildPassPostBody("a\"b"))
    }

    @Test
    fun describesLockedErrorClearlyAndHandlesExtraCatalogColumns() {
        val msg = Mapping.describeHttpError(403, """{"error":"locked"}""")
        assertTrue(msg.contains("WebView"))
        assertTrue(msg.contains("mnim.app/manga"))

        // Defensive check: parser skips unexpected future extra columns and escaped quotes
        val futureJson = """[["999","Quote \"Test\" \u2605","cover/x.jpg",["Action"],"Manga","Ongoing","10",42,["Alt"],"D","en",{"extra":true},null]]"""
        val snap = Mapping.parseCatalogStream(ByteArrayInputStream(futureJson.toByteArray(StandardCharsets.UTF_8)))
        assertEquals(1, snap.items.size)
        assertEquals("Quote \"Test\" ★", snap.items[0].name)
        assertEquals("en", snap.items[0].lang)
    }
}
