package com.stellar.autohub.ci

import kotlinx.serialization.json.*
import java.time.Instant

/** One part of GitHub, such as Actions. [state] is operational, degraded_performance, partial_outage, major_outage or under_maintenance. */
data class StatusPart(val name: String, val state: String)

/** Something GitHub reported. [ended] is null while it's still going on. */
data class StatusEvent(
    val title: String,
    /** none | minor | major | critical | maintenance */
    val impact: String,
    val started: Long,
    val ended: Long?,
    val latest: String,
    val latestAt: Long,
    val link: String,
)

data class HubStatus(
    /** none | minor | major | critical | maintenance */
    val indicator: String,
    val words: String,
    val parts: List<StatusPart>,
    val open: List<StatusEvent>,
    val recent: List<StatusEvent>,
    val checkedAt: Long,
)

/** One of your own builds that no GitHub machine has picked up yet. */
data class WaitingBuild(val repoId: String, val repoName: String, val runId: Long, val since: Long)

enum class Light { GOOD, WATCH, BAD, UNKNOWN }

/**
 * Reads GitHub's public status page (githubstatus.com, a Statuspage site) and weighs it against your own builds.
 * The page can say that all is well while builds are stuck, so a long wait counts as a sign of its own.
 */
object GitHubStatus {
    const val PAGE = "https://www.githubstatus.com"
    const val SUMMARY = "$PAGE/api/v2/summary.json"
    const val INCIDENTS = "$PAGE/api/v2/incidents.json"

    /** A build normally starts within seconds. After this long, something is off. */
    const val LONG_WAIT = 10 * 60_000L

    /** What AutoHub needs comes first, in this order. */
    private val needed = listOf("Actions", "API Requests", "Git Operations")

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(summary: String, incidents: String?, now: Long): HubStatus {
        val root = json.parseToJsonElement(summary).jsonObject
        val status = root["status"] as? JsonObject ?: throw IllegalArgumentException("no status in the answer")
        val parts = root.objects("components")
            // The page has a line that only says "Visit www.githubstatus.com for more information".
            .filter { it.text("name").isNotBlank() && !it.text("name").startsWith("Visit ") && it["group"]?.jsonPrimitive?.booleanOrNull != true }
            .map { StatusPart(it.text("name"), it.text("status").ifBlank { "unknown" }) }
            .sortedBy { p -> needed.indexOf(p.name).let { if (it < 0) needed.size else it } }
        val open = root.objects("incidents").map(::event).filter { it.ended == null } +
            root.objects("scheduled_maintenances").filter { it.text("status") in listOf("in_progress", "verifying") }.map { event(it).copy(impact = "maintenance") }
        val recent = try {
            incidents?.let { json.parseToJsonElement(it).jsonObject.objects("incidents") }.orEmpty().map(::event)
                .filter { it.ended != null && now - it.started < 7L * 24 * 3_600_000 }
                .sortedByDescending { it.started }.take(8)
        } catch (_: Exception) { emptyList() }
        return HubStatus(
            indicator = status.text("indicator").ifBlank { "none" },
            words = status.text("description").ifBlank { "No description" },
            parts = parts, open = open.sortedByDescending { it.started }, recent = recent, checkedAt = now,
        )
    }

    private fun event(o: JsonObject): StatusEvent {
        val last = o.objects("incident_updates").maxByOrNull { time(it.text("display_at")) ?: time(it.text("created_at")) ?: 0L }
        val done = o.text("status") in listOf("resolved", "postmortem", "completed")
        val started = time(o.text("started_at")) ?: time(o.text("created_at")) ?: 0L
        return StatusEvent(
            title = o.text("name").ifBlank { "Incident" },
            impact = o.text("impact").ifBlank { "none" },
            started = started,
            ended = if (done) time(o.text("resolved_at")) ?: time(o.text("updated_at")) ?: started else null,
            latest = plain(last?.text("body").orEmpty()),
            latestAt = last?.let { time(it.text("display_at")) ?: time(it.text("created_at")) } ?: started,
            link = o.text("shortlink").takeIf { it.startsWith("https://") } ?: PAGE,
        )
    }

    private fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun time(s: String): Long? = try { if (s.isBlank()) null else java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli() } catch (_: Exception) { null }
    private fun plain(s: String) = s.replace(Regex("<br\\s*/?>"), "\n").replace(Regex("<[^>]+>"), "")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&").trim()

    /** When a run began to wait. A rerun counts from its new start, not from the first try. */
    fun waitingSince(status: String?, runStarted: String?, created: String?): Long? {
        if (status != "queued") return null
        return listOf(runStarted, created).firstNotNullOfOrNull { s -> try { s?.let { Instant.parse(it).toEpochMilli() } } catch (_: Exception) { null } }
    }

    fun stuck(waiting: List<WaitingBuild>, now: Long) = waiting.filter { now - it.since >= LONG_WAIT }

    fun light(status: HubStatus?, waiting: List<WaitingBuild>, now: Long): Light {
        val slow = stuck(waiting, now).isNotEmpty()
        if (status == null) return if (slow) Light.WATCH else Light.UNKNOWN
        val worst = status.parts.filter { it.name in needed }.map { it.state }
        return when {
            status.indicator in listOf("major", "critical") || "major_outage" in worst -> Light.BAD
            status.indicator != "none" || status.open.isNotEmpty() || slow || status.parts.any { it.state != "operational" } -> Light.WATCH
            else -> Light.GOOD
        }
    }

    /** The line for the button on the main screen. */
    fun headline(status: HubStatus?, waiting: List<WaitingBuild>, now: Long): String {
        val slow = stuck(waiting, now)
        return when {
            status != null && status.open.isNotEmpty() -> status.open.first().title
            status != null && status.indicator != "none" -> status.words
            slow.isNotEmpty() -> "Builds aren't starting"
            status == null -> "GitHub status"
            status.parts.any { it.state != "operational" } -> status.parts.first { it.state != "operational" }.let { "${it.name}: ${stateText(it.state)}" }
            else -> "GitHub is working"
        }
    }

    fun detail(status: HubStatus?, waiting: List<WaitingBuild>, now: Long): String {
        val slow = stuck(waiting, now).maxByOrNull { now - it.since }
        return when {
            slow != null -> "${slow.repoName} has waited ${span(now - slow.since)} for a GitHub machine"
            status == null -> "Tap to check"
            status.open.isNotEmpty() -> "Since ${span(now - status.open.first().started)}"
            else -> "All parts report normal"
        }
    }

    fun stateText(state: String) = when (state) {
        "operational" -> "Working"
        "degraded_performance" -> "Slow"
        "partial_outage" -> "Partly down"
        "major_outage" -> "Down"
        "under_maintenance" -> "Maintenance"
        else -> "Unknown"
    }

    /** "12 min", "3 h 5 min", "2 days" */
    fun span(ms: Long): String {
        val m = (ms / 60_000).coerceAtLeast(0)
        return when {
            m < 1 -> "under a minute"
            m < 60 -> "$m min"
            m < 48 * 60 -> if (m % 60 == 0L) "${m / 60} h" else "${m / 60} h ${m % 60} min"
            else -> "${m / 1440} days"
        }
    }
}
