package ru.algocode.tracker.data

import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

class StandingsClient {
    suspend fun fetch(url: String): JsonObject = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        http.newCall(req).execute().use { res ->
            check(res.isSuccessful) { "HTTP ${res.code}" }
            Json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject
        }
    }
}
