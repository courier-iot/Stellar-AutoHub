package com.stellar.autohub.ci

import com.stellar.autohub.AutoHubApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

data class StatusView(
    val status: HubStatus? = null,
    val waiting: List<WaitingBuild> = emptyList(),
    val checking: Boolean = false,
    /** Why the last try to read GitHub's status page failed. The older [status] stays. */
    val error: String? = null,
)

/** Keeps what the main screen and the status screen show, so both agree and nothing is asked twice. */
object StatusCenter {
    val view = MutableStateFlow(StatusView())
    private val lock = Mutex()
    @Volatile private var lastTry = 0L

    /**
     * [all] looks at the newest builds of your repos, not only at the ones AutoHub is waiting for.
     * Without [force], a look less than a minute ago is good enough.
     */
    suspend fun refresh(app: AutoHubApp, all: Boolean = false, force: Boolean = false) = lock.withLock {
        if (!force && System.currentTimeMillis() - lastTry < 55_000L) return@withLock
        lastTry = System.currentTimeMillis()
        view.value = view.value.copy(checking = true)
        try {
            var error: String? = null
            val status = try { read(app) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                error = e.message ?: "no answer"; view.value.status
            }
            view.value = view.value.copy(status = status, error = error)
            view.value = view.value.copy(waiting = waiting(app, all))
        } finally {
            view.value = view.value.copy(checking = false)
        }
    }

    /** The status page is public and isn't part of github.com, so your sign-in is never sent there. */
    private suspend fun read(app: AutoHubApp): HubStatus = withContext(Dispatchers.IO) {
        val http = app.api.http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
        fun page(url: String): String =
            http.newCall(Request.Builder().url(url).header("Accept", "application/json").header("User-Agent", "Stellar-AutoHub").build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("the status page answered ${r.code}")
                r.body?.string().orEmpty()
            }
        val summary = page(GitHubStatus.SUMMARY)
        val past = try { page(GitHubStatus.INCIDENTS) } catch (_: IOException) { null }
        GitHubStatus.parse(summary, past, System.currentTimeMillis())
    }

    private suspend fun waiting(app: AutoHubApp, all: Boolean): List<WaitingBuild> {
        if (!app.hasToken()) return emptyList()
        val data = app.store.data.value
        val newest = data.history.groupBy { it.repoId }.mapValues { (_, h) -> h.maxBy { it.time } }
        val repos = data.repos.sortedByDescending { newest[it.id]?.time ?: 0L }
        val found = mutableListOf<WaitingBuild>()
        for (repo in repos.take(if (all) 10 else 6)) {
            val last = newest[repo.id]
            val open = last != null && last.status in listOf("queued", "in_progress") && System.currentTimeMillis() - last.time < 3L * 24 * 3_600_000
            if (!all && !open) continue
            try {
                app.api.recentRuns(repo.owner, repo.name, repo.branch).take(5).forEach { r ->
                    GitHubStatus.waitingSince(r.status, r.run_started_at, r.created_at)?.let { found += WaitingBuild(repo.id, repo.name, r.id, it) }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* this repo just isn't counted */ }
        }
        return found.sortedBy { it.since }
    }
}
