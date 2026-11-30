package app.clairix

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.clairix.analysis.LoraWanFollow
import app.clairix.comms.lora.HeardFrame
import app.clairix.comms.lora.LoraStatus
import app.clairix.comms.lora.LoraSweepProto
import app.clairix.comms.lora.SweepStatus
import app.clairix.comms.mesh.Mesh
import app.clairix.ui.components.ChoiceChips
import app.clairix.ui.components.ClairixCard
import app.clairix.ui.components.KeyValueRow
import app.clairix.ui.components.ListGroup
import app.clairix.ui.components.ListRow
import app.clairix.ui.components.Notice
import app.clairix.ui.components.PrimaryButton
import app.clairix.ui.components.SecondaryButton
import app.clairix.ui.components.StatusPill
import app.clairix.ui.components.Tone
import app.clairix.ui.theme.ClairixTheme
import java.util.Locale

// The Offline mesh page's tracker sweep: a paired radio running the Clairix
// firmware listens on LoRaWAN uplink channels for a while (LoraSweep,
// docs/LORA-SWEEP.md). Shown in the suite only, beside the other tracker tools.

/** Sweep lengths offered, in minutes. */
private val SWEEP_MINUTES = listOf(2, 5, 10, 30)

private const val DEVICES_SHOWN = 30
private const val FRAMES_SHOWN = 10

@Composable
internal fun LoraSweepCard(lora: LoraStatus) {
    val sweep by Mesh.sweepStatus.collectAsStateWithLifecycle()
    var minutes by rememberSaveable { mutableIntStateOf(5) }
    val ready = lora.state == LoraStatus.State.READY && lora.nodeNum != 0

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Notice(Tone.Info, title = stringResource(R.string.sweep_what_title), text = stringResource(R.string.sweep_what_text))
        Notice(Tone.Caution, title = stringResource(R.string.sweep_firmware_title), text = stringResource(R.string.sweep_firmware_text))
        ClairixCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sweep_title), style = MaterialTheme.typography.titleMedium, color = ClairixTheme.colors.text)
                if (!sweep.active) {
                    Text(stringResource(R.string.sweep_duration), style = MaterialTheme.typography.bodyMedium, color = ClairixTheme.colors.textMuted)
                    ChoiceChips(SWEEP_MINUTES, minutes, label = { stringResource(R.string.sweep_minutes, it) }, onSelect = { minutes = it })
                    PrimaryButton(stringResource(R.string.sweep_start), onClick = { Mesh.startSweep(minutes * 60) }, enabled = ready)
                    if (!ready) Text(stringResource(R.string.sweep_needs_radio), style = MaterialTheme.typography.bodyMedium, color = ClairixTheme.colors.textMuted)
                } else {
                    SecondaryButton(stringResource(R.string.sweep_stop), onClick = { Mesh.stopSweep() })
                }
                SweepFigures(sweep)
            }
        }
        if (sweep.sweepsRun > 0 && !sweep.hadPosition) {
            Notice(Tone.Caution, text = stringResource(R.string.sweep_needs_position))
        }
        SweepDevices(sweep.devices)
        SweepFrames(sweep.recent)
        Notice(Tone.Info, title = stringResource(R.string.sweep_honest_title), text = stringResource(R.string.sweep_honest_text))
    }
}

@Composable
private fun SweepFigures(s: SweepStatus) {
    val phaseText = phaseText(s)
    KeyValueRow(stringResource(R.string.sweep_state), phaseText, mono = false)
    if (s.planCount > 0) KeyValueRow(stringResource(R.string.sweep_slots), "${s.planCount}")
    if (s.sweepsRun > 0 || s.frames > 0) {
        KeyValueRow(stringResource(R.string.sweep_sweeps_run), "${s.sweepsRun}")
        KeyValueRow(stringResource(R.string.sweep_frames), stringResource(R.string.sweep_frames_value, s.frames, s.badCrc, s.notLoraWan))
    }
}

@Composable
private fun phaseText(s: SweepStatus): String = when (s.phase) {
    SweepStatus.Phase.IDLE -> stringResource(R.string.sweep_idle)
    SweepStatus.Phase.REQUESTED -> stringResource(R.string.sweep_requested)
    SweepStatus.Phase.SWEEPING -> stringResource(R.string.sweep_sweeping, s.secondsLeft)
    SweepStatus.Phase.FINISHED -> stringResource(R.string.sweep_finished)
    SweepStatus.Phase.STOPPED -> stringResource(R.string.sweep_stopped)
    SweepStatus.Phase.REFUSED -> stringResource(R.string.sweep_refused, reasonText(s.reason))
    SweepStatus.Phase.NO_ANSWER -> stringResource(R.string.sweep_no_answer)
    SweepStatus.Phase.LOST -> stringResource(R.string.sweep_lost)
}

@Composable
private fun reasonText(r: LoraSweepProto.Reason?): String = when (r) {
    LoraSweepProto.Reason.REGION_NOT_SUPPORTED -> stringResource(R.string.sweep_reason_region)
    LoraSweepProto.Reason.RADIO_BUSY -> stringResource(R.string.sweep_reason_busy)
    LoraSweepProto.Reason.BAD_REQUEST -> stringResource(R.string.sweep_reason_bad)
    else -> stringResource(R.string.sweep_reason_other)
}

@Composable
private fun SweepDevices(devices: List<LoraWanFollow.Device>) {
    ClairixCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.sweep_devices), style = MaterialTheme.typography.titleMedium, color = ClairixTheme.colors.text)
            if (devices.isEmpty()) {
                Text(stringResource(R.string.sweep_no_devices), style = MaterialTheme.typography.bodyMedium, color = ClairixTheme.colors.textMuted)
            }
        }
    }
    if (devices.isNotEmpty()) ListGroup {
        for (d in devices.take(DEVICES_SHOWN)) {
            val (label, tone) = verdictOf(d.verdict)
            val notes = listOfNotNull(
                d.network,
                if (d.experimentalNetwork) stringResource(R.string.sweep_experimental_net) else null,
                if (d.restarts > 0) stringResource(R.string.sweep_counter_broke, d.restarts) else null,
            )
            ListRow(
                title = "${d.label} · ${d.lastType.label}",
                subtitle = stringResource(R.string.sweep_device_detail, notes.joinToString(" · ").ifEmpty { d.kind.name }, d.sightings, d.sweeps, d.bestRssi, d.spanM.toInt()),
                trailing = { StatusPill(label, tone) },
            )
        }
    }
}

@Composable
private fun verdictOf(v: LoraWanFollow.Verdict): Pair<String, Tone> = when (v) {
    LoraWanFollow.Verdict.CANDIDATE -> stringResource(R.string.sweep_verdict_candidate) to Tone.Danger
    LoraWanFollow.Verdict.ONE_PLACE -> stringResource(R.string.sweep_verdict_one_place) to Tone.Neutral
    LoraWanFollow.Verdict.WATCHING -> stringResource(R.string.sweep_verdict_watching) to Tone.Caution
    LoraWanFollow.Verdict.ONCE -> stringResource(R.string.sweep_verdict_once) to Tone.Neutral
}

@Composable
private fun SweepFrames(frames: List<HeardFrame>) {
    if (frames.isEmpty()) return
    ClairixCard {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.sweep_recent), style = MaterialTheme.typography.titleMedium, color = ClairixTheme.colors.text)
            for (f in frames.take(FRAMES_SHOWN)) {
                val what = when {
                    !f.crcOk -> stringResource(R.string.sweep_bad_crc)
                    f.summary == null -> stringResource(R.string.sweep_not_lorawan)
                    else -> f.summary
                }
                val where = String.format(Locale.US, "%.1f MHz SF%d %d kHz · %d dBm · SNR %.1f", f.freqHz / 1e6, f.sf, f.bwKhz, f.rssiDbm, f.snrDb)
                KeyValueRow(where, what)
            }
        }
    }
}
