package me.rerere.rikkahub.browser

import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.URI

class BrowserTool(private val endpoint: String) {
    fun connect() {
        object : WebSocketClient(URI(endpoint)) {
            override fun onOpen(handshake: ServerHandshake?) {}
            override fun onMessage(message: String?) {}
            override fun onClose(code: Int, reason: String?, remote: Boolean) {}
            override fun onError(ex: Exception?) {}
        }.connect()
    }
}
EOF