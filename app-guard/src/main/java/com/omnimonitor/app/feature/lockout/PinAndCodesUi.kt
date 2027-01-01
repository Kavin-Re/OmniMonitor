package com.omnimonitor.app.feature.lockout

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.omnimonitor.app.core.security.AppLockGuard
import com.omnimonitor.app.ui.theme.LocalOmniSemanticColors
import java.util.WeakHashMap
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val NEW_PIN_TAG = "new_pin"
const val REPEAT_PIN_TAG = "repeat_pin"
const val RECOVERY_CODE_CHECK_TAG = "recovery_code_check"

/** A new PIN, typed twice. A typing mistake in a hidden field would otherwise lock the owner out. */
@Stable
class NewPinState {
    var pin by mutableStateOf("")
        private set
    var repeat by mutableStateOf("")
        private set
    internal var repeatFocused by mutableStateOf(false)

    fun changePin(value: String) {
        pin = value.digits()
    }

    fun changeRepeat(value: String) {
        repeat = value.digits()
    }

    /** For the number keys, which type into the field that was touched last. */
    fun type(digit: Int) = if (repeatFocused) changeRepeat(repeat + digit) else changePin(pin + digit)

    fun backspace() = if (repeatFocused) changeRepeat(repeat.dropLast(1)) else changePin(pin.dropLast(1))

    val isEmpty get() = pin.isEmpty() && repeat.isEmpty()

    /** Why this PIN cannot be used, or null when it can. */
    val problem: String?
        get() = when {
            pin.length < MIN_LENGTH -> "Enter at least $MIN_LENGTH digits for the PIN."
            repeat.isEmpty() -> "Enter the same PIN again in the second field."
            repeat != pin -> "The two PINs are not the same."
            else -> null
        }

    fun clear() {
        pin = ""
        repeat = ""
        repeatFocused = false
    }

    private fun String.digits() = filter(Char::isDigit).take(MAX_LENGTH)

    internal companion object {
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 8
    }
}

/** Both fields of a new PIN. The number keys come up with the first tap into a field, and the phone's keyboard never does. */
@Composable
fun ColumnScope.NewPinFields(state: NewPinState, label: String) {
    var typing by rememberSaveable { mutableStateOf(false) }
    val repeatFocus = remember { FocusRequester() }

    @Composable
    fun field(value: String, text: String, tag: String, isRepeat: Boolean) = OutlinedTextField(
        value = value,
        onValueChange = {},
        readOnly = true,
        label = { Text(text) },
        isError = isRepeat && state.repeat.isNotEmpty() && !state.pin.startsWith(state.repeat),
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag(tag)
            .then(if (isRepeat) Modifier.focusRequester(repeatFocus) else Modifier)
            .onFocusChanged {
                if (it.isFocused) {
                    state.repeatFocused = isRepeat
                    typing = true
                }
            }
    )
    SecureWindowEffect(typing)
    field(state.pin, label, NEW_PIN_TAG, isRepeat = false)
    if (!state.isEmpty) field(state.repeat, "Repeat the PIN", REPEAT_PIN_TAG, isRepeat = true)
    if (typing) {
        NumberKeypad(
            fieldTag = NEW_PIN_TAG,
            onDigit = state::type,
            onDelete = state::backspace,
            onClear = { if (state.repeatFocused) state.changeRepeat("") else state.changePin("") },
            onNext = { repeatFocus.requestFocus() }.takeIf { !state.repeatFocused && state.pin.length >= NewPinState.MIN_LENGTH }
        )
    }
    if (state.problem == null) {
        Text("✓ Both PINs match.", style = MaterialTheme.typography.bodySmall, color = LocalOmniSemanticColors.current.good)
    }
}

/**
 * The one field for a PIN, a 6-digit code or a recovery code, on every screen that asks for one. It has its own number keys.
 * Only a code that has letters, or is pasted, needs the phone's keyboard.
 */
@Composable
internal fun OwnerCodeField(
    code: String,
    onChange: (String) -> Unit,
    tag: String,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "PIN or 6-digit code"
) {
    var keyboard by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    // A screen recording would show which keys are touched.
    SecureWindowEffect(true)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // A new field for each way of typing, so that the phone's keyboard closes and opens with the switch.
        key(keyboard) {
            OutlinedTextField(
                value = code,
                onValueChange = { onChange(it.take(MAX_CODE_LENGTH)) },
                readOnly = !keyboard,
                label = { Text(if (keyboard) "Authenticator or recovery code" else label) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (code.isNotBlank()) onDone() }),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(tag).focusRequester(focus)
            )
            LaunchedEffect(Unit) { if (keyboard) focus.requestFocus() }
        }
        if (!keyboard) {
            // Two quick touches can come before the field is drawn again. Both have to count.
            var latest by remember { mutableStateOf(code) }
            SideEffect { latest = code }
            fun typed(next: String) {
                latest = next
                onChange(next)
            }
            NumberKeypad(
                fieldTag = tag,
                onDigit = { typed((latest + it).take(MAX_CODE_LENGTH)) },
                onDelete = { typed(latest.dropLast(1)) },
                onClear = { typed("") }
            )
        }
        TextButton(onClick = {
            keyboard = !keyboard
            onChange("")
        }) { Text(if (keyboard) USE_NUMBER_KEYS_LABEL else USE_KEYBOARD_LABEL) }
    }
}

internal const val USE_KEYBOARD_LABEL = "Type an authenticator or recovery code"
internal const val USE_NUMBER_KEYS_LABEL = "Use number keys"
private const val MAX_CODE_LENGTH = 24

/** How many parts of a screen need their window secured. The flag goes only after the last of them is gone. */
private val securedWindows = WeakHashMap<Window, Int>()

/** Keeps secrets out of screenshots and the list of recent apps. */
@Composable
fun SecureWindowEffect(secure: Boolean) {
    val context = LocalContext.current
    DisposableEffect(secure) {
        val window = (context as? Activity)?.window
        if (secure && window != null) {
            securedWindows.merge(window, 1, Int::plus)
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (secure && window != null) {
                val left = (securedWindows[window] ?: 1) - 1
                if (left > 0) {
                    securedWindows[window] = left
                } else {
                    securedWindows.remove(window)
                    if (!AppLockGuard.flagSecureEnabled) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }
    }
}

/** The new codes. They can be closed only after they were copied, saved, or written down, which one typed code proves. */
@Composable
fun ColumnScope.RecoveryCodesPanel(codes: List<String>, doneLabel: String, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val kept by OwnerSetupSecrets.recoveryCodesKept.collectAsState()
    var typed by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        OwnerSession.onPickerResult()
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(ScreenWork.dispatcher) {
                runCatching {
                    context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(recoveryCodesText(codes).toByteArray()) }
                }.isSuccess
            }
            if (saved) OwnerSetupSecrets.markRecoveryCodesKept()
            message = if (saved) "Saved. Move the file off this phone, or print it." else "The file could not be written. Choose another place."
        }
    }
    Text(
        "Each code unlocks once if you lose your PIN or authenticator. They are shown only now.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    codes.forEachIndexed { index, code ->
        Text("${index + 1}.  $code", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            copySecret(context, "OmniGuard recovery codes", recoveryCodesText(codes))
            OwnerSetupSecrets.markRecoveryCodesKept()
            message = "Copied. Paste them into your password manager now."
        }) { Text("Copy") }
        OutlinedButton(onClick = {
            OwnerSession.keepThroughPicker()
            runCatching { saveLauncher.launch("omniguard_recovery_codes.txt") }.onFailure {
                OwnerSession.onPickerResult()
                message = "This phone has no app for saving files. Copy the codes instead."
            }
        }) { Text("Save as File") }
    }
    if (!kept) {
        OutlinedTextField(
            value = typed,
            onValueChange = {
                typed = it
                if (codes.any { code -> code.lettersAndDigits() == it.lettersAndDigits() }) OwnerSetupSecrets.markRecoveryCodesKept()
            },
            label = { Text("Written on paper? Type one code") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(RECOVERY_CODE_CHECK_TAG)
        )
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Button(enabled = kept, onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text(doneLabel) }
}

private fun String.lettersAndDigits() = filter(Char::isLetterOrDigit).uppercase()

private fun recoveryCodesText(codes: List<String>) =
    "OmniGuard recovery codes. Each one works once.\n" + codes.joinToString("\n") + "\n"

private fun copySecret(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    // The key is read from Android 13 on, where a preview of copied text is shown. Older versions ignore it.
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
