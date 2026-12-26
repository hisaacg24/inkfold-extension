package eu.kanade.tachiyomi.extension.all.inkfold

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.UUID

/**
 * Inkfold (`https://mnim.app/manga`) extension for Tachimanga, Mihon, Suwayomi, and Tachiyomi forks.
 *
 * Implements both the tachiyomix 1.6 suspend API and the legacy request/parse methods so it works
 * across modern and legacy hosts. The catalog (`/manga/catalog` + `/manga/library`) is streamed and
 * cached in memory for 30 minutes to keep heap usage low on iOS (Tachimanga). Chapter and page
 * endpoints require Inkfold's 24-hour pass cookie; when it is missing or expired the
 * [autoUnlockInterceptor] walks Inkfold's own pass flow (`state` -> `post` -> `visit` -> `return`)
 * using the @Mnilax post link configured once in Extension Settings, so the pass renews silently
 * without opening the WebView every day. A manual cookie / WebView unlock still works as fallback.
 */
class Inkfold : HttpSource(), ConfigurableSource {

    override val name = "Inkfold"
    override val lang = "all"
    override val baseUrl = Mapping.BASE_URL
    override val supportsLatest = true
    override val id: Long = BuildConfig.SOURCE_ID

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    private val defaultLanguage: String?
        get() = preferences.getString(PREF_DEFAULT_LANG, "")?.takeIf { it.isNotBlank() }

    private val defaultProvider: String?
        get() = preferences.getString(PREF_DEFAULT_PROVIDER, "all")?.takeUnless { it == "all" }

    private val chapterSourceMode: ChapterSourceMode
        get() = ChapterSourceMode.fromPref(preferences.getString(PREF_CHAPTER_SOURCE, ChapterSourceMode.PRIMARY_B.prefValue))

    private val manualCookie: String
        get() = preferences.getString(PREF_COOKIE, "").orEmpty().trim()

    private val unlockPostLink: String
        get() = preferences.getString(PREF_UNLOCK_POST, DEFAULT_UNLOCK_POST).orEmpty().trim()

    private val noCache = CacheControl.Builder().noCache().noStore().build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /** Serializes pass-flow renewal so concurrent 403s trigger only one `post -> visit -> return` run. */
    private val passLock = Any()

    /** Bounded map from primary MangaDex page URL -> Inkfold fallback image URL. */
    private val imageFallbacks: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 500
        },
    )

    override val client: OkHttpClient = network.client.newBuilder()
        .addInterceptor(::applyManualCookie)
        .addInterceptor(::retryImageFallback)
        .addInterceptor(::autoUnlockInterceptor)
        .build()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/manga")
        .add("Accept", "application/json, text/plain, */*")

    private fun applyManualCookie(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val cookie = manualCookie
        if (cookie.isNotEmpty() && req.url.host.equals("mnim.app", ignoreCase = true) && req.header("Cookie").isNullOrBlank()) {
            return chain.proceed(req.newBuilder().header("Cookie", cookie).build())
        }
        return chain.proceed(req)
    }

    private fun retryImageFallback(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val fallbackUrl = imageFallbacks[req.url.toString()] ?: return chain.proceed(req)
        val response = try {
            chain.proceed(req)
        } catch (e: IOException) {
            return chain.proceed(
                req.newBuilder()
                    .url(fallbackUrl)
                    .header("Referer", Mapping.refererForImageUrl(fallbackUrl))
                    .build(),
            )
        }
        if (response.isSuccessful) return response
        response.close()
        return chain.proceed(
            req.newBuilder()
                .url(fallbackUrl)
                .header("Referer", Mapping.refererForImageUrl(fallbackUrl))
                .build(),
        )
    }

    // ---- Automatic 24-hour pass renewal --------------------------------------------------------------------

    /**
     * When a locked Inkfold endpoint (`/manga/book`, `/manga/pages`, `/manga/link`) returns
     * `403 {"error":"locked"}` because the 24-hour pass cookie is missing or expired, renew the pass
     * through Inkfold's own pass endpoints and replay the request once.
     */
    private fun autoUnlockInterceptor(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val response = chain.proceed(req)
        if (!shouldAutoUnlock(req, response)) return response
        response.close()
        ensurePassSync()
        return chain.proceed(req)
    }

    private fun shouldAutoUnlock(req: Request, response: Response): Boolean {
        if (response.code != 403) return false
        if (!req.url.host.equals("mnim.app", ignoreCase = true)) return false
        val path = req.url.encodedPath
        if (!path.startsWith("/manga/") || path.startsWith("/manga/pass/")) return false
        val body = runCatching { response.peekBody(512).string() }.getOrNull() ?: return false
        val error = runCatching { Mapping.json.decodeFromString<ErrorDto>(body).error }.getOrNull()
        return error.equals("locked", ignoreCase = true)
    }

    private fun ensurePassSync() {
        synchronized(passLock) {
            if (currentPassStep() == 3) return
            val postUrl = unlockPostLink
            if (postUrl.isBlank()) {
                throw Exception(
                    "Inkfold auto-unlock needs a one-time @Mnilax post link. " +
                        "Open Settings → Inkfold → Auto-unlock post link and paste a post URL " +
                        "(https://x.com/Mnilax/status/...), then refresh.",
                )
            }

            val posted = callPass("post", Mapping.buildPassPostBody(postUrl), emptyMap())
            if (posted.step == 3) return
            val key = posted.key?.takeIf { it.isNotBlank() }
                ?: throw Exception(
                    "Inkfold unlock did not return a session key. Paste a fresh @Mnilax post link in Settings → Inkfold.",
                )

            val trip = UUID.randomUUID().toString().replace("-", "").take(24)
            val visited = callPass("visit", "{}", mapOf("X-Visit" to key, "X-Trip" to trip))
            if (visited.step == 3) return
            val attempt = visited.attempt?.takeIf { it.isNotBlank() } ?: trip

            val waitMs = (visited.waitMs ?: DEFAULT_PASS_WAIT_MS).coerceIn(0L, MAX_PASS_WAIT_MS)
            Thread.sleep(waitMs + 400L)

            val done = callPass(
                "return",
                "{}",
                mapOf("X-Visit" to key, "X-Trip" to attempt, "X-Return" to "auto"),
            )
            if (done.step != 3) {
                throw Exception(
                    "Inkfold unlock did not complete (step ${done.step}). Paste a fresh @Mnilax post link in Settings → Inkfold.",
                )
            }
        }
    }

    private fun currentPassStep(): Int {
        val req = passRequestBuilder("/manga/pass/state").get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return 0
                runCatching { Mapping.json.decodeFromString<PassStateDto>(resp.body.string()).step }.getOrDefault(0)
            }
        } catch (e: IOException) {
            0
        }
    }

    private fun callPass(action: String, jsonBody: String, extraHeaders: Map<String, String>): PassStateDto {
        val builder = passRequestBuilder("/manga/pass/$action")
        for ((name, value) in extraHeaders) builder.header(name, value)
        builder.post(jsonBody.toRequestBody(jsonMediaType))
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) {
                val error = runCatching { Mapping.json.decodeFromString<ErrorDto>(text).error }.getOrNull()
                when (error) {
                    "bad", "badId" -> throw Exception(
                        "Inkfold could not verify the unlock post. Paste a recent @Mnilax post link in " +
                            "Settings → Inkfold → Auto-unlock post link.",
                    )
                    "origin", "cookies" -> throw Exception(
                        "Inkfold auto-unlock was rejected ($error). Paste a fresh @Mnilax post link in Settings → Inkfold.",
                    )
                    else -> throw Exception(
                        "Inkfold auto-unlock failed (HTTP ${resp.code}${error?.let { ": $it" } ?: ""}).",
                    )
                }
            }
            return runCatching { Mapping.json.decodeFromString<PassStateDto>(text) }.getOrNull()
                ?: throw Exception("Inkfold auto-unlock returned an unexpected response.")
        }
    }

    private fun passRequestBuilder(path: String): Request.Builder = Request.Builder()
        .url("$baseUrl$path")
        .headers(
            headers.newBuilder()
                .set("Origin", baseUrl)
                .set("X-Doom", "1")
                .set("Accept", "application/json, text/plain, */*")
                .build(),
        )

    // ---- Catalog cache -------------------------------------------------------------------------------------

    @Volatile
    private var cachedCatalog: CatalogSnapshot? = null
    private val catalogLock = Any()

    private fun loadCatalogSync(): CatalogSnapshot {
        val now = System.currentTimeMillis()
        cachedCatalog?.let { existing ->
            if (now - existing.fetchedAtMs < CATALOG_TTL_MS) return existing
        }
        synchronized(catalogLock) {
            cachedCatalog?.let { existing ->
                if (System.currentTimeMillis() - existing.fetchedAtMs < CATALOG_TTL_MS) return existing
            }
            val seeds = fetchSeedsSync()
            val req = GET("$baseUrl/manga/catalog", headers)
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = runCatching { resp.body.string() }.getOrDefault("")
                    throw Exception(Mapping.describeHttpError(resp.code, body))
                }
                val parsed = Mapping.parseCatalogStream(
                    input = resp.body.byteStream(),
                    seeds = seeds,
                    baseUrl = baseUrl,
                )
                cachedCatalog = parsed
                return parsed
            }
        }
    }

    private suspend fun loadCatalogSuspend(): CatalogSnapshot {
        val now = System.currentTimeMillis()
        cachedCatalog?.let { existing ->
            if (now - existing.fetchedAtMs < CATALOG_TTL_MS) return existing
        }
        val seeds = fetchSeedsSuspend()
        val req = GET("$baseUrl/manga/catalog", headers)
        client.newCall(req).await().use { resp ->
            if (!resp.isSuccessful) {
                val body = runCatching { resp.body.string() }.getOrDefault("")
                throw Exception(Mapping.describeHttpError(resp.code, body))
            }
            val parsed = Mapping.parseCatalogStream(
                input = resp.body.byteStream(),
                seeds = seeds,
                baseUrl = baseUrl,
            )
            cachedCatalog = parsed
            return parsed
        }
    }

    private fun fetchSeedsSync(): Map<String, SeedBookDto> = runCatching {
        client.newCall(GET("$baseUrl/manga/library", headers)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            Mapping.json.decodeFromString<List<SeedBookDto>>(resp.body.string()).associateBy { it.id }
        }
    }.getOrDefault(emptyMap())

    private suspend fun fetchSeedsSuspend(): Map<String, SeedBookDto> = runCatching {
        client.newCall(GET("$baseUrl/manga/library", headers)).await().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            Mapping.json.decodeFromString<List<SeedBookDto>>(resp.body.string()).associateBy { it.id }
        }
    }.getOrDefault(emptyMap())

    // ---- Browse, Latest, Search (1.6 suspend API) ----------------------------------------------------------

    override suspend fun getPopularManga(page: Int): MangasPage {
        val snapshot = loadCatalogSuspend()
        val params = SearchParams(
            sort = SortMode.POPULAR,
            language = defaultLanguage,
            provider = defaultProvider,
        )
        return sliceToMangasPage(snapshot, params, page)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val snapshot = loadCatalogSuspend()
        val params = SearchParams(
            sort = SortMode.HIGHEST_CHAPTER,
            language = defaultLanguage,
            provider = defaultProvider,
        )
        return sliceToMangasPage(snapshot, params, page)
    }

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val snapshot = loadCatalogSuspend()
        val params = buildSearchParams(query, filters, snapshot)
        return sliceToMangasPage(snapshot, params, page)
    }

    // ---- Browse, Latest, Search (Legacy HttpSource API) ----------------------------------------------------

    @Deprecated("legacy hosts only")
    override fun popularMangaRequest(page: Int): Request =
        GET("$baseUrl/manga/library?inkfold_mode=popular&page=$page", headers)

    @Deprecated("legacy hosts only")
    override fun popularMangaParse(response: Response): MangasPage {
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        response.close()
        val snapshot = loadCatalogSync()
        val params = SearchParams(
            sort = SortMode.POPULAR,
            language = defaultLanguage,
            provider = defaultProvider,
        )
        return sliceToMangasPage(snapshot, params, page)
    }

    @Deprecated("legacy hosts only")
    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/manga/library?inkfold_mode=latest&page=$page", headers)

    @Deprecated("legacy hosts only")
    override fun latestUpdatesParse(response: Response): MangasPage {
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        response.close()
        val snapshot = loadCatalogSync()
        val params = SearchParams(
            sort = SortMode.HIGHEST_CHAPTER,
            language = defaultLanguage,
            provider = defaultProvider,
        )
        return sliceToMangasPage(snapshot, params, page)
    }

    @Volatile
    private var lastLegacySearchParams: SearchParams = SearchParams()

    @Deprecated("legacy hosts only")
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        lastLegacySearchParams = buildSearchParams(query, filters, cachedCatalog)
        return GET("$baseUrl/manga/library?inkfold_mode=search&page=$page", headers)
    }

    @Deprecated("legacy hosts only")
    override fun searchMangaParse(response: Response): MangasPage {
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        response.close()
        val snapshot = loadCatalogSync()
        return sliceToMangasPage(snapshot, lastLegacySearchParams, page)
    }

    private fun sliceToMangasPage(snapshot: CatalogSnapshot, params: SearchParams, page: Int): MangasPage {
        val (items, hasNext) = Mapping.queryCatalog(snapshot, params, page, Mapping.PAGE_SIZE)
        return MangasPage(items.map { toSManga(it, snapshot) }, hasNext)
    }

    private fun buildSearchParams(query: String, filters: FilterList, snapshot: CatalogSnapshot?): SearchParams {
        var kind: String? = null
        var sort = SortMode.POPULAR
        var status: String? = null
        var provider: String? = defaultProvider
        var language: String? = defaultLanguage
        val selectedGenres = LinkedHashSet<String>()
        val langs = availableLanguages(snapshot)

        filters.forEach { f ->
            when (f) {
                is TypeFilter -> kind = TYPE_KEYS.getOrNull(f.state)
                is SortFilter -> sort = SORT_KEYS.getOrNull(f.state) ?: SortMode.POPULAR
                is StatusFilter -> status = STATUS_KEYS.getOrNull(f.state)
                is ProviderFilter -> {
                    if (f.state > 0) provider = PROVIDER_KEYS.getOrNull(f.state)
                }
                is LanguageFilter -> {
                    if (f.state > 0) language = langs.getOrNull(f.state - 1)
                }
                is GenreGroup -> {
                    f.state.filter { it.state }.forEach { selectedGenres.add(it.name) }
                }
                else -> Unit
            }
        }

        return SearchParams(
            query = query,
            kind = kind,
            sort = sort,
            status = status,
            provider = provider,
            language = language,
            genres = selectedGenres,
        )
    }

    // ---- Manga Details & Chapter List ----------------------------------------------------------------------

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val bookId = Mapping.bookIdFromMangaUrl(manga.url)
        val snapshot = loadCatalogSuspend()
        val catalogItem = snapshot.byId[bookId]

        val updatedDetails = if (fetchDetails && catalogItem != null) {
            toSManga(catalogItem, snapshot)
        } else {
            manga
        }

        val updatedChapters = if (fetchChapters) {
            val req = bookRequest(bookId)
            val detailsDto = decodeJson<BookDetailsDto>(client.newCall(req).await())
            toChapters(bookId, detailsDto, catalogItem)
        } else {
            chapters
        }

        return SMangaUpdate(updatedDetails, updatedChapters)
    }

    private fun bookRequest(bookId: String): Request =
        GET("$baseUrl/manga/book/$bookId", headers, noCache)

    private fun toChapters(bookId: String, dto: BookDetailsDto, item: CatalogItem?): List<SChapter> {
        val provider = item?.provider.orEmpty()
        val language = item?.lang ?: "en"
        return Mapping.parseChapters(bookId, dto, provider, language, chapterSourceMode).map { row ->
            SChapter.create().apply {
                url = row.url
                name = row.name
                chapter_number = row.chapterNumber
                scanlator = row.scanlator
            }
        }
    }

    override fun getMangaUrl(manga: SManga): String {
        val id = Mapping.bookIdFromMangaUrl(manga.url)
        return "$baseUrl/manga#$id/B/1"
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val ref = runCatching { Mapping.parseChapterRef(chapter.url) }.getOrNull()
        return if (ref != null) {
            "$baseUrl/manga#${ref.bookId}/${ref.sourceKey}/${ref.chapterNum}"
        } else {
            "$baseUrl/manga"
        }
    }

    @Deprecated("legacy hosts only")
    override fun mangaDetailsRequest(manga: SManga): Request =
        GET("$baseUrl/manga/library?inkfold_book=${Mapping.bookIdFromMangaUrl(manga.url)}", headers)

    @Deprecated("legacy hosts only")
    override fun mangaDetailsParse(response: Response): SManga {
        val bookId = response.request.url.queryParameter("inkfold_book").orEmpty()
        response.close()
        val snapshot = loadCatalogSync()
        val item = snapshot.byId[bookId]
            ?: throw Exception("Title $bookId not found in Inkfold catalog")
        return toSManga(item, snapshot)
    }

    @Deprecated("legacy hosts only")
    override fun chapterListRequest(manga: SManga): Request =
        bookRequest(Mapping.bookIdFromMangaUrl(manga.url))

    @Deprecated("legacy hosts only")
    override fun chapterListParse(response: Response): List<SChapter> {
        val bookId = response.request.url.pathSegments.lastOrNull().orEmpty()
        val dto = decodeJson<BookDetailsDto>(response)
        val item = cachedCatalog?.byId?.get(bookId)
        return toChapters(bookId, dto, item)
    }

    // ---- Chapter Pages -------------------------------------------------------------------------------------

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val ref = Mapping.parseChapterRef(chapter.url)
        val encodedNum = encodePathSegment(ref.chapterNum)

        // Inkfold uses `/manga/link/{id}{s}/{n}` for MangaPill (A) and MangaBat (K) chapters.
        if (ref.sourceKey == "A" || ref.provider == "K") {
            val linkReq = GET("$baseUrl/manga/link/${ref.bookId}${ref.sourceKey}/$encodedNum", headers, noCache)
            val linkResp = client.newCall(linkReq).await()
            val linkBody = linkResp.use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful) throw Exception(Mapping.describeHttpError(resp.code, text))
                text
            }
            val externalUrl = runCatching { Mapping.json.decodeFromString<String>(linkBody) }.getOrDefault("")
            if (externalUrl.startsWith("https://mangapill.com/chapters/") ||
                externalUrl.startsWith("https://www.mangabats.com/manga/")
            ) {
                val extHeaders = Headers.Builder()
                    .add("Referer", Mapping.refererForImageUrl(externalUrl))
                    .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .build()
                val html = client.newCall(GET(externalUrl, extHeaders)).await().use { extResp ->
                    if (!extResp.isSuccessful) throw Exception("External reader returned HTTP ${extResp.code}")
                    extResp.body.string()
                }
                val images = Mapping.extractExternalReaderImages(html, externalUrl)
                if (images.isNotEmpty()) {
                    return images.mapIndexed { idx, imgUrl -> Page(idx, imageUrl = imgUrl) }
                }
            }
        }

        val pagesReq = GET("$baseUrl/manga/pages/${ref.bookId}${ref.sourceKey}/$encodedNum", headers, noCache)
        val rawBody = client.newCall(pagesReq).await().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw Exception(Mapping.describeHttpError(resp.code, text))
            text
        }
        return pagesFromPayload(rawBody)
    }

    @Deprecated("legacy hosts only")
    override fun pageListRequest(chapter: SChapter): Request {
        val ref = Mapping.parseChapterRef(chapter.url)
        val encodedNum = encodePathSegment(ref.chapterNum)
        val endpoint = if (ref.sourceKey == "A" || ref.provider == "K") "link" else "pages"
        return GET("$baseUrl/manga/$endpoint/${ref.bookId}${ref.sourceKey}/$encodedNum", headers, noCache)
    }

    @Deprecated("legacy hosts only")
    override fun pageListParse(response: Response): List<Page> {
        val rawBody = response.use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw Exception(Mapping.describeHttpError(resp.code, text))
            text
        }
        val path = response.request.url.encodedPath
        if (path.startsWith("/manga/link/")) {
            val externalUrl = runCatching { Mapping.json.decodeFromString<String>(rawBody) }.getOrDefault("")
            if (externalUrl.startsWith("https://mangapill.com/chapters/") ||
                externalUrl.startsWith("https://www.mangabats.com/manga/")
            ) {
                val extHeaders = Headers.Builder()
                    .add("Referer", Mapping.refererForImageUrl(externalUrl))
                    .build()
                val html = client.newCall(GET(externalUrl, extHeaders)).execute().use { extResp ->
                    if (!extResp.isSuccessful) throw Exception("External reader returned HTTP ${extResp.code}")
                    extResp.body.string()
                }
                val images = Mapping.extractExternalReaderImages(html, externalUrl)
                if (images.isNotEmpty()) {
                    return images.mapIndexed { idx, imgUrl -> Page(idx, imageUrl = imgUrl) }
                }
            }
            // Fallback to /manga/pages/ if link was not an external reader URL
            val fallbackPath = path.replaceFirst("/manga/link/", "/manga/pages/")
            val pagesBody = client.newCall(GET("$baseUrl$fallbackPath", headers, noCache)).execute().use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful) throw Exception(Mapping.describeHttpError(resp.code, text))
                text
            }
            return pagesFromPayload(pagesBody)
        }
        return pagesFromPayload(rawBody)
    }

    private fun pagesFromPayload(rawBody: String): List<Page> {
        val parsed = Mapping.parsePagesPayload(rawBody, baseUrl)
        if (parsed.fallbacks.isNotEmpty()) {
            imageFallbacks.putAll(parsed.fallbacks)
        }
        if (parsed.urls.isEmpty()) {
            throw Exception("No pages returned for this chapter")
        }
        return parsed.urls.mapIndexed { idx, imgUrl -> Page(idx, imageUrl = imgUrl) }
    }

    @Deprecated("legacy hosts only")
    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException("Image URLs are resolved in pageListParse")

    override fun imageRequest(page: Page): Request {
        val url = page.imageUrl!!
        val imgHeaders = headersBuilder()
            .set("Referer", Mapping.refererForImageUrl(url))
            .set("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .build()
        return GET(url, imgHeaders)
    }

    // ---- Filters -------------------------------------------------------------------------------------------

    private fun availableLanguages(snapshot: CatalogSnapshot?): List<String> {
        val dynamic = snapshot?.languages
        return if (!dynamic.isNullOrEmpty()) dynamic else DEFAULT_LANGUAGES
    }

    private fun availableGenres(snapshot: CatalogSnapshot?): List<String> {
        val merged = LinkedHashSet<String>(DEFAULT_GENRES)
        snapshot?.genres?.forEach { merged.add(it) }
        return merged.sorted()
    }

    override fun getFilterList(): FilterList {
        val snapshot = cachedCatalog
        val langCodes = availableLanguages(snapshot)
        val langLabels = (listOf("All languages") + langCodes.map { it.uppercase(Locale.ROOT) }).toTypedArray()
        val genreChecks = availableGenres(snapshot).map(::GenreCheck)
        return FilterList(
            TypeFilter(),
            SortFilter(),
            StatusFilter(),
            ProviderFilter(),
            LanguageFilter(langLabels),
            GenreGroup(genreChecks),
        )
    }

    // ---- Model conversion & helpers ------------------------------------------------------------------------

    private fun toSManga(item: CatalogItem, snapshot: CatalogSnapshot): SManga = SManga.create().apply {
        url = "/manga/book/${item.id}"
        title = item.name
        thumbnail_url = item.coverUrl
        status = Mapping.mapStatus(item.status)
        genre = (listOf(item.kind) + snapshot.genresFor(item)).distinct().joinToString(", ")
        description = Mapping.buildDescription(item)
        initialized = true
    }

    private inline fun <reified T> decodeJson(response: Response): T {
        val body = response.use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw Exception(Mapping.describeHttpError(resp.code, text))
            text
        }
        return Mapping.json.decodeFromString(body)
    }

    private fun encodePathSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    // ---- Extension Settings --------------------------------------------------------------------------------

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val ctx = screen.context

        ListPreference(ctx).apply {
            key = PREF_DEFAULT_LANG
            title = "Default language"
            entries = (listOf("All languages") + DEFAULT_LANGUAGES.map { it.uppercase(Locale.ROOT) }).toTypedArray()
            entryValues = (listOf("") + DEFAULT_LANGUAGES).toTypedArray()
            setDefaultValue("")
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(ctx).apply {
            key = PREF_DEFAULT_PROVIDER
            title = "Default provider"
            entries = arrayOf("All providers", "MangaKatana", "MangaDex", "MangaBat")
            entryValues = arrayOf("all", "", "D", "K")
            setDefaultValue("all")
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(ctx).apply {
            key = PREF_CHAPTER_SOURCE
            title = "Chapter source"
            entries = arrayOf(
                "Primary (B — MangaKatana / MangaDex / MangaBat)",
                "Mirror (A — MangaPill when available)",
                "Both (Primary + MangaPill mirror)",
            )
            entryValues = arrayOf(
                ChapterSourceMode.PRIMARY_B.prefValue,
                ChapterSourceMode.MIRROR_A.prefValue,
                ChapterSourceMode.BOTH.prefValue,
            )
            setDefaultValue(ChapterSourceMode.PRIMARY_B.prefValue)
            summary = "%s"
        }.also(screen::addPreference)

        EditTextPreference(ctx).apply {
            key = PREF_UNLOCK_POST
            title = "Auto-unlock @Mnilax post link"
            summary = "Paste any @Mnilax post link once (https://x.com/Mnilax/status/...). Inkfold renews the 24-hour reader pass automatically, with no WebView unlock needed. Clear this field to disable auto-unlock."
            dialogTitle = "@Mnilax post link"
            setDefaultValue(DEFAULT_UNLOCK_POST)
        }.also(screen::addPreference)

        EditTextPreference(ctx).apply {
            key = PREF_COOKIE
            title = "Session Cookie (optional)"
            summary = "Leave blank for automatic pass renewal (and WebView cookies). If auto-unlock is disabled, unlock mnim.app/manga in WebView or paste your Cookie header here."
            dialogTitle = "Session Cookie for mnim.app"
            setDefaultValue("")
        }.also(screen::addPreference)
    }

    companion object {
        const val PREF_DEFAULT_LANG = "default_lang"
        const val PREF_DEFAULT_PROVIDER = "default_provider"
        const val PREF_CHAPTER_SOURCE = "chapter_source"
        const val PREF_UNLOCK_POST = "unlock_post"
        const val PREF_COOKIE = "session_cookie"

        /** Default @Mnilax post link used once to bootstrap silent 24-hour pass renewal. */
        const val DEFAULT_UNLOCK_POST = "https://x.com/Mnilax/status/2136880714830246237"

        private const val CATALOG_TTL_MS = 30L * 60L * 1000L
        private const val DEFAULT_PASS_WAIT_MS = 5_000L
        private const val MAX_PASS_WAIT_MS = 20_000L
    }
}
