package com.omnimonitor.app.feature.lockout

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsActions

/** Types on the number keys below the field. A code with letters goes through the phone's keyboard, as for a person. */
internal fun ComposeTestRule.typeCode(fieldTag: String, code: String) {
    if (code.all(Char::isDigit)) {
        typeDigits(fieldTag, code)
    } else {
        onNode(hasText(USE_KEYBOARD_LABEL)).performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        onNode(hasTestTag(fieldTag)).performTextInput(code)
    }
}

internal fun ComposeTestRule.typeDigits(keypadTag: String, digits: String) = digits.forEach {
    // Without a touch, because a key may be below the edge of the small test screen.
    onNode(hasTestTag(keyTag(keypadTag, it.digitToInt()))).performSemanticsAction(SemanticsActions.OnClick)
    waitForIdle()
}
