package eu.kanade.tachiyomi.extension.all.inkfold

import eu.kanade.tachiyomi.source.model.Filter

class TypeFilter : Filter.Select<String>("Type", TYPE_LABELS)
class SortFilter : Filter.Select<String>("Sort", SORT_LABELS)
class StatusFilter : Filter.Select<String>("Status", STATUS_LABELS)
class ProviderFilter : Filter.Select<String>("Provider", PROVIDER_LABELS)
class LanguageFilter(options: Array<String>) : Filter.Select<String>("Language", options)

class GenreCheck(name: String) : Filter.CheckBox(name)
class GenreGroup(genres: List<GenreCheck>) : Filter.Group<GenreCheck>("Genres (match all)", genres)

enum class SortMode {
    POPULAR,
    HIGHEST_CHAPTER,
    TITLE_AZ,
    TITLE_ZA,
}

data class SearchParams(
    val query: String = "",
    val kind: String? = null,
    val sort: SortMode = SortMode.POPULAR,
    val status: String? = null,
    val provider: String? = null,
    val language: String? = null,
    val genres: Set<String> = emptySet(),
)

val TYPE_LABELS = arrayOf("All", "Manga", "Manhwa", "Manhua")
val TYPE_KEYS = arrayOf<String?>(null, "Manga", "Manhwa", "Manhua")

val SORT_LABELS = arrayOf("Most popular", "Highest chapter", "Title A–Z", "Title Z–A")
val SORT_KEYS = arrayOf(
    SortMode.POPULAR,
    SortMode.HIGHEST_CHAPTER,
    SortMode.TITLE_AZ,
    SortMode.TITLE_ZA,
)

val STATUS_LABELS = arrayOf("All statuses", "Ongoing", "Completed", "Hiatus", "Cancelled")
val STATUS_KEYS = arrayOf<String?>(null, "Ongoing", "Completed", "Hiatus", "Cancelled")

val PROVIDER_LABELS = arrayOf("All providers", "MangaKatana", "MangaDex", "MangaBat")
val PROVIDER_KEYS = arrayOf<String?>(null, "", "D", "K")

val DEFAULT_LANGUAGES = listOf(
    "en", "es-la", "pt-br", "vi", "fr", "id", "ru", "ko", "es", "zh", "zh-hk",
    "tr", "pl", "it", "hu", "ja", "de", "ar", "pt", "th", "uk", "fa", "cs",
    "ms", "tl", "bg", "bn", "da", "fi", "he", "hi", "kk", "mn",
)

val DEFAULT_GENRES = listOf(
    "4-Koma", "Action", "Adaptation", "Adult", "Adventure", "Aliens", "Animals",
    "Anthology", "Artbook", "Award Winning", "Boys' Love", "Comedy", "Comic",
    "Cooking", "Crime", "Crossdressing", "Delinquents", "Demons", "Doujinshi",
    "Drama", "Ecchi", "Erotica", "Fan Colored", "Fantasy", "Full Color", "Game",
    "Gender Bender", "Ghosts", "Girls' Love", "Gore", "Gourmet", "Gyaru", "Harem",
    "Historical", "Horror", "Isekai", "Josei", "Long Strip", "Mafia", "Magic",
    "Magical Girls", "Mahjong", "Martial Arts", "Mecha", "Medical", "Military",
    "Monster Girls", "Monsters", "Music", "Mystery", "Ninja", "Office Workers",
    "Official Colored", "Oneshot", "Overpowered MC", "Philosophical", "Police",
    "Post-Apocalyptic", "Psychological", "Reincarnation", "Reverse Harem",
    "Romance", "Samurai", "School Life", "Sci-Fi", "Seinen", "Self-Published",
    "Sexual violence", "Shoujo", "Shoujo Ai", "Shounen", "Shounen Ai",
    "Slice of Life", "Sports", "Super Power", "Superhero", "Supernatural",
    "Survival", "Suspense", "Thriller", "Time Travel", "Traditional Games",
    "Tragedy", "Vampires", "Video Games", "Villainess", "Virtual Reality",
    "Web Comic", "Webtoon", "Worth the read", "Wuxia", "Yaoi", "Yuri", "Zombies",
)
