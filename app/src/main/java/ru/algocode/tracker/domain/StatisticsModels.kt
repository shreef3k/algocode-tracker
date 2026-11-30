package ru.algocode.tracker.domain

data class ParallelSource(
    val url: String,
    val label: String,
    val metadataLabel: String? = null
)

data class StudentStanding(
    val id: String,
    val name: String,
    val group: String,
    val groupShort: String,
    val totalScore: Double,
    val totalPenalty: Double,
    val overallRank: Int,
    val groupRank: Int,
    val groupTotal: Int
)

enum class ProblemStatus { SOLVED, ATTEMPTED, NOT_ATTEMPTED }

data class ProblemStanding(
    val id: String,
    val label: String,
    val title: String,
    val score: Double,
    val penalty: Double,
    val status: ProblemStatus,
    val solvedCount: Int
)

data class ContestStanding(
    val id: String,
    val title: String,
    val date: String,
    val contestUrl: String,
    val standingsUrl: String,
    val totalScore: Double,
    val totalPenalty: Double,
    val problems: List<ProblemStanding>
) {
    val solvedCount: Int get() = problems.count { it.status == ProblemStatus.SOLVED }
    val progress: Float get() = if (problems.isEmpty()) 0f else solvedCount.toFloat() / problems.size
    val recommendations: List<ProblemStanding> get() = problems
        .filter { it.status != ProblemStatus.SOLVED }
        .sortedWith(compareByDescending<ProblemStanding> { it.solvedCount }.thenBy { it.label })
        .take(2)
}

data class StudentStatistics(
    val students: List<StudentStanding>,
    val contests: List<ContestStanding>
)

data class StatisticsState(
    val sources: List<ParallelSource> = emptyList(),
    val selectedSourceUrl: String? = null,
    val selectedUserId: String? = null,
    val searchQuery: String = "",
    val statistics: StudentStatistics? = null,
    val rawJson: kotlinx.serialization.json.JsonObject? = null,
    val studentContests: List<ContestStanding> = emptyList(),
    val isLoading: Boolean = false,
    val fromCache: Boolean = false,
    val error: String? = null,
    val lastUpdated: Long? = null
)
