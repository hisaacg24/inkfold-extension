package eu.kanade.tachiyomi.extension.all.inkfold

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Seeded book entry from `GET /manga/library`. */
@Serializable
data class SeedBookDto(
    val id: String,
    val name: String = "",
    @SerialName("B") val primary: BookSourceDto? = null,
    @SerialName("A") val mirror: BookSourceDto? = null,
)

/** Chapter listing response from `GET /manga/book/{id}`. */
@Serializable
data class BookDetailsDto(
    @SerialName("B") val primary: BookSourceDto? = null,
    @SerialName("A") val mirror: BookSourceDto? = null,
)

/** Chapter numbers and optional display labels for one Inkfold chapter source (`B` or `A`). */
@Serializable
data class BookSourceDto(
    val cover: String? = null,
    val nums: List<String> = emptyList(),
    val labels: Map<String, String>? = null,
    val language: String? = null,
)

/** Object-shaped response from `GET /manga/pages/{id}{source}/{chapter}` (used by MangaDex entries). */
@Serializable
data class PagesObjectDto(
    val urls: List<String> = emptyList(),
    val fallback: List<String> = emptyList(),
    val link: String? = null,
    val by: String? = null,
)

/** Error payload returned by Inkfold endpoints (e.g. `{"error":"locked"}`). */
@Serializable
data class ErrorDto(
    val error: String? = null,
    val message: String? = null,
)
