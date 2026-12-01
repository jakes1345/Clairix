package app.clairix

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.clairix.analysis.FaradayJudge
import app.clairix.analysis.FaradayJudge.Verdict
import app.clairix.analysis.FaradayRecorder
import app.clairix.ui.components.ClairixCard
import app.clairix.ui.components.Notice
import app.clairix.ui.components.PrimaryButton
import app.clairix.ui.components.SecondaryButton
import app.clairix.ui.components.SectionHeader
import app.clairix.ui.components.StatusPill
import app.clairix.ui.components.Tone
import app.clairix.ui.theme.ClairixTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Comms menu → "Test a Faraday bag": the phone measures what still reaches it sealed in the
 * bag ([FaradayRecorder]) and says, radio by radio, whether the bag blocked it ([FaradayJudge]).
 * The full edition only: the comms edition holds neither the Bluetooth scan nor the location
 * access the readings need. The screen stays on while it runs, since Android stops a Bluetooth
 * scan with no filter when it goes off. Nothing about a test is kept.
 */
@Composable
internal fun FaradayTestPage(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var step by remember { mutableStateOf<FaradayRecorder.Step?>(null) }
    var stepEndsAt by remember { mutableLongStateOf(0L) }
    var startedWall by remember { mutableLongStateOf(0L) }
    var outcome by remember { mutableStateOf<FaradayRecorder.Outcome?>(null) }
    val running = job?.isActive == true && step != FaradayRecorder.Step.DONE
    val now = rememberToolTick(250L)

    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }

    fun start() {
        job?.cancel()
        outcome = null
        startedWall = System.currentTimeMillis()
        job = scope.launch {
            val recorder = FaradayRecorder(context)
            outcome = runCatching {
                recorder.record { s, endsAt ->
                    step = s
                    stepEndsAt = endsAt
                }
            }.getOrNull()
            step = null
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        step = null
    }

    ToolPageList(title = stringResource(R.string.faraday_title), onBack = onBack) {
        item(key = "§intro") {
            Text(stringResource(R.string.faraday_intro), style = MaterialTheme.typography.bodyMedium, color = ClairixTheme.colors.textSubtle)
        }
        if (!running && outcome == null) {
            item(key = "§how") {
                ClairixCard {
                    Text(stringResource(R.string.faraday_how_title), style = MaterialTheme.typography.titleSmall, color = ClairixTheme.colors.text)
                    Text(stringResource(R.string.faraday_how), style = MaterialTheme.typography.bodyMedium, color = ClairixTheme.colors.textSubtle)
                }
            }
        }
        item(key = "§control") {
            ClairixCard {
                val elapsed = (now - startedWall).coerceAtLeast(0L)
                val left = ((stepEndsAt - elapsed) / 1000L).coerceAtLeast(0L)
                Text(
                    when (step) {
                        FaradayRecorder.Step.BASELINE -> stringResource(R.string.faraday_step_baseline, left)
                        FaradayRecorder.Step.SEAL -> stringResource(R.string.faraday_step_seal, left)
                        FaradayRecorder.Step.SEALED -> stringResource(R.string.faraday_step_sealed, left)
                        FaradayRecorder.Step.DONE, null -> if (outcome == null) stringResource(R.string.scan_ready) else stringResource(R.string.faraday_step_done)
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = ClairixTheme.colors.text
                )
                if (running) {
                    LinearProgressIndicator(
                        progress = { (elapsed.toFloat() / FaradayRecorder.END_MS).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = ClairixTheme.colors.accent,
                        trackColor = ClairixTheme.colors.border
                    )
                    SecondaryButton(stringResource(R.string.comms_stop), onClick = { stop() }, tone = Tone.Danger, modifier = Modifier.fillMaxWidth())
                } else {
                    PrimaryButton(
                        if (outcome == null) stringResource(R.string.faraday_start) else stringResource(R.string.faraday_again),
                        onClick = { start() },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        outcome?.let { o -> faradayResultItems(o) }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.faradayResultItems(o: FaradayRecorder.Outcome) {
    val results = FaradayJudge.judgeAll(o.readings, o.timing)
    val overall = FaradayJudge.overall(results)
    item(key = "§verdict") {
        Notice(
            when (overall) {
                FaradayJudge.Overall.ALL_BLOCKED -> Tone.Safe
                FaradayJudge.Overall.LEAKS -> Tone.Danger
                FaradayJudge.Overall.WEAKENED -> Tone.Caution
                FaradayJudge.Overall.NOTHING_TESTED -> Tone.Neutral
            },
            when (overall) {
                FaradayJudge.Overall.ALL_BLOCKED -> "Nothing the phone tested reached it inside the bag, here, from these towers and networks."
                FaradayJudge.Overall.LEAKS -> "Signals reached the phone inside the bag almost as strong as outside it. As it is, this bag does little."
                FaradayJudge.Overall.WEAKENED -> "Signals still reached the phone inside the bag. A stronger or nearer transmitter would be heard better."
                FaradayJudge.Overall.NOTHING_TESTED -> "The phone heard nothing before the bag that it could compare with. See each radio below for why."
            },
            title = FaradayJudge.headline(results)
        )
    }
    item(key = "§radios") {
        SectionHeader("Radio by radio")
    }
    for (r in results) {
        item(key = "radio_${r.radio.name}") {
            ClairixCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.radio.label, style = MaterialTheme.typography.titleSmall, color = ClairixTheme.colors.text, modifier = Modifier.weight(1f))
                    StatusPill(
                        when (r.verdict) {
                            Verdict.BLOCKED -> "Blocked"
                            Verdict.WEAKENED -> "Weakened"
                            Verdict.LEAKS -> "Gets through"
                            Verdict.NOT_TESTED -> "Not tested"
                        },
                        when (r.verdict) {
                            Verdict.BLOCKED -> Tone.Safe
                            Verdict.WEAKENED -> Tone.Caution
                            Verdict.LEAKS -> Tone.Danger
                            Verdict.NOT_TESTED -> Tone.Neutral
                        }
                    )
                }
                val why = o.unavailable[r.radio]
                Text(
                    if (why != null && r.verdict == Verdict.NOT_TESTED) "Not tested: $why" else FaradayJudge.line(r),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ClairixTheme.colors.textSubtle
                )
            }
        }
    }
    FaradayJudge.wasDark(o.light)?.let { dark ->
        if (!dark) {
            item(key = "§light") {
                Notice(
                    Tone.Caution,
                    "The light sensor still saw light while the phone was meant to be sealed in. If the bag was not " +
                        "closed, or the phone went in late, run the test again: an open seam is where most bags fail.",
                    title = "Was the bag closed?"
                )
            }
        }
    }
    item(key = "§limits") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionHeader("What this does not show")
            Text(
                "It measures this bag, at this spot, against the towers, networks and devices around you now. Next to a " +
                    "tower, or a fake one, signals are far stronger, and a bag that blocked these may let some through. " +
                    "NFC and the phone's ultra-wideband radio are not tested. A bag weakens a signal about the same in both " +
                    "directions, so what kept these out keeps the phone's own signals in by about as much; but a phone in a " +
                    "bag that blocks the network keeps trying to reach it, and a bag does not undo what the phone sent " +
                    "before it went in. Folds and seams wear: test the bag again from time to time.",
                style = MaterialTheme.typography.bodySmall,
                color = ClairixTheme.colors.textSubtle
            )
        }
    }
}
