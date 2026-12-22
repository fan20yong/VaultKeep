package com.vaultkeep.app.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.vaultkeep.app.state.VaultAppController
import kotlinx.coroutines.delay

@Composable
internal fun ConfirmSensitiveAction(controller: VaultAppController, request: VaultAppController.AuthenticationRequest) {
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val cancel = { controller.cancelAuthentication(request) }
    LaunchedEffect(request) {
        delay(60_000)
        cancel()
    }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(request.title) },
        text = {
            OutlinedTextField(
                value = password, onValueChange = { password = it; error = null },
                label = { Text("请再次输入当前库主密码") }, singleLine = true,
                isError = error != null, supportingText = { error?.let { Text(it) } },
                visualTransformation = PasswordVisualTransformation()
            )
        },
        confirmButton = {
            Button(enabled = password.isNotEmpty(), onClick = {
                error = controller.confirmAuthentication(request, password)
                password = ""
            }) { Text("验证并继续") }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } }
    )
}
