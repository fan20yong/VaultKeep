package com.vaultkeep.app

import android.app.Activity
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import com.vaultkeep.app.state.VaultAppController
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import com.vaultkeep.app.platform.AndroidPlatformBridge
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.ui.VaultKeepApp

class MainActivity : FragmentActivity() {

    override fun onResume() {
        super.onResume()
        // 切回前台时自动触发轻量 HEAD 同步校对（已解锁且开启自动拉取时生效）
        InMemorySessionVault.notifyAppResumed()
    }

    private var pendingOpenCallback: ((Uri?) -> Unit)? = null
    private var pendingCreateCallback: ((Uri?) -> Unit)? = null
    private var pendingQrCallback: ((String?, String?) -> Unit)? = null

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            pendingOpenCallback?.invoke(uri)
            pendingOpenCallback = null
        }

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val callback = pendingCreateCallback
            pendingCreateCallback = null
            callback?.invoke(uri)
        }

    private val qrScannerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = pendingQrCallback
            pendingQrCallback = null
            if (result.resultCode == Activity.RESULT_OK) {
                val text = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_TEXT)
                cb?.invoke(text, null)
            } else {
                val err = result.data?.getStringExtra(QrScannerActivity.EXTRA_ERROR)
                cb?.invoke(null, err)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Protect the first frame before local preferences have loaded.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
        }

        val platformBridge = AndroidPlatformBridge(
            activity = this,
            launchOpenDocument = { mimeTypes, callback ->
                pendingOpenCallback = callback
                openDocumentLauncher.launch(mimeTypes)
            },
            launchCreateDocument = { defaultName, callback ->
                if (pendingCreateCallback != null) callback(null)
                else {
                    pendingCreateCallback = callback
                    try { createDocumentLauncher.launch(defaultName) }
                    catch (_: Exception) { pendingCreateCallback = null; callback(null) }
                }
            },
            launchQrScanner = { prompt, callback ->
                pendingQrCallback = callback
                val intent = Intent(this, QrScannerActivity::class.java).apply {
                    putExtra(QrScannerActivity.EXTRA_PROMPT, prompt)
                }
                qrScannerLauncher.launch(intent)
            }
        )

        setContent {
            val controller = remember(platformBridge) { VaultAppController(platformBridge) }
            MainWindow(controller)
        }
    }

    @Composable
    internal fun MainWindow(controller: VaultAppController) {
        val protect = controller.preferences.screenCaptureProtection || controller.preferenceProblem != null
        SideEffect {
            val secure = WindowManager.LayoutParams.FLAG_SECURE
            if ((window.attributes.flags and secure != 0) != protect) {
                if (protect) window.addFlags(secure) else window.clearFlags(secure)
            }
        }
        AndroidWindowFrame(
            window = window,
            preference = controller.themePreference,
            unlockScreen = !controller.isUnlocked && controller.preferenceProblem == null
        ) {
            VaultKeepApp(platformBridge = controller.platformBridge, externalController = controller)
        }
    }
}
