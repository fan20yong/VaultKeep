package com.vaultkeep.app.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer

internal class BrowserBridgeManager(initialPort: Int) {
    private var active: LocalBrowserBridgeServer? = null
    var port by mutableStateOf(initialPort)
        private set
    var running by mutableStateOf(false)
        private set

    @Synchronized fun start(server: LocalBrowserBridgeServer) {
        stop()
        try {
            port = server.start()
            active = server
            running = true
        } catch (error: Exception) {
            runCatching { server.stop() }
            throw error
        }
    }

    @Synchronized fun stop() {
        val server = active
        running = false
        active = null
        server?.stop()
    }
}
