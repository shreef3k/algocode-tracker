package ru.algocode.tracker.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import ru.algocode.tracker.domain.*
import java.io.File
import java.security.MessageDigest
import java.util.Locale

class StatisticsRepository(context: Context, private val sourcesRepository: SourcesRepository, private val client: StandingsClient) {
    private val cacheDir = File(context.filesDir, "statistics_cache").apply { mkdirs() }

    data class SourcesResult(val sources: List<ParallelSource>, val fromCache: Boolean, val error: String?)
    data class LoadResult(val source: ParallelSource, val statistics: StudentStatistics, val rawJson: JsonObject, val fromCache: Boolean, val error: String?)

    suspend fun getParallelSources(): SourcesResult {
        val result = sourcesRepository.getSources()
        return SourcesResult(toParallelSources(result), result.fromCache, result.error)
    }

    fun toParallelSources(result: SourcesRepository.SourceList): List<ParallelSource> = result.urls.map { url ->
        val manifestLabel = result.labels[url]?.takeIf(String::isNotBlank)
        ParallelSource(url, manifestLabel ?: labelFromUrl(url), manifestLabel)
    }

    suspend fun load(source: ParallelSource): LoadResult = withContext(Dispatchers.IO) {
        try {
            val json = client.fetch(source.url)
            val parsed = parseStandings(json, source.url)
            writeCache(source.url, json)
            val metadata = metadataLabel(json)
            val finalSource = if (!source.metadataLabel.isNullOrBlank()) source
                else if (!metadata.isNullOrBlank()) source.copy(label = metadata, metadataLabel = metadata)
                else source
            LoadResult(finalSource, parsed, json, false, null)
        } catch (e: Exception) {
            val cached = readCache(source.url)
            if (cached != null) {
                val parsed = parseStandings(cached, source.url)
                val metadata = metadataLabel(cached)
                val finalSource = if (!source.metadataLabel.isNullOrBlank()) source
                    else if (!metadata.isNullOrBlank()) source.copy(label = metadata, metadataLabel = metadata)
                    else source
                LoadResult(finalSource, parsed, cached, true, "Не удалось обновить данные: ${e.message ?: e::class.simpleName}")
            } else throw e
        }
    }

    private fun parseStandings(root: JsonObject, standingsUrl: String): StudentStatistics {
        val usersArray = root["users"]?.jsonArray ?: error("В standings JSON отсутствует массив users")
        val contestsArray = root["contests"]?.jsonArray ?: error("В standings JSON отсутствует массив contests")
        val users = usersArray.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            RawUser(
                id = id,
                name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Ученик $id" },
                group = obj["group"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                groupShort = (obj["group_short"] ?: obj["groupShort"] ?: obj["parallel"] ?: obj["grade"])
                    ?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "?" }
            )
        }
        if (users.isEmpty()) error("В standings JSON нет корректных записей в users")

        val contests = contestsArray.mapIndexedNotNull { index, el ->
            val contest = el as? JsonObject ?: return@mapIndexedNotNull null
            val problems = contest["problems"]?.jsonArray.orEmpty()
            val resultRows = contest["users"] as? JsonObject ?: JsonObject(emptyMap())
            val solvedCounts = IntArray(problems.size)
            val perUser = mutableMapOf<String, List<JsonObject>>()
            resultRows.forEach { (uid, rowsEl) ->
                val rows = (rowsEl as? JsonArray).orEmpty().map { it as? JsonObject ?: JsonObject(emptyMap()) }
                perUser[uid] = rows
                problems.indices.forEach { pIndex ->
                    val score = rows.getOrNull(pIndex)?.number("score") ?: 0.0
                    if (score > 0.0) solvedCounts[pIndex]++
                }
            }
            RawContest(
                id = contest["id"]?.jsonPrimitive?.contentOrNull ?: "contest-$index",
                ejudgeId = (contest["ejudge_id"] ?: contest["contest_id"])?.jsonPrimitive?.contentOrNull,
                title = contest["title"]?.jsonPrimitive?.contentOrNull ?: "Контест ${index + 1}",
                date = contest["date"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                problems = problems.mapIndexed { pIndex, pEl ->
                    val p = pEl as? JsonObject ?: JsonObject(emptyMap())
                    RawProblem(
                        id = p["id"]?.jsonPrimitive?.contentOrNull ?: pIndex.toString(),
                        short = p["short"]?.jsonPrimitive?.contentOrNull ?: ('A'.code + pIndex).toChar().toString(),
                        long = p["long"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        solvedCount = solvedCounts.getOrElse(pIndex) { 0 }
                    )
                },
                results = perUser
            )
        }

        val totals = users.associate { user ->
            var score = 0.0
            var penalty = 0.0
            contests.forEach { contest ->
                val rows = contest.results[user.id].orEmpty()
                contest.problems.indices.forEach { index ->
                    val row = rows.getOrNull(index)
                    if (row != null) {
                        val problemScore = row.number("score") ?: 0.0
                        score += problemScore
                        // This matches the historical HTML implementation: penalty is accumulated only for non-zero score.
                        if (problemScore != 0.0) penalty += row.number("penalty") ?: 0.0
                    }
                }
            }
            user.id to (score to penalty)
        }
        val sorted = users.sortedWith(
            compareByDescending<RawUser> { totals[it.id]?.first ?: 0.0 }
                .thenBy { totals[it.id]?.second ?: 0.0 }
                .thenBy { it.name.lowercase(Locale.ROOT) }
        )
        val groupMembers = sorted.groupBy { it.groupShort }
        val rankById = sorted.mapIndexed { i, user -> user.id to (i + 1) }.toMap()
        val groupRankById = mutableMapOf<String, Pair<Int, Int>>()
        groupMembers.values.forEach { members ->
            members.forEachIndexed { i, user -> groupRankById[user.id] = (i + 1) to members.size }
        }
        val students = sorted.map { user ->
            val groupRank = groupRankById[user.id] ?: (0 to 0)
            StudentStanding(
                user.id, user.name, user.group, user.groupShort,
                totals[user.id]?.first ?: 0.0, totals[user.id]?.second ?: 0.0,
                rankById[user.id] ?: 0, groupRank.first, groupRank.second
            )
        }

        return StudentStatistics(students, emptyList())
    }

    fun buildStudentContests(root: JsonObject, sourceUrl: String, studentId: String): List<ContestStanding> {
        val contests = root["contests"]?.jsonArray.orEmpty()
        return contests.mapIndexedNotNull { cIndex, el ->
            val c = el as? JsonObject ?: return@mapIndexedNotNull null
            val problems = c["problems"]?.jsonArray.orEmpty()
            val myRows = ((c["users"] as? JsonObject)?.get(studentId) as? JsonArray).orEmpty()
            val mapped = problems.mapIndexed { pIndex, problemEl ->
                val p = problemEl as? JsonObject ?: JsonObject(emptyMap())
                val row = myRows.getOrNull(pIndex) as? JsonObject ?: JsonObject(emptyMap())
                val score = row.number("score") ?: 0.0
                val penalty = row.number("penalty") ?: 0.0
                val verdict = row["verdict"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val status = when {
                    score > 0.0 -> ProblemStatus.SOLVED
                    penalty > 0.0 || verdict in setOf("RJ", "IG", "PR", "AC", "SM", "SV", "DQ") -> ProblemStatus.ATTEMPTED
                    else -> ProblemStatus.NOT_ATTEMPTED
                }
                val allUsers = c["users"] as? JsonObject ?: JsonObject(emptyMap())
                val solvedCount = allUsers.values.count { rowsEl ->
                    val rows = (rowsEl as? JsonArray).orEmpty()
                    (rows.getOrNull(pIndex) as? JsonObject)?.number("score")?.let { it > 0.0 } == true
                }
                ProblemStanding(
                    id = p["id"]?.jsonPrimitive?.contentOrNull ?: pIndex.toString(),
                    label = p["short"]?.jsonPrimitive?.contentOrNull ?: ('A'.code + pIndex).toChar().toString(),
                    title = p["long"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    score = score, penalty = penalty, status = status, solvedCount = solvedCount
                )
            }
            val explicitId = (c["ejudge_id"] ?: c["contest_id"])?.jsonPrimitive?.contentOrNull
            val internalId = c["id"]?.jsonPrimitive?.contentOrNull
            val validId = explicitId?.takeIf { it.toLongOrNull() != null }
                ?: internalId?.takeIf { it.toLongOrNull()?.let { n -> n >= 10000 } == true }
            val url = validId?.let { "https://ejudge.old.algocode.ru/cgi-bin/new-client?contest_id=$it" }.orEmpty()
            ContestStanding(
                id = internalId ?: "contest-$cIndex",
                title = c["title"]?.jsonPrimitive?.contentOrNull ?: "Контест ${cIndex + 1}",
                date = c["date"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                contestUrl = url,
                standingsUrl = sourceUrl,
                totalScore = mapped.sumOf { it.score },
                totalPenalty = mapped.filter { it.score != 0.0 }.sumOf { it.penalty },
                problems = mapped
            )
        }
    }

    private data class RawUser(val id: String, val name: String, val group: String, val groupShort: String)
    private data class RawProblem(val id: String, val short: String, val long: String, val solvedCount: Int)
    private data class RawContest(
        val id: String, val ejudgeId: String?, val title: String, val date: String,
        val problems: List<RawProblem>, val results: Map<String, List<JsonObject>>
    )

    private fun metadataLabel(root: JsonObject): String? {
        listOf("parallelName", "parallel_name", "parallel", "label", "grade").forEach { key ->
            root[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let { return cleanLabel(it) }
        }
        val users = root["users"]?.jsonArray.orEmpty().mapNotNull { el ->
            val u = el as? JsonObject ?: return@mapNotNull null
            (u["group"] ?: u["parallel"] ?: u["grade"] ?: u["class"])?.jsonPrimitive?.contentOrNull
                ?.takeIf(String::isNotBlank)?.let(::cleanLabel)
        }.distinct()
        if (users.size == 1) return users.first()
        val shorts = root["users"]?.jsonArray.orEmpty().mapNotNull { el ->
            (el as? JsonObject)?.get("group_short")?.jsonPrimitive?.contentOrNull
        }.distinct()
        return shorts.singleOrNull()?.takeIf(String::isNotBlank)
    }

    private fun cleanLabel(value: String): String = value.trim().replace(Regex("\\s+20\\d{2}$"), "").trim()

    private fun labelFromUrl(url: String): String {
        val path = url.trimEnd('/').substringAfterLast('/').substringBefore('?')
        val match = Regex("^([a-z]+)(?:_(?:fall|spring|summer|winter)_?\\d{4})?(?:_([a-z]+))?$", RegexOption.IGNORE_CASE).matchEntire(path)
        if (match != null) {
            val prefix = match.groupValues[1].lowercase(Locale.ROOT)
            val suffix = match.groupValues.getOrNull(2).orEmpty().lowercase(Locale.ROOT)
            var label = when {
                prefix.endsWith("p") && prefix.length > 1 -> prefix.dropLast(1).uppercase(Locale.ROOT) + "'"
                else -> prefix.uppercase(Locale.ROOT)
            }
            if (suffix == "sam") label += " сам."
            else if (suffix.isNotBlank()) label += " ${suffix.replaceFirstChar { it.uppercase() }}"
            return label
        }
        return path.substringBefore('_').ifBlank { "Источник" }.uppercase(Locale.ROOT)
    }

    private fun JsonObject.number(key: String): Double? = this[key]?.jsonPrimitive?.let { primitive ->
        primitive.doubleOrNull ?: primitive.contentOrNull?.replace(',', '.')?.toDoubleOrNull()
    }

    private fun cacheFile(url: String) = File(cacheDir, sha256(url) + ".json")
    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun writeCache(url: String, json: JsonObject) { runCatching { cacheFile(url).writeText(json.toString()) } }
    private fun readCache(url: String): JsonObject? = runCatching { Json.parseToJsonElement(cacheFile(url).readText()).jsonObject }.getOrNull()
}
