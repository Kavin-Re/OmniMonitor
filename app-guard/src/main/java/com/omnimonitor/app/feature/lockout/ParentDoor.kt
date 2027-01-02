package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The same words on every page a child sees. They name who it is for, not what could be had there. */
internal const val PARENT_DOOR_LABEL = "For Parents"
internal const val PARENT_DOOR_TITLE = "Parent PIN"
internal const val PARENT_DOOR_INPUT_TAG = "parent_door_input"
private const val BY_FINGER = "owner_biometric"

/** The one quiet line for a parent on a page that a child sees. */
@Composable
internal fun ParentLink(onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(
        onClick = onClick, modifier = modifier,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
    ) { Text(PARENT_DOOR_LABEL, style = MaterialTheme.typography.bodySmall) }
}

/** Which lock the door belongs to, and what may be given there. */
internal data class ParentDoorTarget(
    val ruleId: String,
    val packageName: String,
    val appLabel: String,
    val grants: Set<ParentGrant>,
    /** Why extra minutes alone would open nothing now, or null when they do. */
    val extraTimeBlockedBy: String? = null
)

/**
 * Behind the door: first only the PIN, then the choices. Somebody without the PIN never reads what could be had here.
 * The choices are grouped by who the phone is for, because that is what the parent knows when opening the door.
 */
@Composable
internal fun ParentDoorPage(
    target: ParentDoorTarget,
    onBack: () -> Unit,
    onGranted: (ParentGrant) -> Unit,
    hint: String? = null,
    /** Asks for the owner's finger and runs the action when it was right. Null where fingers are shared. */
    askFingerprint: ((onConfirmed: () -> Unit, onError: (String) -> Unit) -> Unit)? = null
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    /** How the parent proved who they are. Null until then, and never saved. */
    var openedBy by remember { mutableStateOf<String?>(null) }
    /** The accepted code. Stays null for a finger. */
    var unlock by remember { mutableStateOf<ParentUnlock?>(null) }
    var picked by remember { mutableStateOf<ParentGrant?>(null) }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    // The parent may leave with Home, the power button or for a call. Nothing open may wait for the next person.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        code = ""
        openedBy = null
        unlock = null
        onBack()
    }
    LaunchedEffect(openedBy, picked) {
        if (openedBy == null) return@LaunchedEffect
        delay(OwnerSession.TTL_MS)
        onBack()
    }
    BackHandler { if (picked != null) picked = null else onBack() }

    fun work(action: suspend (Context) -> Unit) {
        if (working) return
        working = true
        error = null
        scope.launch {
            try {
                action(context)
            } finally {
                working = false
            }
        }
    }
    fun checkCode() {
        val entered = code
        if (entered.isBlank()) return
        work { ctx ->
            val outcome = withContext(ScreenWork.dispatcher) {
                TotpVerificationService.verifyWithPinOrTotp(
                    ctx, AppDatabase.getInstance(ctx).lockDao(), entered, TrustedTimeClock.now().trustedUtcMs, SystemClock.elapsedRealtime()
                )
            }
            code = ""
            if (outcome.authorized) {
                unlock = outcome.unlock
                openedBy = "lock_screen"
            } else error = outcome.message
        }
    }
    fun give(grant: ParentGrant, session: AdultSessionDuration = AdultSessionDuration.UNTIL_CLOSE) {
        val source = openedBy ?: return
        work { ctx ->
            val problem = withContext(ScreenWork.dispatcher) { applyGrant(ctx, target.ruleId, target.packageName, grant, source, session, unlock) }
            error = problem
            if (problem != null) return@work
            if (grant == ParentGrant.PARENT_MODE) confirmParentMode(ctx)
            onGranted(grant)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    openedBy == null -> {
                        PageTitle(PARENT_DOOR_TITLE)
                        hint?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        OwnerCodeField(code, { code = it }, PARENT_DOOR_INPUT_TAG, onDone = ::checkCode)
                        Problem(error)
                        Button(
                            enabled = code.isNotBlank() && !working, onClick = ::checkCode, modifier = Modifier.fillMaxWidth()
                        ) { Text("Continue") }
                        askFingerprint?.let { ask ->
                            OutlinedButton(
                                enabled = !working, onClick = { ask({ openedBy = BY_FINGER }, { error = it }) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Use Fingerprint Instead") }
                        }
                    }
                    picked == ParentGrant.THIS_APP -> ThisAppStep(target.appLabel, !working) { give(ParentGrant.THIS_APP, it) }
                    picked != null -> ExtraTimeStep(target.ruleId, target.packageName, target.appLabel, !working, ::give)
                    else -> ParentChoices(
                        // A finger gives time, as before. Everything without limits needs the code.
                        if (openedBy == BY_FINGER) target.copy(grants = target.grants - ParentGrant.PARENT_MODE) else target, !working
                    ) { grant ->
                        // These two need one more look: how long, or where today's time went.
                        if (grant == ParentGrant.THIS_APP || grant.addsMinutes > 0) picked = grant else give(grant)
                    }
                }
                if (openedBy != null) Problem(error)
                TextButton(
                    onClick = {
                        error = null
                        if (picked != null) picked = null else onBack()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Back") }
            }
        }
    }
}

@Composable
private fun PageTitle(text: String) = Text(
    text, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
    modifier = Modifier.fillMaxWidth().semantics { heading() }
)

@Composable
private fun Problem(text: String?) {
    if (text == null) return
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = LocalOmniSemanticColors.current.warning,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

@Composable
private fun ColumnScope.ParentChoices(target: ParentDoorTarget, enabled: Boolean, onPick: (ParentGrant) -> Unit) {
    PageTitle("Who Is the Phone For Now?")
    val grants = target.grants
    if (ParentGrant.PARENT_MODE in grants || ParentGrant.THIS_APP in grants) {
        GroupTitle("For me")
        if (ParentGrant.THIS_APP in grants) {
            ChoiceCard("Only ${target.appLabel}", "Its time is not counted. All other limits stay on.", enabled) { onPick(ParentGrant.THIS_APP) }
        }
        if (ParentGrant.PARENT_MODE in grants) {
            ChoiceCard("Whole Phone: Parent Mode", "Pauses non-game limits and web filter. ${ParentModeManager.HOW_IT_ENDS}", enabled) { onPick(ParentGrant.PARENT_MODE) }
        }
    }
    if (ParentGrant.ADD_15 in grants || ParentGrant.PASS_15 in grants) {
        GroupTitle("For my child")
        if (target.extraTimeBlockedBy == "Paused by a parent") {
            ChoiceCard(
                "Resume Games", "Turns limits back on from the parent pause right now.", enabled
            ) { onPick(ParentGrant.RESUME_GAMES) }
        }
        if (ParentGrant.ADD_15 in grants) {
            ChoiceCard(
                "Add Extra Time Today", target.extraTimeBlockedBy ?: "15 or 30 minutes more. Tomorrow's limit stays the same.",
                enabled && target.extraTimeBlockedBy == null
            ) { onPick(ParentGrant.ADD_15) }
        }
        if (ParentGrant.THIS_APP in grants && ParentGrant.PASS_15 in grants) {
            ChoiceCard(
                "15m Quick Pass (Only ${target.appLabel})", "Opens only ${target.appLabel} for 15 minutes. Games stay as they are.", enabled
            ) { onPick(ParentGrant.APP_15_PASS) }
        }
        if (ParentGrant.PASS_15 in grants) {
            ChoiceCard(
                "15m Quick Pass", "Opens limited apps right now, even during Night Quiet or a break.", enabled
            ) { onPick(ParentGrant.PASS_15) }
        }
    }
}

@Composable
private fun GroupTitle(text: String) = Text(
    text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(start = 4.dp, top = 8.dp).semantics { heading() }
)

@Composable
private fun ChoiceCard(title: String, note: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick, enabled = enabled, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.5f),
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Button }
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) { TitleAndNote(title, note) }
    }
}

/** Where today's time went comes before the buttons that add more of it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtraTimeStep(
    ruleId: String,
    packageName: String,
    appLabel: String,
    enabled: Boolean,
    onGive: (ParentGrant) -> Unit
) {
    val canScopeToApp = packageName.isNotBlank() && packageName != "unknown"
    var appOnly by remember(packageName) {
        mutableStateOf(canScopeToApp && SharedAppSessionManager.isSharedTarget(packageName))
    }
    val isYoutube = GameLockoutCoordinator.appPassKey(packageName) == SharedAppSessionManager.CANONICAL_YOUTUBE_WEB_KEY
    val scopeLabel = if (isYoutube) "YouTube" else appLabel
    PageTitle("Add Extra Time Today?")
    UsedToday(ruleId)
    if (canScopeToApp) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = appOnly,
                onClick = { appOnly = true },
                label = { Text("Only $scopeLabel") }
            )
            FilterChip(
                selected = !appOnly,
                onClick = { appOnly = false },
                label = { Text("Whole daily pool") }
            )
        }
    }
    Text(
        if (appOnly && canScopeToApp) {
            "Opens only $scopeLabel${if (isYoutube) ", in the app and the browser," else ""} for 15 or 30 minutes. Games in the daily pool stay as they are."
        } else {
            "Only for today. Tomorrow's limit stays the same."
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    val grants = if (appOnly && canScopeToApp) {
        listOf(ParentGrant.APP_15, ParentGrant.APP_30)
    } else {
        listOf(ParentGrant.ADD_15, ParentGrant.ADD_30)
    }
    for (grant in grants) {
        Button(enabled = enabled, onClick = { onGive(grant) }, modifier = Modifier.fillMaxWidth()) {
            Text("Add ${grant.addsMinutes} Minutes")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThisAppStep(appLabel: String, enabled: Boolean, onOpen: (AdultSessionDuration) -> Unit) {
    var session by remember { mutableStateOf(AdultSessionDuration.UNTIL_CLOSE) }
    PageTitle("Only $appLabel")
    Text("How long do you need it?", style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AdultSessionDuration.entries.forEach { choice ->
            FilterChip(selected = session == choice, onClick = { session = choice }, label = { Text(choice.label) })
        }
    }
    Text(
        "It also ends when the screen turns off. All other limits stay on.", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Button(enabled = enabled, onClick = { onOpen(session) }, modifier = Modifier.fillMaxWidth()) { Text("Open $appLabel") }
}
