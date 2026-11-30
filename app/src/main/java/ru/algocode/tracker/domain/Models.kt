package ru.algocode.tracker.domain

data class SolveEvent(
    val key: String,
    val student: String,
    val parallel: String,
    val contest: String,
    val problem: String,
    val verdict: String,
    val penalty: Int,
    val detectedAt: Long,
    val eventType: String = "SOLVE",
    val contestUrl: String? = null
)

data class TrackerState(
    val events: List<SolveEvent> = emptyList(),
    val selectedParallel: String = "Все",
    val intervalSeconds: Int = 30,
    val isPolling: Boolean = false,
    val lastUpdated: Long? = null,
    val status: String = "Ожидание запуска",
    val darkTheme: Boolean = false,
    val diagnostics: List<String> = emptyList()
)
