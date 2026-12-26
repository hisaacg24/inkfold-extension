package eu.kanade.tachiyomi.extension.all.inkfold

import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

enum class ChapterSourceMode(val prefValue: String) {
    PRIMARY_B("primary"),
    MIRROR_A("mirror"),
    BOTH("both"),
    ;

    companion object {
        fun fromPref(value: String?): ChapterSourceMode =
            entries.firstOrNull { it.prefValue == value } ?: PRIMARY_B
    }
}

data class CatalogItem(
    val id: String,
    val name: String,
    val coverUrl: String,
    val tagIds: ShortArray,
    val kind: String,
    val status: String,
    val latestChapter: String,
    val latestChapterNum: Float,
    val popularity: Int,
    val altTitles: String?,
    val searchKey: String,
    val provider: String, // "", "D", or "K"
    val lang: String,
) {
    fun providerDisplayName(): String = when (provider) {
        "D" -> "MangaDex"
        "K" -> "MangaBat"
        else -> "MangaKatana"
    }
}

data class CatalogSnapshot(
    val items: List<CatalogItem>,
    val byId: Map<String, CatalogItem>,
    val genres: List<String>,
    val genreIndex: Map<String, Short>,
    val languages: List<String>,
    val fetchedAtMs: Long,
) {
    fun genresFor(item: CatalogItem): List<String> = buildList(item.tagIds.size) {
        for (idx in item.tagIds) {
            genres.getOrNull(idx.toInt())?.let(::add)
        }
    }
}

data class ChapterRow(
    val url: String,
    val name: String,
    val chapterNumber: Float,
    val scanlator: String,
)

data class ChapterRef(
    val bookId: String,
    val sourceKey: String,
    val chapterNum: String,
    val provider: String,
)

data class ParsedPages(
    val urls: List<String>,
    val fallbacks: Map<String, String>,
)

object Mapping {
    const val BASE_URL = "https://mnim.app"
    const val MANGAKATANA_IMGS = "https://mangakatana.com/imgs/"
    const val PAGE_SIZE = 36

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /**
     * Normalizes text identically to Inkfold's frontend `clean()`:
     * NFKD decomposition, lowercased, removing all Unicode marks, punctuation, and whitespace.
     */
    fun cleanKey(text: String): String {
        if (text.isEmpty()) return ""
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        val out = StringBuilder(normalized.length)
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            val type = Character.getType(cp)
            val skip = Character.isWhitespace(cp) ||
                type == Character.SPACE_SEPARATOR.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt()
            if (!skip) {
                out.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    fun resolveCoverUrl(
        path: String,
        provider: String,
        seedCover: String? = null,
        baseUrl: String = BASE_URL,
    ): String {
        val cleanBase = baseUrl.trimEnd('/')
        if (provider.isEmpty()) {
            if (!seedCover.isNullOrBlank()) return seedCover
            if (path.startsWith("http://") || path.startsWith("https://")) return path
            if (path.startsWith("/")) return "$cleanBase$path"
            return "$MANGAKATANA_IMGS$path"
        }
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        if (path.startsWith("/")) return "$cleanBase$path"
        return "$cleanBase/$path"
    }

    fun mapStatus(status: String): Int = when {
        status.equals("Ongoing", ignoreCase = true) ||
            status.startsWith("Ongoing", ignoreCase = true) -> SManga.ONGOING
        status.equals("Completed", ignoreCase = true) -> SManga.COMPLETED
        status.equals("Hiatus", ignoreCase = true) -> SManga.ON_HIATUS
        status.equals("Cancelled", ignoreCase = true) -> SManga.CANCELLED
        else -> SManga.UNKNOWN
    }

    fun statusMatchesFilter(itemStatus: String, filterStatus: String): Boolean {
        if (filterStatus.equals("Ongoing", ignoreCase = true)) {
            return itemStatus.startsWith("Ongoing", ignoreCase = true)
        }
        return itemStatus.equals(filterStatus, ignoreCase = true)
    }

    fun parseChapterFloat(raw: String): Float {
        raw.trim().toFloatOrNull()?.let { return it }
        val match = NUMBER_REGEX.find(raw)
        return match?.value?.toFloatOrNull() ?: -1f
    }

    fun buildDescription(item: CatalogItem): String = buildString {
        append(item.kind)
        append(" · ")
        append(item.providerDisplayName())
        append(" · ")
        append(item.lang.uppercase(Locale.ROOT))
        if (item.popularity > 0) {
            append("\nPopularity: %,d MAL lists".format(Locale.US, item.popularity))
        }
        if (item.latestChapter.isNotBlank()) {
            append("\nLatest chapter: Ch. ${item.latestChapter}")
        }
        if (!item.altTitles.isNullOrBlank()) {
            append("\n\nAlternative titles:\n")
            append(item.altTitles)
        }
    }

    fun bookIdFromMangaUrl(url: String): String {
        val trimmed = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return trimmed.substringAfterLast('/')
    }

    fun buildChapterUrl(bookId: String, sourceKey: String, chapterNum: String, provider: String): String {
        val encodedNum = URLEncoder.encode(chapterNum, "UTF-8").replace("+", "%20")
        val suffix = if (provider.isNotEmpty()) "?p=$provider" else ""
        return "/manga/chapter/$bookId/$sourceKey/$encodedNum$suffix"
    }

    fun parseChapterRef(url: String): ChapterRef {
        val queryPart = url.substringAfter('?', "")
        val provider = queryPart.split('&')
            .firstOrNull { it.startsWith("p=") }
            ?.substringAfter("p=")
            .orEmpty()
        val path = url.substringBefore('?').substringBefore('#')
        val segments = path.trim('/').split('/')
        // Expected: manga/chapter/{id}/{source}/{chapterNum}
        if (segments.size >= 5 && segments[0] == "manga" && segments[1] == "chapter") {
            val id = segments[2]
            val sourceKey = segments[3]
            val num = URLDecoder.decode(segments.drop(4).joinToString("/"), "UTF-8")
            return ChapterRef(id, sourceKey, num, provider)
        }
        throw IllegalArgumentException("Unrecognized Inkfold chapter URL: $url")
    }

    /**
     * Streams `/manga/catalog` directly from an InputStream without creating a multi-megabyte JSON DOM.
     */
    fun parseCatalogStream(
        input: InputStream,
        seeds: Map<String, SeedBookDto> = emptyMap(),
        baseUrl: String = BASE_URL,
        nowMs: Long = System.currentTimeMillis(),
    ): CatalogSnapshot {
        val reader = JsonStreamReader(BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8), 32 * 1024))
        val genres = ArrayList<String>(128)
        val genreToId = HashMap<String, Short>(128)
        val langPool = HashMap<String, String>(64)
        val kindPool = HashMap<String, String>(8)
        val statusPool = HashMap<String, String>(16)

        fun internGenre(tag: String): Short {
            return genreToId.getOrPut(tag) {
                val id = genres.size.toShort()
                genres.add(tag)
                id
            }
        }

        val items = ArrayList<CatalogItem>(80_000)
        val byId = HashMap<String, CatalogItem>(100_000)

        reader.expect('[')
        if (!reader.peek(']')) {
            while (true) {
                reader.expect('[')
                val id = reader.readString()
                reader.expect(',')
                val name = reader.readString()
                reader.expect(',')
                val path = reader.readString()
                reader.expect(',')
                val rawTags = reader.readStringArray()
                reader.expect(',')
                val rawKind = reader.readString()
                val kind = kindPool.getOrPut(rawKind) { rawKind }
                reader.expect(',')
                val rawStatus = reader.readString()
                val status = statusPool.getOrPut(rawStatus) { rawStatus }
                reader.expect(',')
                val rawCh = reader.readString()
                reader.expect(',')
                val pop = reader.readInt()
                reader.expect(',')
                val aka = reader.readStringArray()

                var provider = ""
                var lang = "en"
                if (reader.tryConsume(',')) {
                    provider = reader.readString()
                    if (reader.tryConsume(',')) {
                        val rawLang = reader.readString()
                        lang = if (rawLang.isEmpty()) "en" else langPool.getOrPut(rawLang) { rawLang }
                    }
                    // Gracefully skip any additional future fields in the row array
                    while (reader.tryConsume(',')) {
                        reader.skipValue()
                    }
                }
                reader.expect(']')

                val seed = seeds[id]
                val seedLatest = seed?.primary?.nums?.lastOrNull()
                val latestCh = if (!seedLatest.isNullOrBlank()) seedLatest else rawCh
                val coverUrl = resolveCoverUrl(path, provider, seed?.primary?.cover, baseUrl)

                val tagIdsList = ArrayList<Short>(rawTags.size)
                for (t in rawTags) {
                    if (t != "Manga" && t != "Manhwa" && t != "Manhua") {
                        tagIdsList.add(internGenre(t))
                    }
                }
                val tagIds = ShortArray(tagIdsList.size) { tagIdsList[it] }

                val keyBuilder = StringBuilder(name.length + 32)
                keyBuilder.append(name)
                for (alias in aka) {
                    keyBuilder.append('|').append(alias)
                }
                if (id == "11") keyBuilder.append("|наруто")
                if (id == "13") keyBuilder.append("|ван пис")

                val item = CatalogItem(
                    id = id,
                    name = name,
                    coverUrl = coverUrl,
                    tagIds = tagIds,
                    kind = kind,
                    status = status,
                    latestChapter = latestCh,
                    latestChapterNum = parseChapterFloat(latestCh),
                    popularity = pop,
                    altTitles = if (aka.isEmpty()) null else aka.joinToString(", "),
                    searchKey = cleanKey(keyBuilder.toString()),
                    provider = provider,
                    lang = langPool.getOrPut(lang) { lang },
                )
                items.add(item)
                byId[id] = item

                if (!reader.tryConsume(',')) break
            }
        }
        reader.expect(']')

        val sortedLangs = langPool.keys.sorted()
        return CatalogSnapshot(
            items = items,
            byId = byId,
            genres = genres,
            genreIndex = genreToId,
            languages = sortedLangs,
            fetchedAtMs = nowMs,
        )
    }

    /**
     * Filters, sorts, and slices a catalog page (1-indexed), matching Inkfold's frontend behavior.
     */
    fun queryCatalog(
        snapshot: CatalogSnapshot,
        params: SearchParams,
        page: Int,
        pageSize: Int = PAGE_SIZE,
    ): Pair<List<CatalogItem>, Boolean> {
        val rawQuery = params.query.trim()
        val idSearch = when {
            rawQuery.startsWith("id:", ignoreCase = true) -> rawQuery.substring(3).trim()
            else -> null
        }
        if (idSearch != null) {
            val found = snapshot.byId[idSearch]
            return if (page == 1 && found != null) listOf(found) to false else emptyList<CatalogItem>() to false
        }

        val cleanTerm = cleanKey(rawQuery)
        val requiredTagIds = if (params.genres.isEmpty()) {
            null
        } else {
            val ids = ShortArray(params.genres.size)
            var idx = 0
            for (g in params.genres) {
                val id = snapshot.genreIndex[g] ?: return emptyList<CatalogItem>() to false
                ids[idx++] = id
            }
            ids
        }

        val matched = ArrayList<CatalogItem>()
        for (item in snapshot.items) {
            if (params.language != null && !item.lang.equals(params.language, ignoreCase = true)) continue
            if (params.kind != null && !item.kind.equals(params.kind, ignoreCase = true)) continue
            if (params.status != null && !statusMatchesFilter(item.status, params.status)) continue
            if (params.provider != null && item.provider != params.provider) continue
            if (cleanTerm.isNotEmpty() && !item.searchKey.contains(cleanTerm) && item.id != rawQuery) continue
            if (requiredTagIds != null) {
                var allPresent = true
                for (req in requiredTagIds) {
                    if (!item.tagIds.contains(req)) {
                        allPresent = false
                        break
                    }
                }
                if (!allPresent) continue
            }
            matched.add(item)
        }

        when (params.sort) {
            SortMode.POPULAR -> Unit // Catalog is already ordered by MAL popularity descending, then A–Z
            SortMode.HIGHEST_CHAPTER -> matched.sortWith(
                compareByDescending<CatalogItem> { if (it.latestChapterNum > 0f) it.latestChapterNum else -1f }
                    .thenByDescending { it.popularity },
            )
            SortMode.TITLE_AZ -> matched.sortWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
            SortMode.TITLE_ZA -> matched.sortWith { a, b -> b.name.compareTo(a.name, ignoreCase = true) }
        }

        val start = ((page - 1).coerceAtLeast(0)) * pageSize
        if (start >= matched.size) return emptyList<CatalogItem>() to false
        val end = (start + pageSize).coerceAtMost(matched.size)
        return matched.subList(start, end) to (end < matched.size)
    }

    /**
     * Converts Inkfold's `GET /manga/book/{id}` response into descending SChapter rows.
     */
    fun parseChapters(
        bookId: String,
        details: BookDetailsDto,
        provider: String,
        lang: String,
        mode: ChapterSourceMode,
    ): List<ChapterRow> {
        val primaryName = when (provider) {
            "D" -> "MangaDex"
            "K" -> "MangaBat"
            else -> "MangaKatana"
        }

        fun mapSource(sourceKey: String, src: BookSourceDto, labelPrefix: String): List<ChapterRow> {
            val effectiveLang = src.language?.takeIf { it.isNotBlank() } ?: lang
            val scanlator = if (!effectiveLang.equals("en", ignoreCase = true)) {
                "$labelPrefix · ${effectiveLang.uppercase(Locale.ROOT)}"
            } else {
                labelPrefix
            }
            val effectiveProvider = if (sourceKey == "A") "A" else provider
            // Inkfold stores `nums` ascending (Ch. 1 -> latest); Tachiyomi/Tachimanga expects newest first.
            return src.nums.asReversed().map { num ->
                val title = src.labels?.get(num)?.takeIf { it.isNotBlank() } ?: "Ch. $num"
                ChapterRow(
                    url = buildChapterUrl(bookId, sourceKey, num, effectiveProvider),
                    name = title,
                    chapterNumber = parseChapterFloat(num),
                    scanlator = scanlator,
                )
            }
        }

        val primary = details.primary?.takeIf { it.nums.isNotEmpty() }
        val mirror = details.mirror?.takeIf { it.nums.isNotEmpty() }

        return when (mode) {
            ChapterSourceMode.PRIMARY_B -> when {
                primary != null -> mapSource("B", primary, primaryName)
                mirror != null -> mapSource("A", mirror, "MangaPill")
                else -> emptyList()
            }
            ChapterSourceMode.MIRROR_A -> when {
                mirror != null -> mapSource("A", mirror, "MangaPill")
                primary != null -> mapSource("B", primary, primaryName)
                else -> emptyList()
            }
            ChapterSourceMode.BOTH -> buildList {
                if (primary != null) addAll(mapSource("B", primary, primaryName))
                if (mirror != null) addAll(mapSource("A", mirror, "MangaPill"))
            }
        }
    }

    /**
     * Parses `GET /manga/pages/{id}{source}/{chapter}` which returns either:
     * - a JSON array of image URLs (MangaKatana)
     * - a JSON object `{ urls, fallback, link, by }` (MangaDex)
     */
    fun parsePagesPayload(rawBody: String, baseUrl: String = BASE_URL): ParsedPages {
        val trimmed = rawBody.trim()
        val cleanBase = baseUrl.trimEnd('/')
        fun resolve(u: String): String = when {
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$cleanBase$u"
            else -> u
        }

        if (trimmed.startsWith("[")) {
            val urls = json.decodeFromString<List<String>>(trimmed)
                .filter { it.isNotBlank() }
                .map(::resolve)
            return ParsedPages(urls, emptyMap())
        }

        val obj = json.decodeFromString<PagesObjectDto>(trimmed)
        val urls = obj.urls.map(::resolve)
        val fallbacks = LinkedHashMap<String, String>()
        for (i in urls.indices) {
            val fb = obj.fallback.getOrNull(i)?.takeIf { it.isNotBlank() }?.let(::resolve)
            if (fb != null && fb != urls[i]) {
                fallbacks[urls[i]] = fb
            }
        }
        return ParsedPages(urls.filter { it.isNotBlank() }, fallbacks)
    }

    /**
     * Extracts chapter page image URLs from an external MangaPill or MangaBat chapter HTML page
     * returned by `GET /manga/link/{id}{source}/{chapter}`.
     */
    fun extractExternalReaderImages(html: String, pageUrl: String): List<String> {
        val doc = Jsoup.parse(html, pageUrl)
        val selectors = when {
            pageUrl.contains("mangapill.com", ignoreCase = true) -> listOf(
                "chapter-page img",
                "img.js-page",
                "picture img",
            )
            pageUrl.contains("mangabats.com", ignoreCase = true) -> listOf(
                ".container-chapter-reader img",
                ".reading-content img",
            )
            else -> listOf(
                ".container-chapter-reader img",
                "chapter-page img",
                "img.js-page",
            )
        }

        val seen = LinkedHashSet<String>()
        for (selector in selectors) {
            val elements = doc.select(selector)
            if (elements.isEmpty()) continue
            for (img in elements) {
                val src = img.absUrl("data-src").ifBlank {
                    img.absUrl("data-lazy-src").ifBlank {
                        img.absUrl("src")
                    }
                }.trim()
                if (src.startsWith("http://") || src.startsWith("https://")) {
                    seen.add(src)
                }
            }
            if (seen.isNotEmpty()) break
        }
        return seen.toList()
    }

    fun refererForImageUrl(imageUrl: String): String {
        val lower = imageUrl.lowercase(Locale.ROOT)
        return when {
            "mangapill.com" in lower || "readdetectiveconan.com" in lower -> "https://mangapill.com/"
            "mangabats.com" in lower || "2xstorage.com" in lower || "mkklcdn" in lower -> "https://www.mangabats.com/"
            "mangakatana.com" in lower -> "https://mangakatana.com/"
            else -> "$BASE_URL/manga"
        }
    }

    /** Builds the JSON body for `POST /manga/pass/post` (`{"post":"<url>"}`). */
    fun buildPassPostBody(postUrl: String): String =
        "{\"post\":${json.encodeToString(JsonPrimitive(postUrl))}}"

    fun describeHttpError(code: Int, body: String): String {
        val parsed = runCatching { json.decodeFromString<ErrorDto>(body) }.getOrNull()
        val detail = parsed?.message ?: parsed?.error
        if (code == 403 && detail.equals("locked", ignoreCase = true)) {
            return "Inkfold access is locked (403). Check the @Mnilax post link in Settings → Inkfold, or open Inkfold in WebView (mnim.app/manga) to unlock 24-hour access, then refresh."
        }
        return when (code) {
            403 -> "Inkfold denied access (403${detail?.let { ": $it" } ?: ""}). Open in WebView (mnim.app/manga) to unlock."
            404 -> "Not found on Inkfold (404)"
            429 -> "Rate limited by Inkfold (429). Please wait a moment and try again."
            else -> "Inkfold returned HTTP $code${detail?.let { ": $it" } ?: ""}"
        }
    }

    private val NUMBER_REGEX = Regex("""\d+(?:\.\d+)?""")
}

/**
 * Minimal streaming JSON reader designed specifically for Inkfold's large `/manga/catalog` array.
 * Keeps peak memory low on iOS (Tachimanga) and mobile devices by never materializing the raw JSON
 * string or an intermediate JsonElement AST.
 */
private class JsonStreamReader(private val reader: BufferedReader) {
    private var pushed: Int = -2 // -2 = empty, -1 = EOF, >=0 = char

    private fun nextChar(): Int {
        if (pushed != -2) {
            val c = pushed
            pushed = -2
            return c
        }
        return reader.read()
    }

    private fun pushBack(c: Int) {
        pushed = c
    }

    private fun nextNonWhitespace(): Int {
        while (true) {
            val c = nextChar()
            if (c == -1) return -1
            if (c != ' '.code && c != '\n'.code && c != '\r'.code && c != '\t'.code) return c
        }
    }

    fun peek(expected: Char): Boolean {
        val c = nextNonWhitespace()
        pushBack(c)
        return c == expected.code
    }

    fun tryConsume(expected: Char): Boolean {
        val c = nextNonWhitespace()
        if (c == expected.code) return true
        pushBack(c)
        return false
    }

    fun expect(expected: Char) {
        val c = nextNonWhitespace()
        if (c != expected.code) {
            throw IllegalStateException("Expected '$expected' in catalog JSON, got '${if (c == -1) "EOF" else c.toChar()}'")
        }
    }

    fun readString(): String {
        val first = nextNonWhitespace()
        if (first == 'n'.code) {
            // null -> treat as empty string
            expectLiteral("ull")
            return ""
        }
        if (first != '"'.code) {
            throw IllegalStateException("Expected '\"' in catalog JSON, got '${if (first == -1) "EOF" else first.toChar()}'")
        }
        val sb = StringBuilder()
        while (true) {
            val c = nextChar()
            if (c == -1) throw IllegalStateException("Unterminated string in catalog JSON")
            if (c == '"'.code) return sb.toString()
            if (c == '\\'.code) {
                when (val esc = nextChar()) {
                    '"'.code -> sb.append('"')
                    '\\'.code -> sb.append('\\')
                    '/'.code -> sb.append('/')
                    'b'.code -> sb.append('\b')
                    'f'.code -> sb.append('\u000C')
                    'n'.code -> sb.append('\n')
                    'r'.code -> sb.append('\r')
                    't'.code -> sb.append('\t')
                    'u'.code -> {
                        var hex = 0
                        repeat(4) {
                            val h = nextChar()
                            val digit = Character.digit(h, 16)
                            if (digit < 0) throw IllegalStateException("Invalid unicode escape in catalog JSON")
                            hex = (hex shl 4) or digit
                        }
                        sb.append(hex.toChar())
                    }
                    else -> throw IllegalStateException("Invalid escape '\\${esc.toChar()}' in catalog JSON")
                }
            } else {
                sb.append(c.toChar())
            }
        }
    }

    fun readInt(): Int {
        val first = nextNonWhitespace()
        if (first == 'n'.code) {
            expectLiteral("ull")
            return 0
        }
        var negative = false
        var c = first
        if (c == '-'.code) {
            negative = true
            c = nextChar()
        }
        var value = 0
        while (c in '0'.code..'9'.code) {
            value = value * 10 + (c - '0'.code)
            c = nextChar()
        }
        // Skip optional decimal/exponent portion if present
        if (c == '.'.code || c == 'e'.code || c == 'E'.code) {
            while (c == '.'.code || c == 'e'.code || c == 'E'.code || c == '+'.code || c == '-'.code || c in '0'.code..'9'.code) {
                c = nextChar()
            }
        }
        pushBack(c)
        return if (negative) -value else value
    }

    fun readStringArray(): List<String> {
        expect('[')
        if (tryConsume(']')) return emptyList()
        val list = ArrayList<String>(4)
        while (true) {
            list.add(readString())
            if (!tryConsume(',')) break
        }
        expect(']')
        return list
    }

    fun skipValue() {
        val c = nextNonWhitespace()
        when (c) {
            '"'.code -> {
                pushBack(c)
                readString()
            }
            '['.code -> {
                if (!tryConsume(']')) {
                    while (true) {
                        skipValue()
                        if (!tryConsume(',')) break
                    }
                    expect(']')
                }
            }
            '{'.code -> {
                if (!tryConsume('}')) {
                    while (true) {
                        readString()
                        expect(':')
                        skipValue()
                        if (!tryConsume(',')) break
                    }
                    expect('}')
                }
            }
            't'.code -> expectLiteral("rue")
            'f'.code -> expectLiteral("alse")
            'n'.code -> expectLiteral("ull")
            else -> {
                var ch = c
                while (ch == '-'.code || ch == '+'.code || ch == '.'.code || ch == 'e'.code || ch == 'E'.code || ch in '0'.code..'9'.code) {
                    ch = nextChar()
                }
                pushBack(ch)
            }
        }
    }

    private fun expectLiteral(rest: String) {
        for (expected in rest) {
            if (nextChar() != expected.code) {
                throw IllegalStateException("Unexpected literal token in catalog JSON")
            }
        }
    }
}
