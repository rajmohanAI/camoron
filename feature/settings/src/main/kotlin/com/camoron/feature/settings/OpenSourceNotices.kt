package com.camoron.feature.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One entry on the Open-source notices screen: a library, an AI model or a data set Camoron ships. */
data class Notice(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val website: String?,
    val licences: List<Licence>,
    /** AI models and data files, which ship as assets rather than as libraries. */
    val isModelOrData: Boolean,
)

data class Licence(val name: String, val url: String?, val text: String?)

/**
 * Reads the aboutlibraries.json the build writes (see app/build.gradle.kts): every library the app
 * depends on, plus the hand-written entries in config/aboutlibraries for models and data.
 */
object OpenSourceNotices {
    /** Prefix of the hand-written entries' ids (config/aboutlibraries/libraries). */
    const val MODEL_OR_DATA_PREFIX = "camoron.notices:"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Models and data first, then libraries, each by name. Artifacts that share a name and a
     * licence (a library's Android and common parts, say) are listed once.
     */
    fun parse(text: String): List<Notice> {
        val root = json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        val licences = (root["licenses"] as? JsonObject).orEmpty().mapValues { (key, value) ->
            val obj = value as? JsonObject
            Licence(
                name = obj.string("name") ?: key,
                url = obj.string("url"),
                text = obj.string("content")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        val notices = (root["libraries"] as? JsonArray).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.string("uniqueId") ?: return@mapNotNull null
            val keys = (obj["licenses"] as? JsonArray).orEmpty().mapNotNull { it.stringOrNull() }
            Notice(
                id = id,
                name = obj.string("name")?.takeIf { it.isNotBlank() } ?: id.substringAfter(':'),
                version = obj.string("artifactVersion").orEmpty(),
                description = obj.string("description").orEmpty().trim(),
                website = obj.string("website")?.takeIf { it.startsWith("http") },
                licences = keys.map { licences[it] ?: Licence(name = it, url = null, text = null) },
                isModelOrData = id.startsWith(MODEL_OR_DATA_PREFIX),
            )
        }
        return notices
            .distinctBy { it.name.lowercase() to it.licences.map(Licence::name) }
            .sortedWith(compareBy<Notice> { !it.isModelOrData }.thenBy { it.name.lowercase() })
    }

    private fun JsonObject?.string(key: String): String? = this?.get(key)?.stringOrNull()

    private fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
