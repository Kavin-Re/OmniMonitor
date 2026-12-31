package com.omnimonitor.app.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/** Show this before a local filter takes the VPN slot, because Android stops any other VPN without a word. */
@Composable
fun VpnSlotDialog(filterName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Use Android's 1 VPN slot?") },
    text = {
        Text(
            "Android allows only one active VPN at a time. Turning on $filterName will pause or disconnect any other " +
                "VPN (such as Tailscale, ProtonVPN, or AdGuard) until you turn this off."
        )
    },
    confirmButton = {
        Button(onClick = {
            onDismiss()
            onConfirm()
        }) { Text("Turn On") }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
)
