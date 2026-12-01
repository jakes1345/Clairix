package app.clairix

import android.app.KeyguardManager
import android.content.Context
import androidx.biometric.BiometricManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.clairix.comms.CommsRepository
import app.clairix.security.AppLock
import app.clairix.security.BorderChecklist
import app.clairix.security.BorderChecklist.State
import app.clairix.security.DiscreetMode
import app.clairix.security.UnlockLedger
import app.clairix.ui.components.ClairixCard
import app.clairix.ui.components.Notice
import app.clairix.ui.components.SectionHeader
import app.clairix.ui.components.StatusPill
import app.clairix.ui.components.Tone
import app.clairix.ui.theme.ClairixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What Clairix can read for [BorderChecklist]: its own lock, discreet mode, the
 * recovery file's date, and the phone's screen lock and enrolled biometrics. Each
 * read is best-effort; one that fails reads as the less safe answer, so the row
 * asks for a look and never says "set" on a guess.
 */
internal fun readBorderPhone(context: Context): BorderChecklist.Phone {
    val app = context.applicationContext
    val full = BuildConfig.FULL_ACCESS
    return BorderChecklist.Phone(
        appPasscode = runCatching { AppLock.isEnabled(app) }.getOrDefault(false),
        appBiometric = runCatching { AppLock.isBiometricEnabled(app) }.getOrDefault(true),
        duressCode = runCatching { AppLock.hasDuress(app) }.getOrDefault(false),
        wipeAfter = runCatching { AppLock.wipeAfter(app) }.getOrDefault(0),
        discreet = runCatching { DiscreetMode.on(app) }.getOrDefault(false),
        disguiseAllowed = DiscreetMode.disguiseAllowed,
        screenLock = runCatching { app.getSystemService(KeyguardManager::class.java)?.isDeviceSecure }.getOrNull() ?: false,
        phoneBiometrics = runCatching {
            when (BiometricManager.from(app).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)) {
                BiometricManager.BIOMETRIC_SUCCESS -> true
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED, BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> false
                else -> null
            }
        }.getOrNull(),
        hasNumber = CommsRepository.state.value.number != null,
        recoverySavedAt = runCatching { CommsRepository.recoverySavedAt() }.getOrDefault(0L),
        fullEdition = full,
        unlockLedger = full && runCatching { UnlockLedger.isAdminActive(app) }.getOrDefault(false)
    )
}

/**
 * Comms menu → "Before a border": [BorderChecklist] for this phone. The rows are
 * read when the page opens and again each time it comes back to the front, so a
 * setting changed on another page shows here. Nothing is ticked and nothing is
 * kept: see [BorderChecklist] for why.
 */
@Composable
internal fun BorderChecklistPage(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var phone by remember { mutableStateOf<BorderChecklist.Phone?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch { phone = withContext(Dispatchers.IO) { runCatching { readBorderPhone(context) }.getOrNull() } }
    }
    val rows = remember(phone) { phone?.let { BorderChecklist.rows(it) }.orEmpty() }
    val toDo = BorderChecklist.toDo(rows)

    ToolPageList(title = stringResource(R.string.safety_before_a_border), onBack = onBack) {
        item(key = "§intro") {
            Text(
                stringResource(R.string.safety_border_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = ClairixTheme.colors.textSubtle
            )
        }
        item(key = "§kept") {
            Notice(Tone.Info, stringResource(R.string.safety_border_nothing_kept), title = stringResource(R.string.safety_border_nothing_kept_title))
        }
        for (section in BorderChecklist.Section.entries) {
            val inSection = rows.filter { it.section == section }
            if (inSection.isEmpty()) continue
            item(key = "§${section.name}") {
                SectionHeader(
                    section.title,
                    supporting = if (section == BorderChecklist.Section.BEFORE && phone != null) {
                        if (toDo == 0) stringResource(R.string.safety_border_all_set)
                        else pluralStringResource(R.plurals.safety_border_to_set, toDo, toDo)
                    } else null
                )
            }
            items(inSection, key = { it.id }) { row -> BorderRowCard(row) }
        }
    }
}

@Composable
private fun BorderRowCard(row: BorderChecklist.Row) {
    val c = ClairixTheme.colors
    ClairixCard(tone = if (row.state == State.TO_DO) Tone.Caution else null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(row.title, style = MaterialTheme.typography.titleSmall, color = c.text, modifier = Modifier.weight(1f))
            row.value?.let { value ->
                StatusPill(
                    value,
                    when (row.state) {
                        State.DONE -> Tone.Safe
                        State.TO_DO -> Tone.Caution
                        State.NOTE, State.YOURS -> Tone.Neutral
                    }
                )
            }
        }
        Text(row.text, style = MaterialTheme.typography.bodyMedium, color = c.textSubtle)
        row.where?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.textMuted) }
    }
}
