package com.omniguard.app

import org.junit.Assert.assertTrue
import org.junit.Test

class RootAndSharedPhoneTest {
    @Test
    fun privilegedShellExecutorModeLabelIsNonEmpty() {
        val label = PrivilegedShellExecutor.modeLabel()
        assertTrue(label.isNotBlank())
    }
}
