package ru.algocode.tracker.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/** Refreshes the GitHub-hosted source manifest on every monitoring cycle. */
class SourcesRepository(context: Context) {
    companion object {
        const val SOURCES_URL = "https://github.com/shreef3k/algocode-tracker-data/releases/download/sources/sources.json"
    }

    private val cacheFile = File(context.filesDir, "standings_sources_cache.json")
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    data class SourceList(val urls: List<String>, val fromCache: Boolean, val error: String? = null, val labels: Map<String, String> = emptyMap())

    /** No bundled/default sources: first launch uses only the remote manifest. */
    suspend fun getSources(): SourceList = withContext(Dispatchers.IO) {
        val cached = readCache()
        try {
            val manifest = getJson(SOURCES_URL)
            val entries = parseEntries(manifest)
            val urls = entries.map { it.first }.distinct().ifEmpty { error("sources.json не содержит URLs") }
            val labels = entries.filter { it.second.isNotBlank() }.toMap()
            writeCache(urls, labels, System.currentTimeMillis())
            SourceList(urls, false, labels = labels)
        } catch (e: Exception) {
            val detail = "${e::class.simpleName}: ${e.message ?: "без сообщения"} | URL: $SOURCES_URL"
            if (cached != null) SourceList(cached.urls, true, detail, cached.labels)
            else SourceList(emptyList(), false, detail)
        }
    }

    private data class Cache(val urls: List<String>, val checkedAt: Long, val labels: Map<String, String>)

    private fun readCache(): Cache? = runCatching {
        if (!cacheFile.exists()) return null
        val root = Json.parseToJsonElement(cacheFile.readText()).jsonObject
        val urls = root["urls"]?.jsonArray?.map { it.jsonPrimitive.content }?.filter(::isHttpUrl).orEmpty()
        if (urls.isEmpty()) return null
        val labels = root["labels"]?.jsonObject?.mapNotNull { (url, value) ->
            value.jsonPrimitive.contentOrNull?.let { url to it }
        }?.toMap().orEmpty()
        Cache(urls, root["checkedAt"]?.jsonPrimitive?.longOrNull ?: 0L, labels)
    }.getOrNull()

    private fun parseEntries(root: JsonObject): List<Pair<String, String>> {
        val list = root["sources"]?.jsonArray ?: root["urls"]?.jsonArray
            ?: throw IllegalStateException("В manifest нет массива 'sources' или 'urls'. Корневые ключи: ${root.keys.joinToString()}")
        return list.mapNotNull { item ->
            val url: String?
            val label: String
            when (item) {
                is JsonPrimitive -> { url = item.contentOrNull; label = "" }
                is JsonObject -> {
                    url = (item["url"] as? JsonPrimitive)?.contentOrNull
                    label = listOf("parallelName", "parallel_name", "displayName", "display_name", "parallel", "label", "name", "title", "group")
                        .firstNotNullOfOrNull { key -> (item[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
                }
                else -> { url = null; label = "" }
            }
            url?.trim()?.takeIf(::isHttpUrl)?.let { it to label.trim() }
        }.distinctBy { it.first }.also { parsed ->
            if (parsed.isEmpty()) throw IllegalStateException("Массив sources/urls пуст или содержит только невалидные URL")
        }
    }

    private fun isHttpUrl(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

    private fun getJson(url: String): JsonObject {
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        return http.newCall(req).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val preview = body.take(500).replace("\n", " ")
                throw IllegalStateException("HTTP ${response.code} ${response.message}; ответ: ${preview.ifBlank { "<пусто>" }}")
            }
            try {
                Json.parseToJsonElement(body).jsonObject
            } catch (jsonError: Exception) {
                // Recover a common manually-edited manifest mistake: missing closing ] for sources.
                val repaired = repairManifest(body)
                if (repaired != body) {
                    runCatching { return@use Json.parseToJsonElement(repaired).jsonObject }
                }
                throw IllegalStateException("JSON manifest некорректен: ${jsonError.message}; первые 500 символов: ${body.take(500)}", jsonError)
            }
        }
    }

    /** Repairs simple JSON punctuation mistakes without altering URL strings. */
    private fun repairManifest(input: String): String {
        val text = input.trim()
        var inString = false
        var escaped = false
        var square = 0
        var curly = 0
        for (ch in text) {
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
            } else {
                when (ch) {
                    '"' -> inString = true
                    '[' -> square++
                    ']' -> square--
                    '{' -> curly++
                    '}' -> curly--
                }
            }
        }
        if (square <= 0 || curly != 0 || !text.endsWith('}')) return input
        var repaired = text.dropLast(1).trimEnd()
        while (repaired.endsWith(',')) repaired = repaired.dropLast(1).trimEnd()
        repaired += "]}"
        return repaired
    }

    private fun writeCache(urls: List<String>, labels: Map<String, String>, checkedAt: Long) {
        runCatching {
            val tmp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
            tmp.writeText(buildJsonObject {
                put("manifestUrl", SOURCES_URL)
                put("checkedAt", checkedAt)
                put("urls", JsonArray(urls.map(::JsonPrimitive)))
                put("labels", buildJsonObject { labels.forEach { (url, label) -> put(url, label) } })
            }.toString())
            if (!tmp.renameTo(cacheFile)) { cacheFile.writeText(tmp.readText()); tmp.delete() }
        }
    }
}
