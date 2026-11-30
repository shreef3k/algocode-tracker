package ru.algocode.tracker

import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*
import ru.algocode.tracker.data.StandingsClient
import ru.algocode.tracker.data.SourcesRepository
import ru.algocode.tracker.data.StatisticsRepository
import ru.algocode.tracker.domain.SolveEvent
import ru.algocode.tracker.domain.TrackerState
import ru.algocode.tracker.domain.StatisticsState
import ru.algocode.tracker.domain.ParallelSource
import ru.algocode.tracker.domain.StudentStanding
import ru.algocode.tracker.domain.ProblemStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.security.MessageDigest

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val monitoringPrefs = getSharedPreferences(MonitoringForegroundService.PREFS, MODE_PRIVATE)
        val appPrefs = getSharedPreferences("algocode_tracker_app", MODE_PRIVATE)
        if (!monitoringPrefs.getBoolean("v040_theme_initialized", false)) {
            runCatching {
                val settingsFile = File(filesDir, "tracker_settings.json")
                val previous = if (settingsFile.exists()) {
                    Json.parseToJsonElement(settingsFile.readText()).jsonObject
                } else {
                    buildJsonObject { put("intervalSeconds", 15) }
                }
                val savedInterval = (previous["intervalSeconds"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(5, 600)
                settingsFile.writeText(buildJsonObject {
                    put("intervalSeconds", savedInterval)
                    put("darkTheme", true)
                }.toString())
            }.onSuccess {
                monitoringPrefs.edit().putBoolean("v040_theme_initialized", true).apply()
            }
        }
        if (!monitoringPrefs.getBoolean("v040_monitoring_initialized", false)) {
            monitoringPrefs.edit()
                .putBoolean(MonitoringForegroundService.KEY_ENABLED, true)
                .putBoolean("v040_monitoring_initialized", true)
                .apply()
            val monitoringIntent = Intent(this, MonitoringForegroundService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(monitoringIntent)
                else startService(monitoringIntent)
            }
        }
        setContent {
            val vm: TrackerViewModel = viewModel()
            val state by vm.state.collectAsState()
            MaterialTheme(
                colorScheme = if (state.darkTheme) darkColorScheme() else lightColorScheme(),
                shapes = Shapes(
                    extraSmall = RoundedCornerShape(8.dp, 12.dp, 8.dp, 12.dp),
                    small = RoundedCornerShape(12.dp, 20.dp, 12.dp, 20.dp),
                    medium = RoundedCornerShape(18.dp, 26.dp, 18.dp, 26.dp),
                    large = RoundedCornerShape(24.dp, 32.dp, 24.dp, 32.dp),
                    extraLarge = RoundedCornerShape(30.dp, 38.dp, 30.dp, 38.dp)
                )
            ) {
                var showChannelInvite by rememberSaveable {
                    mutableStateOf(!appPrefs.getBoolean("channel_invite_subscribed", false))
                }
                val inviteUriHandler = LocalUriHandler.current
                TrackerScreen(vm)
                if (showChannelInvite) {
                    AlertDialog(
                        onDismissRequest = {
                            // Dismiss only for this app session. Show again on the next start unless subscribed.
                            showChannelInvite = false
                        },
                        title = { Text("Подпишись на канал Algocode Tracker") },
                        text = { Text("В канале публикуются новости приложения, обновления и важные объявления.") },
                        confirmButton = {
                            TextButton(onClick = {
                                appPrefs.edit().putBoolean("channel_invite_subscribed", true).apply()
                                showChannelInvite = false
                                runCatching { inviteUriHandler.openUri("https://t.me/algocode_tracker") }
                            }) { Text("Подписаться") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                // "Later" postpones the invitation until the next app start.
                                showChannelInvite = false
                            }) { Text("Позже") }
                        }
                    )
                }
            }
        }
    }
}


class TrackerViewModel(application: Application) : AndroidViewModel(application) {
    private val client = StandingsClient()
    private val sourcesRepository = SourcesRepository(application)
    private val statisticsRepository = StatisticsRepository(application, sourcesRepository, client)
    private val statisticsPreferencesFile = File(application.filesDir, "statistics_preferences.json")
    private val savedStatisticsPreferences = readStatisticsPreferences()
    private val selectedUsersBySource = savedStatisticsPreferences.third.toMutableMap()
    private val _statistics = MutableStateFlow(StatisticsState(
        selectedSourceUrl = savedStatisticsPreferences.first,
        selectedUserId = savedStatisticsPreferences.first?.let { savedStatisticsPreferences.third[it] }
    ))
    val statistics: StateFlow<StatisticsState> = _statistics
    private val feedFile = File(application.filesDir, "solve_feed.json")
    private val settingsFile = File(application.filesDir, "tracker_settings.json")
    private val savedFeed = readSavedFeed()
    private val settings = readSettings()
    private val _state = MutableStateFlow(TrackerState(events = savedFeed, intervalSeconds = settings.first, darkTheme = settings.second))
    val state: StateFlow<TrackerState> = _state
    private val known = mutableSetOf<String>().apply { addAll(savedFeed.map { it.key }) }
    private var pollingJob: Job? = null

    init { startPolling() }
    fun selectParallel(p: String) { _state.update { it.copy(selectedParallel = p) } }

    private fun readStatisticsPreferences(): Triple<String?, String?, Map<String, String>> = runCatching {
        if (!statisticsPreferencesFile.exists()) return Triple(null, null, emptyMap())
        val obj = Json.parseToJsonElement(statisticsPreferencesFile.readText()).jsonObject
        val bySource = obj["usersBySource"]?.jsonObject?.mapNotNull { (url, id) ->
            id.jsonPrimitive.contentOrNull?.let { url to it }
        }?.toMap().orEmpty()
        Triple(obj["sourceUrl"]?.jsonPrimitive?.contentOrNull, obj["userId"]?.jsonPrimitive?.contentOrNull, bySource)
    }.getOrDefault(Triple(null, null, emptyMap()))

    private fun saveStatisticsPreferences() {
        runCatching {
            statisticsPreferencesFile.writeText(buildJsonObject {
                _statistics.value.selectedSourceUrl?.let { put("sourceUrl", it) }
                _statistics.value.selectedUserId?.let { put("userId", it) }
                put("usersBySource", buildJsonObject { selectedUsersBySource.forEach { (url, id) -> put(url, id) } })
            }.toString())
        }
    }

    fun setStatisticsSearch(query: String) { _statistics.update { it.copy(searchQuery = query) } }

    fun selectStatisticsStudent(id: String) {
        val current = _statistics.value
        val contests = current.rawJson?.let { raw ->
            current.selectedSourceUrl?.let { url -> statisticsRepository.buildStudentContests(raw, url, id) }
        }.orEmpty()
        _statistics.update { it.copy(selectedUserId = id, searchQuery = "", studentContests = contests) }
        _statistics.value.selectedSourceUrl?.let { selectedUsersBySource[it] = id }
        saveStatisticsPreferences()
    }

    fun selectStatisticsSource(url: String) {
        if (_statistics.value.selectedSourceUrl == url && _statistics.value.statistics != null) return
        _statistics.update { it.copy(selectedSourceUrl = url, selectedUserId = selectedUsersBySource[url], searchQuery = "", statistics = null, rawJson = null, studentContests = emptyList(), isLoading = true, fromCache = false, error = null) }
        saveStatisticsPreferences()
        viewModelScope.launch { loadStatisticsSource(url) }
    }

    fun refreshStatistics() {
        viewModelScope.launch {
            _statistics.update { it.copy(isLoading = true, error = null) }
            try {
                val result = statisticsRepository.getParallelSources()
                if (result.sources.isEmpty()) {
                    _statistics.update { it.copy(sources = emptyList(), selectedSourceUrl = null, selectedUserId = null, statistics = null, rawJson = null, studentContests = emptyList(), isLoading = false, error = result.error ?: "В manifest пока нет standings-источников") }
                    saveStatisticsPreferences()
                    return@launch
                }
                val previous = _statistics.value.selectedSourceUrl
                val selected = result.sources.firstOrNull { it.url == previous } ?: result.sources.first()
                _statistics.update { it.copy(sources = result.sources, selectedSourceUrl = selected.url, isLoading = true, error = result.error) }
                if (selected.url != previous) {
                    _statistics.update { it.copy(selectedUserId = selectedUsersBySource[selected.url], statistics = null, rawJson = null, studentContests = emptyList()) }
                    saveStatisticsPreferences()
                }
                loadStatisticsSource(selected.url, result.fromCache)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _statistics.update { it.copy(isLoading = false, error = "Не удалось получить список параллелей: ${e.message ?: e::class.simpleName}") }
            }
        }
    }

    private suspend fun loadStatisticsSource(url: String, manifestFromCache: Boolean = false) {
        val source = _statistics.value.sources.firstOrNull { it.url == url } ?: ParallelSource(url, url.trimEnd('/').substringAfterLast('/'))
        try {
            val result = statisticsRepository.load(source)
            val current = _statistics.value
            if (current.selectedSourceUrl != url) return
            val savedUser = current.selectedUserId
            val validUser = savedUser?.takeIf { id -> result.statistics.students.any { it.id == id } }
            val updatedSources = current.sources.map { if (it.url == url) result.source else it }
            _statistics.update {
                it.copy(
                    sources = updatedSources,
                    statistics = result.statistics,
                    rawJson = result.rawJson,
                    selectedUserId = validUser,
                    studentContests = validUser?.let { statisticsRepository.buildStudentContests(result.rawJson, url, it) }.orEmpty(),
                    isLoading = false,
                    fromCache = result.fromCache || manifestFromCache,
                    error = result.error,
                    lastUpdated = System.currentTimeMillis()
                )
            }
            if (validUser != savedUser) saveStatisticsPreferences()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (_statistics.value.selectedSourceUrl == url) {
                _statistics.update { it.copy(isLoading = false, statistics = null, rawJson = null, studentContests = emptyList(), error = "Не удалось загрузить standings: ${e.message ?: e::class.simpleName}") }
            }
        }
    }

    fun refreshSelectedStatistics() {
        val url = _statistics.value.selectedSourceUrl ?: return
        _statistics.update { it.copy(isLoading = true, error = null) }
        viewModelScope.launch { loadStatisticsSource(url) }
    }
    fun setInterval(seconds: Int) {
        val safe = seconds.coerceIn(5, 600)
        _state.update { it.copy(intervalSeconds = safe) }
        saveSettings(safe, _state.value.darkTheme)
        startPolling()
    }
    fun setDarkTheme(enabled: Boolean) {
        _state.update { it.copy(darkTheme = enabled) }
        saveSettings(_state.value.intervalSeconds, enabled)
    }

    fun addTestSolve() {
        val event = SolveEvent(
            key = "test-solve-${System.currentTimeMillis()}", student = "Тестовый ученик", parallel = "10 класс",
            contest = "Тестовый контест", problem = "A — Тестовая задача", verdict = "OK", penalty = 0,
            detectedAt = System.currentTimeMillis(), eventType = "SOLVE"
        )
        addTestEvent(event)
    }

    fun addTestContest() {
        val event = SolveEvent(
            key = "test-contest-${System.currentTimeMillis()}", student = "", parallel = "",
            contest = "Тестовый новый контест", problem = "A - Пример задачи\nB - Ещё одна задача",
            verdict = "NEW_CONTEST", penalty = 0, detectedAt = System.currentTimeMillis(),
            eventType = "CONTEST", contestUrl = "https://ejudge.old.algocode.ru/cgi-bin/new-client?contest_id=123456"
        )
        addTestEvent(event)
    }

    private fun addTestEvent(event: SolveEvent) {
        _state.update { old ->
            val updated = (listOf(event) + old.events).distinctBy(SolveEvent::key)
            saveFeed(updated)
            old.copy(events = updated, status = "Добавлено тестовое сообщение")
        }
    }

    fun clearFeed() {
        _state.update { it.copy(events = emptyList(), selectedParallel = "Все", status = "Лента очищена") }
        saveFeed(emptyList())
    }

    private fun readSettings(): Pair<Int, Boolean> = try {
        if (!settingsFile.exists()) {
            Pair(15, true)
        } else {
            val o = Json.parseToJsonElement(settingsFile.readText()).jsonObject
            val interval = (o["intervalSeconds"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(5, 600)
            val darkTheme = o["darkTheme"]?.jsonPrimitive?.booleanOrNull ?: false
            Pair(interval, darkTheme)
        }
    } catch (_: Exception) {
        Pair(15, true)
    }

    private fun saveSettings(interval: Int, darkTheme: Boolean) {
        runCatching {
            val tmp = File(settingsFile.parentFile, "tracker_settings.json.tmp")
            tmp.writeText(buildJsonObject { put("intervalSeconds", interval); put("darkTheme", darkTheme) }.toString())
            if (!tmp.renameTo(settingsFile)) { settingsFile.writeText(tmp.readText()); tmp.delete() }
        }
    }

    private fun seenFile(url: String) = File(feedFile.parentFile, "seen_${sha256(url)}.json")
    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun readSeenKeys(url: String): Set<String> = try {
        val f = seenFile(url)
        if (!f.exists()) emptySet() else Json.parseToJsonElement(f.readText()).jsonArray.map { it.jsonPrimitive.content }.toSet()
    } catch (_: Exception) { emptySet() }
    private fun saveSeenKeys(url: String, keys: Set<String>) {
        runCatching {
            val f = seenFile(url); val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JsonArray(keys.map { JsonPrimitive(it) }).toString())
            if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
        }
    }

    private fun contestIdsFileFor(url: String) = File(feedFile.parentFile, "contest_ids_${sha256(url)}.json")
    private fun readContestIds(url: String): Set<String> = try {
        val f = contestIdsFileFor(url)
        if (!f.exists()) emptySet() else Json.parseToJsonElement(f.readText()).jsonArray.map { it.jsonPrimitive.content }.toSet()
    } catch (_: Exception) { emptySet() }
    private fun saveContestIds(url: String, ids: Set<String>) {
        runCatching {
            val f = contestIdsFileFor(url); val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(JsonArray(ids.map { JsonPrimitive(it) }).toString())
            if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
        }
    }

    private fun readSavedFeed(): List<SolveEvent> = try {
        if (!feedFile.exists()) emptyList() else {
            val root = Json.parseToJsonElement(feedFile.readText()).jsonArray
            root.mapNotNull { item ->
                val o = item.jsonObject
                SolveEvent(
                    key = o["key"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                    student = o["student"]?.jsonPrimitive?.content ?: "",
                    parallel = o["parallel"]?.jsonPrimitive?.content ?: "",
                    contest = o["contest"]?.jsonPrimitive?.content ?: "",
                    problem = o["problem"]?.jsonPrimitive?.content ?: "",
                    verdict = o["verdict"]?.jsonPrimitive?.content ?: "OK",
                    penalty = o["penalty"]?.jsonPrimitive?.intOrNull ?: 0,
                    detectedAt = o["detectedAt"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(),
                    eventType = o["eventType"]?.jsonPrimitive?.contentOrNull ?: "SOLVE",
                    contestUrl = o["contestUrl"]?.jsonPrimitive?.contentOrNull
                )
            }
        }
    } catch (_: Exception) { emptyList() }

    private fun saveFeed(events: List<SolveEvent>) {
        runCatching {
            val array = JsonArray(events.map { e -> buildJsonObject {
                put("key", e.key); put("student", e.student); put("parallel", e.parallel)
                put("contest", e.contest); put("problem", e.problem); put("verdict", e.verdict)
                put("penalty", e.penalty); put("detectedAt", e.detectedAt); put("eventType", e.eventType)
                e.contestUrl?.let { put("contestUrl", it) }
            } })
            val temp = File(feedFile.parentFile, "solve_feed.json.tmp")
            temp.writeText(array.toString())
            if (!temp.renameTo(feedFile)) { feedFile.writeText(array.toString()); temp.delete() }
        }
    }

    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            _state.update { it.copy(isPolling = true, status = "Мониторинг запущен · обновление источников") }
            while (isActive) {
                try {
                    // Manifest is downloaded again every polling interval, including on first launch.
                    val sourceResult = sourcesRepository.getSources()
                    val sources = sourceResult.urls
                    val statsSources = statisticsRepository.toParallelSources(sourceResult)
                    var removedSelectedStatsSource: String? = null
                    var statsSelectionChanged = false
                    _statistics.update { old ->
                        val previousSelected = old.selectedSourceUrl
                        val nextSelected = when {
                            previousSelected == null -> null
                            statsSources.any { it.url == previousSelected } -> previousSelected
                            else -> statsSources.firstOrNull()?.url
                        }
                        statsSelectionChanged = previousSelected != nextSelected
                        if (statsSelectionChanged) removedSelectedStatsSource = nextSelected
                        old.copy(
                            sources = statsSources,
                            selectedSourceUrl = nextSelected,
                            selectedUserId = if (statsSelectionChanged) nextSelected?.let { selectedUsersBySource[it] } else old.selectedUserId,
                            statistics = if (statsSelectionChanged) null else old.statistics,
                            rawJson = if (statsSelectionChanged) null else old.rawJson,
                            studentContests = if (statsSelectionChanged) emptyList() else old.studentContests,
                            searchQuery = if (statsSelectionChanged) "" else old.searchQuery,
                            fromCache = old.fromCache || sourceResult.fromCache,
                            error = sourceResult.error ?: old.error,
                            isLoading = if (statsSelectionChanged && nextSelected != null) true else old.isLoading
                        )
                    }
                    if (statsSelectionChanged) saveStatisticsPreferences()
                    removedSelectedStatsSource?.let { loadStatisticsSource(it, sourceResult.fromCache) }
                    var freshAll = emptyList<SolveEvent>()
                    val diagnostics = mutableListOf<String>()
                    sourceResult.error?.let { diagnostics += "Ошибка manifest: $it" }
                    if (sources.isNotEmpty()) {
                        val results = sources.map { sourceUrl -> async {
                            try {
                                val root = client.fetch(sourceUrl)
                                val parsedSolves = parse(root).map { it.copy(key = "$sourceUrl|${it.key}") }
                                val parsedContests = detectNewContests(root, sourceUrl).map { it.copy(key = "$sourceUrl|${it.key}") }
                                val parsed = parsedSolves + parsedContests
                                val sourceKnown = readSeenKeys(sourceUrl).toMutableSet().apply { addAll(savedFeed.map { it.key }) }
                                val fresh = parsed.filter { it.key !in sourceKnown && it.key !in known }
                                known.addAll(parsed.map { it.key })
                                sourceKnown.addAll(parsed.map { it.key })
                                saveSeenKeys(sourceUrl, sourceKnown)
                                Triple<String, List<SolveEvent>?, String?>(sourceUrl, fresh, null)
                            } catch (sourceError: Exception) {
                                if (sourceError is CancellationException) throw sourceError
                                Triple<String, List<SolveEvent>?, String?>(sourceUrl, null, "${sourceError::class.simpleName}: ${sourceError.message ?: "без сообщения"}")
                            }
                        } }.awaitAll()
                        results.forEach { (url, fresh, error) ->
                            if (fresh == null) {
                                diagnostics += "Источник: $url\nОшибка: ${error ?: "неизвестная ошибка"}"
                            } else freshAll += fresh
                        }
                    }
                    if (freshAll.isNotEmpty()) {
                        _state.update { old ->
                            val merged = (freshAll + old.events).distinctBy(SolveEvent::key)
                            saveFeed(merged)
                            old.copy(events = merged)
                        }
                    }
                    val srcStatus = when {
                        sources.isEmpty() && sourceResult.error != null -> "список источников недоступен"
                        sources.isEmpty() -> "нет источников в sources.json"
                        sourceResult.fromCache -> "источники из кеша"
                        else -> "список источников обновлён"
                    }
                    val sourceErrorCount = diagnostics.count { it.startsWith("Источник:") }
                    val errorSuffix = if (diagnostics.isNotEmpty()) " · ошибок: ${diagnostics.size}" else ""
                    val statusText = "Данные обновлены · $srcStatus · источников: ${sources.size - sourceErrorCount}/${sources.size} · новых событий: ${freshAll.size}$errorSuffix"
                    _state.update { it.copy(lastUpdated = System.currentTimeMillis(), diagnostics = diagnostics, status = statusText) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val details = "${e::class.simpleName}: ${e.message ?: "без сообщения"}"
                    _state.update { it.copy(status = "Ошибка обновления", diagnostics = listOf(details)) }
                }
                delay(_state.value.intervalSeconds * 1000L)
            }
        }
    }
    private fun detectNewContests(root: JsonObject, url: String): List<SolveEvent> {
        val contests = root["contests"]?.jsonArray ?: return emptyList()
        // Baseline and IDs are maintained independently for each source URL.
        val idFile = contestIdsFileFor(url)
        val ids = readContestIds(url).toMutableSet()
        if (!idFile.exists()) {
            contests.forEach { el -> el.jsonObject["id"]?.jsonPrimitive?.contentOrNull?.let(ids::add) }
            saveContestIds(url, ids)
            return emptyList()
        }
        val added = mutableListOf<SolveEvent>()
        contests.forEach { el ->
            val c = el.jsonObject
            val id = c["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            if (id !in ids) {
                val title = c["title"]?.jsonPrimitive?.contentOrNull ?: "Новый контест"
                val ejudgeId = c["ejudge_id"]?.jsonPrimitive?.contentOrNull
                val urlToContest = ejudgeId?.let { "https://ejudge.old.algocode.ru/cgi-bin/new-client?contest_id=$it" }
                val problems = c["problems"]?.jsonArray.orEmpty().map { p ->
                    val po = p.jsonObject
                    val short = po["short"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val long = po["long"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (long.isNotBlank()) "$short - $long" else short
                }.filter { it.isNotBlank() }
                added += SolveEvent(
                    key = "contest-event|$id", student = "", parallel = "", contest = title,
                    problem = problems.joinToString("\n"), verdict = "NEW_CONTEST", penalty = 0,
                    detectedAt = System.currentTimeMillis(), eventType = "CONTEST", contestUrl = urlToContest
                )
                ids.add(id)
            }
        }
        saveContestIds(url, ids)
        return added
    }

    private fun parse(root: JsonObject): List<SolveEvent> {
        val users = root["users"]?.jsonArray?.associateBy { it.jsonObject["id"]?.jsonPrimitive?.content.orEmpty() }.orEmpty()
        val contests = root["contests"]?.jsonArray ?: return emptyList()
        val out = mutableListOf<SolveEvent>()
        contests.forEach { cEl ->
            val c = cEl.jsonObject
            val contestTitle = c["title"]?.jsonPrimitive?.contentOrNull ?: "Контест"
            val problems = c["problems"]?.jsonArray ?: JsonArray(emptyList())
            val usersSolves = c["users"]?.jsonObject ?: return@forEach
            usersSolves.forEach { (uid, rows) ->
                val user = users[uid]?.jsonObject
                val name = user?.get("name")?.jsonPrimitive?.contentOrNull ?: "Ученик $uid"
                val parallel = listOf("parallel", "grade", "class", "group").firstNotNullOfOrNull { key -> user?.get(key)?.jsonPrimitive?.contentOrNull } ?: "Неизвестная параллель"
                rows.jsonArray.forEachIndexed { index, resultEl ->
                    val r = resultEl.jsonObject
                    val verdict = r["verdict"]?.jsonPrimitive?.contentOrNull ?: "?"
                    if (verdict == "OK") {
                        val p = problems.getOrNull(index)?.jsonObject
                        val short = p?.get("short")?.jsonPrimitive?.contentOrNull ?: "${index + 1}"
                        val long = p?.get("long")?.jsonPrimitive?.contentOrNull ?: ""
                        val task = if (long.isNotBlank()) "$short — $long" else short
                        val penalty = r["penalty"]?.jsonPrimitive?.intOrNull ?: 0
                        // Stable key independent of penalty, so the same solved problem is never treated as new.
                        val stable = "$uid|${c["id"]}|$index|OK"
                        out += SolveEvent(stable, name, parallel, contestTitle, task, verdict, penalty, System.currentTimeMillis())
                    }
                }
            }
        }
        return out
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun TrackerScreen(vm: TrackerViewModel = viewModel()) {
    val s by vm.state.collectAsState()
    val stats by vm.statistics.collectAsState()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(selectedTab) { if (selectedTab !in 0..2) selectedTab = 0 }
    LaunchedEffect(Unit) { vm.refreshStatistics() }
    var confirmClear by remember { mutableStateOf(false) }
    var intervalText by remember(s.intervalSeconds) { mutableStateOf(s.intervalSeconds.toString()) }
    val parallels = listOf("Все") + s.events.filter { it.eventType == "SOLVE" }.map { it.parallel }.distinct().sorted()
    val visible = s.events.filter { it.eventType == "CONTEST" || s.selectedParallel == "Все" || it.parallel == s.selectedParallel }
    val listState = rememberLazyListState()
    val listScope = rememberCoroutineScope()
    var newItemsCount by remember { mutableIntStateOf(0) }
    var previousKeys by remember { mutableStateOf(s.events.map { it.key }.toSet()) }

    // При открытии экрана и смене вкладки-фильтра возвращаемся к началу ленты.
    LaunchedEffect(s.selectedParallel) { listState.scrollToItem(0); newItemsCount = 0 }
    // Clear the new-item indicator as soon as the user manually reaches the top.
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
            .collect { isAtTop -> if (isAtTop) newItemsCount = 0 }
    }

    // Новые элементы автоматически поднимают ленту, только если пользователь не читает её ниже.
    // Если пользователь находится ниже или прокручивает список, показываем кнопку возврата наверх.
    LaunchedEffect(s.events.map { it.key }) {
        val currentKeys = s.events.map { it.key }.toSet()
        val added = currentKeys - previousKeys
        previousKeys = currentKeys
        if (added.isNotEmpty()) {
            val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            if (atTop && !listState.isScrollInProgress) {
                listState.animateScrollToItem(0)
                newItemsCount = 0
            } else {
                newItemsCount += added.size
            }
        }
    }

    val uriHandler = LocalUriHandler.current
    LaunchedEffect(selectedTab) {
        if (selectedTab == 1) {
            listState.scrollToItem(0)
            newItemsCount = 0
        }
    }

    Scaffold(
        topBar = {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.background,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp
            ) {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
                        .height(62.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Algocode Tracker",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Статистика") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                    label = { Text("Лента") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("Настройки") }
                )
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (selectedTab) {
                0 -> {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Статистика ученика", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Выберите параллель и ученика, чтобы посмотреть рейтинг, результаты и прогресс.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        StatisticsPanel(
                            state = stats,
                            expanded = true,
                            onExpandedChange = {},
                            onRefresh = vm::refreshStatistics,
                            onSourceSelected = vm::selectStatisticsSource,
                            onSearchChanged = vm::setStatisticsSearch,
                            onStudentSelected = vm::selectStatisticsStudent
                        )
                    }
                }

                1 -> {
                    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(s.status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        }
                        s.lastUpdated?.let {
                            Text("Последнее обновление: ${formatTime(it)}", style = MaterialTheme.typography.labelMedium)
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            parallels.forEach { parallel ->
                                FilterChip(
                                    selected = parallel == s.selectedParallel,
                                    onClick = { vm.selectParallel(parallel) },
                                    label = { Text(parallel, maxLines = 1) }
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Лента решений · ${visible.size}", style = MaterialTheme.typography.titleLarge)
                            TextButton(
                                onClick = { confirmClear = true },
                                enabled = s.events.isNotEmpty()
                            ) { Text("Очистить ленту") }
                        }
                        LazyColumn(
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f).fillMaxWidth()
                        ) {
                            items(visible, key = { it.key }) { event ->
                                ElevatedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (event.eventType == "CONTEST") {
                                            Text("Добавлен новый контест", style = MaterialTheme.typography.titleMedium)
                                            Text(event.contest, style = MaterialTheme.typography.titleSmall)
                                            if (event.problem.isNotBlank()) Text(event.problem, style = MaterialTheme.typography.bodyMedium)
                                            event.contestUrl?.let { url ->
                                                TextButton(onClick = { runCatching { uriHandler.openUri(url) } }) {
                                                    Text("Открыть контест")
                                                }
                                            }
                                        } else {
                                            Text(event.student, style = MaterialTheme.typography.titleMedium)
                                            Text("${event.problem} · ${event.contest}")
                                            Text(
                                                "${event.parallel} · OK${if (event.penalty > 0) " (штраф: ${event.penalty})" else " с первой попытки"}",
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
                                }
                            }
                            if (visible.isEmpty()) {
                                item {
                                    Text(
                                        "Пока нет событий. Новые решения появятся после обновления источников.",
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                }

                2 -> {
                    val context = LocalContext.current
                    var backgroundMonitoring by remember { mutableStateOf(context.getSharedPreferences(MonitoringForegroundService.PREFS, android.content.Context.MODE_PRIVATE).getBoolean(MonitoringForegroundService.KEY_ENABLED, true)) }
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text("Настройки", style = MaterialTheme.typography.headlineSmall)
                        ElevatedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Фоновый мониторинг", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Постоянное уведомление помогает Android не завершать мониторинг при сворачивании приложения. Для работы в глубоком энергосбережении Android всё равно может временно ограничивать сеть.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(if (backgroundMonitoring) "Мониторинг в фоне включён" else "Мониторинг в фоне выключен")
                                    Switch(
                                        checked = backgroundMonitoring,
                                        onCheckedChange = { enabled ->
                                            backgroundMonitoring = enabled
                                            val intent = Intent(context, MonitoringForegroundService::class.java)
                                            context.getSharedPreferences(MonitoringForegroundService.PREFS, android.content.Context.MODE_PRIVATE)
                                                .edit().putBoolean(MonitoringForegroundService.KEY_ENABLED, enabled).apply()
                                            if (enabled) {
                                                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
                                            } else {
                                                context.stopService(intent)
                                            }
                                        }
                                    )
                                }
                                Text("Интервал обновления: ${s.intervalSeconds} сек.", style = MaterialTheme.typography.bodyMedium)
                                OutlinedTextField(
                                    value = intervalText,
                                    onValueChange = { intervalText = it.filter(Char::isDigit).take(3) },
                                    label = { Text("Интервал (5–600 секунд)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    onClick = { vm.setInterval((intervalText.toIntOrNull() ?: 15).coerceIn(5, 600)); intervalText = (intervalText.toIntOrNull() ?: 15).coerceIn(5, 600).toString() },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Сохранить интервал") }
                            }
                        }
                        ElevatedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Оформление", style = MaterialTheme.typography.titleMedium)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(if (s.darkTheme) "Тёмная тема" else "Светлая тема")
                                    Switch(checked = s.darkTheme, onCheckedChange = vm::setDarkTheme)
                                }
                            }
                        }
                        ElevatedCard(
                            onClick = { runCatching { uriHandler.openUri("https://t.me/varohooka") } },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Text("🐛", style = MaterialTheme.typography.headlineLarge)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text("Telegram", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text("Сообщить о баге", style = MaterialTheme.typography.bodyMedium)
                                    Text("t.me/varohooka", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("↗", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        ElevatedCard(
                            onClick = { runCatching { uriHandler.openUri("https://github.com/shreef3k/algocode-tracker") } },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Text("GitHub", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text("Исходный код приложения", style = MaterialTheme.typography.titleMedium)
                                    Text("github.com/shreef3k/algocode-tracker", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("↗", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "semi vibecoded by @varohooka",
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            val isAtTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            if (selectedTab == 1 && !isAtTop) {
                Box(Modifier.align(Alignment.BottomEnd).padding(20.dp)) {
                    FloatingActionButton(
                        onClick = {
                            newItemsCount = 0
                            listScope.launch { listState.animateScrollToItem(0) }
                        },
                        shape = CircleShape,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ) { Text("↑", style = MaterialTheme.typography.headlineMedium) }
                    if (newItemsCount > 0) {
                        Surface(
                            modifier = Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-6).dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ) {
                            Text(
                                newItemsCount.toString(),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Очистить ленту?") },
        text = { Text("Все сохранённые события будут удалены. Новые решения продолжат появляться.") },
        confirmButton = {
            TextButton(onClick = {
                vm.clearFeed()
                confirmClear = false
                newItemsCount = 0
            }) { Text("Очистить") }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Отмена") } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatisticsPanel(
    state: StatisticsState,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onSourceSelected: (String) -> Unit,
    onSearchChanged: (String) -> Unit,
    onStudentSelected: (String) -> Unit
) {
    val uriHandler = LocalUriHandler.current
    val students = state.statistics?.students.orEmpty()
    val query = state.searchQuery.trim().lowercase(Locale.ROOT)
    val matches = remember(students, query) {
        if (query.isBlank()) emptyList() else students.filter {
            it.name.lowercase(Locale.ROOT).contains(query) || it.groupShort.lowercase(Locale.ROOT).contains(query)
        }.take(12)
    }
    val selected = students.firstOrNull { it.id == state.selectedUserId }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Параллель", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(state.sources.firstOrNull { it.url == state.selectedSourceUrl }?.label ?: "Выбор параллели", style = MaterialTheme.typography.titleMedium)
            }
            if (state.isLoading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            TextButton(onClick = onRefresh) { Text("Обновить") }
        }
        if (state.fromCache) Text("Кешированные данные — возможно, не самые свежие", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

        if (state.sources.isEmpty() && state.isLoading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Загружаю список параллелей…", style = MaterialTheme.typography.bodySmall)
        } else if (state.sources.isEmpty()) {
            Text("Нет доступных standings-источников. Проверь подключение к сети.", style = MaterialTheme.typography.bodySmall)
        } else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.sources.forEach { source ->
                    FilterChip(
                        selected = source.url == state.selectedSourceUrl,
                        onClick = { onSourceSelected(source.url) },
                        label = { Text(source.label, maxLines = 1) }
                    )
                }
            }
        }

        if (state.isLoading && state.statistics == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Загружаю standings выбранной параллели…", style = MaterialTheme.typography.bodySmall)
        }
        if (state.statistics != null) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchChanged,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Найти ученика по имени или фамилии") },
                placeholder = { Text("Например, Иванов") }
            )
            if (query.isNotBlank()) {
                if (matches.isEmpty()) Text("Ничего не найдено", style = MaterialTheme.typography.bodySmall)
                matches.forEach { student ->
                    TextButton(onClick = { onStudentSelected(student.id) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(student.name, style = MaterialTheme.typography.bodyMedium)
                            Text("#${student.overallRank} · ${student.groupShort} · score ${formatStatNumber(student.totalScore)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (selected == null) {
                Text(
                    if (state.selectedUserId == null) "Выбери ученика из результатов поиска, чтобы открыть его статистику."
                    else "Сохранённый ученик больше не найден в этой параллели. Выбери другого.",
                    style = MaterialTheme.typography.bodySmall
                )
                if (students.isEmpty()) Text("В standings нет участников.", style = MaterialTheme.typography.bodySmall)
            } else {
                Text(selected.name, style = MaterialTheme.typography.headlineSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatMetric("Место", "${selected.overallRank}/${students.size}", Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatMetric("Суммарный score", formatStatNumber(selected.totalScore), Modifier.weight(1f))
                    StatMetric("Штраф", formatStatNumber(selected.totalPenalty), Modifier.weight(1f))
                }
                Text("Контесты (${state.studentContests.size})", style = MaterialTheme.typography.titleLarge)
                if (state.studentContests.isEmpty()) Text("Для этого ученика пока нет данных по контестам.", style = MaterialTheme.typography.bodySmall)

                state.studentContests.forEach { contest ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(contest.title, style = MaterialTheme.typography.titleMedium)
                                    val contestId = contest.contestUrl.substringAfter("contest_id=", "").takeIf { it.isNotBlank() }
                                        ?: contest.id.takeIf { it.toLongOrNull()?.let { id -> id >= 10000 } == true }.orEmpty()
                                    if (contestId.isNotBlank()) Text("Contest ID: $contestId", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("${contest.solvedCount} из ${contest.problems.size}", style = MaterialTheme.typography.labelLarge)
                            }
                            LinearProgressIndicator(progress = { contest.progress }, modifier = Modifier.fillMaxWidth())
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                contest.problems.forEach { problem ->
                                    val tileColor = when (problem.status) {
                                        ProblemStatus.SOLVED -> MaterialTheme.colorScheme.primaryContainer
                                        ProblemStatus.ATTEMPTED -> MaterialTheme.colorScheme.tertiaryContainer
                                        ProblemStatus.NOT_ATTEMPTED -> MaterialTheme.colorScheme.surfaceVariant
                                    }
                                    val tileContent = when (problem.status) {
                                        ProblemStatus.SOLVED -> MaterialTheme.colorScheme.onPrimaryContainer
                                        ProblemStatus.ATTEMPTED -> MaterialTheme.colorScheme.onTertiaryContainer
                                        ProblemStatus.NOT_ATTEMPTED -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Surface(color = tileColor, contentColor = tileContent, shape = RoundedCornerShape(9.dp)) {
                                        Column(
                                            Modifier.widthIn(min = 58.dp).padding(horizontal = 9.dp, vertical = 7.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(1.dp)
                                        ) {
                                            Text(problem.label, style = MaterialTheme.typography.titleSmall)
                                            Text("(${problem.solvedCount})", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                            val recommendations = contest.recommendations
                            if (contest.problems.isNotEmpty() && recommendations.isEmpty()) {
                                Text("✓ Все задачи контеста решены", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                            } else if (recommendations.isNotEmpty()) {
                                Text("Следующая: ${recommendations[0].label}${recommendations[0].title.takeIf { it.isNotBlank() }?.let { " «$it»" }.orEmpty()} — решили ${recommendations[0].solvedCount} чел.", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                                recommendations.getOrNull(1)?.let { next ->
                                    Text("После неё: ${next.label}${next.title.takeIf { it.isNotBlank() }?.let { " «$it»" }.orEmpty()} (решили ${next.solvedCount} чел.)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            val contestId = contest.contestUrl.substringAfter("contest_id=", "").takeIf { it.isNotBlank() }
                                ?: contest.id.takeIf { it.toLongOrNull()?.let { id -> id >= 10000 } == true }.orEmpty()
                            val ejudgeUrl = contestId.takeIf { it.isNotBlank() }?.let {
                                "https://ejudge.old.algocode.ru/cgi-bin/new-client?contest_id=$it"
                            } ?: contest.contestUrl
                            if (ejudgeUrl.isNotBlank()) {
                                Button(onClick = { runCatching { uriHandler.openUri(ejudgeUrl) } }, modifier = Modifier.fillMaxWidth()) {
                                    Text("Перейти в контест →")
                                }
                            } else if (contest.standingsUrl.isNotBlank()) {
                                TextButton(onClick = { runCatching { uriHandler.openUri(contest.standingsUrl) } }) { Text("Открыть standings") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value, style = MaterialTheme.typography.titleMedium)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun formatStatNumber(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.getDefault(), "%.2f", value)

private fun formatTime(time: Long) = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(time))
