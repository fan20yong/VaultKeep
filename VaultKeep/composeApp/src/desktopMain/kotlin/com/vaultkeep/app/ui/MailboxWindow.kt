package com.vaultkeep.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState

@Composable
internal actual fun MailboxWindow(onClose: () -> Unit, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Window(onCloseRequest = onClose, title = "VaultKeep · 邮件详情",
        state = rememberWindowState(width = 700.dp, height = 760.dp)) {
        MaterialTheme(colorScheme = colors) { content() }
    }
}
