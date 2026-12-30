package com.stellar.autohub.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.stellar.autohub.AutoHubApp
import com.stellar.autohub.ci.GitHubStatus
import com.stellar.autohub.ci.Light
import com.stellar.autohub.ci.StatusCenter
import com.stellar.autohub.ci.StatusEvent
import com.stellar.autohub.ui.theme.Stellar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun lightColor(light: Light): Color = when (light) {
    Light.GOOD -> Stellar.Green
    Light.WATCH -> Stellar.Amber
    Light.BAD -> Stellar.Red
    Light.UNKNOWN -> Stellar.Dim
}

private fun stateColor(state: String): Color = when (state) {
    "operational" -> Stellar.Green
    "major_outage" -> Stellar.Red
    "degraded_performance", "partial_outage", "under_maintenance" -> Stellar.Amber
    else -> Stellar.Dim
}

private fun impactColor(impact: String): Color = when (impact) {
    "major", "critical" -> Stellar.Red
    "none" -> Stellar.Dim
    else -> Stellar.Amber
}

@Composable
private fun Dot(color: Color, size: Int = 12) = Box(Modifier.size(size.dp).background(color, CircleShape))

/** Looks again every [everyMs] while this screen is in front, and never in the background. */
@Composable
private fun KeepLooking(all: Boolean, everyMs: Long) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                StatusCenter.refresh(AutoHubApp.instance, all = all, force = all)
                delay(everyMs)
            }
        }
    }
}

/** The button on the main screen. */
@Composable
fun StatusButton(onClick: () -> Unit) {
    val v by StatusCenter.view.collectAsState()
    KeepLooking(all = false, everyMs = 120_000L)
    val now = System.currentTimeMillis()
    val color = lightColor(GitHubStatus.light(v.status, v.waiting, now))
    Panel(Modifier.clickable(onClick = onClick), accent = color) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(color)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(GitHubStatus.headline(v.status, v.waiting, now), style = MaterialTheme.typography.titleMedium, maxLines = 2)
                Text(
                    if (v.status == null && v.checking) "Checking…"
                    else if (v.status == null && v.error != null) "The status page can't be reached"
                    else GitHubStatus.detail(v.status, v.waiting, now),
                    color = Stellar.Dim, style = MaterialTheme.typography.bodySmall,
                )
            }
            Text("›", color = Stellar.Dim, style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
fun StatusScreen(onBack: () -> Unit, openRun: (String, Long) -> Unit) {
    val app = AutoHubApp.instance
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val v by StatusCenter.view.collectAsState()
    KeepLooking(all = true, everyMs = 60_000L)
    val now = System.currentTimeMillis()
    val light = GitHubStatus.light(v.status, v.waiting, now)

    Screen(
        title = "GitHub status",
        onBack = onBack,
        actions = {
            IconButton(enabled = !v.checking, onClick = { scope.launch { StatusCenter.refresh(app, all = true, force = true) } }) {
                Icon(Icons.Default.Refresh, "Check again")
            }
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val s = v.status
            Panel(accent = lightColor(light)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(lightColor(light), 16)
                    Spacer(Modifier.width(12.dp))
                    Text(GitHubStatus.headline(s, v.waiting, now), style = MaterialTheme.typography.headlineSmall)
                }
                Spacer(Modifier.height(6.dp))
                if (s != null) Text("GitHub says: ${s.words}. Checked ${ago(s.checkedAt)}.", color = Stellar.Dim)
                else if (v.error == null) Text("Asking GitHub…", color = Stellar.Dim)
            }
            v.error?.let { InfoBox("The status page can't be reached: $it" + if (s != null) ". What you see is from ${ago(s.checkedAt)}." else "") }

            if (v.waiting.isNotEmpty()) {
                val stuck = GitHubStatus.stuck(v.waiting, now)
                Panel(accent = if (stuck.isEmpty()) Stellar.Cyan else Stellar.Amber) {
                    Label("Your builds that wait", if (stuck.isEmpty()) Stellar.Cyan else Stellar.Amber)
                    v.waiting.forEach { w ->
                        Row(Modifier.fillMaxWidth().clickable { openRun(w.repoId, w.runId) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(w.repoName, Modifier.weight(1f))
                            Text(GitHubStatus.span(now - w.since), color = if (w in stuck) Stellar.Amber else Stellar.Dim)
                        }
                    }
                    if (stuck.isNotEmpty()) Text(
                        "Builds normally start within seconds. GitHub's page can still say that all is well when this happens. " +
                            "Leave one run waiting, and cancel older ones that are stuck.",
                        color = Stellar.Dim, style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            s?.open?.forEach { EventPanel("Happening now", it, now) { url -> ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }

            if (s != null && s.parts.isNotEmpty()) Panel {
                Label("Parts of GitHub")
                s.parts.forEach { p ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Dot(stateColor(p.state), 9)
                        Spacer(Modifier.width(10.dp))
                        Text(p.name, Modifier.weight(1f))
                        Text(GitHubStatus.stateText(p.state), color = stateColor(p.state), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("Actions builds your apps. API Requests and Git Operations are what uploads need.", color = Stellar.Dim, style = MaterialTheme.typography.bodySmall)
            }

            if (s != null) {
                if (s.recent.isEmpty()) Text("No other trouble reported in the last 7 days.", color = Stellar.Dim)
                else {
                    Label("Last 7 days")
                    s.recent.forEach { EventPanel(null, it, now) { url -> ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
                }
            }
            OutlinedButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GitHubStatus.PAGE))) }, modifier = Modifier.fillMaxWidth()) {
                Text("Open githubstatus.com")
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun EventPanel(label: String?, e: StatusEvent, now: Long, open: (String) -> Unit) {
    val color = impactColor(e.impact)
    Panel(Modifier.clickable { open(e.link) }, accent = if (e.ended == null) color else Stellar.Line) {
        if (label != null) Label(label, color)
        Text(e.title, style = MaterialTheme.typography.titleMedium)
        Text(
            if (e.ended == null) "Started ${ago(e.started)}" else "${ago(e.started)} · lasted ${GitHubStatus.span(e.ended - e.started)}",
            color = Stellar.Dim, style = MaterialTheme.typography.bodySmall,
        )
        if (e.latest.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(e.latest, maxLines = if (e.ended == null) 12 else 3)
            if (e.ended == null) Text("Updated ${ago(e.latestAt)}", color = Stellar.Dim, style = MaterialTheme.typography.bodySmall)
        }
    }
}
