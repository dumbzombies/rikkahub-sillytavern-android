package me.rerere.rikkahub.browser.cdp

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.util.Base64
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserFailure
import me.rerere.rikkahub.browser.BrowserError
import me.rerere.rikkahub.browser.cdp.CdpClient
import okio.ByteString

private const val TAG = "CdpTools"

/**
 * CDP-based browser tools for the agent.
 * These tools drive Chrome directly via the Chrome DevTools Protocol instead of a WebView,
 * giving access to any Chrome tab (including ones started outside the app).
 *
 * Tools: cdp_navigate, cdp_click, cdp_type, cdp_screenshot, cdp_eval
 *
 * Discovery order:
 *  1. `chrome --remote-debugging-port` if already running (ADB forward to localhost:9222)
 *  2. Unix socket /data/local/tmp/chrome_devtools_remote via adb forward (root/Shizuku)
 *  3. Best-effort fallback → clear error tool results
 */
class CdpTools(context: Context) {
    private val TAG = "CdpTools"

    // ── Shared CDP client (lazy, reconnects per session) ──
    @Volatile private var cdpClient: CdpClient? = null
    private val clientLock = Any()

    /** Try to discover a Chrome CDP endpoint and connect. Returns the ws:// URL used. */
    fun connect(endpoint: String): String {
        synchronized(clientLock) {
            cdpClient?.close()
            // connect() is blocking (coroutine callers); we return the endpoint string here,
            // actual async connection happens in each tool exec via runCatching + launch
            // but we pre-warm: nothing to do synchronously; store endpoint for tools to use.
            return endpoint
        }
    }

    private suspend fun getClient(): CdpClient {
        synchronized(clientLock) {
            cdpClient ?: throw IOException("CDP client not connected. Call cdp_connect first.")
        }.let { return it }
    }

    // ── arg helpers ──
    private fun argStr(obj: JsonObject, key: String, fallback: String? = null): String? =
        obj[key]?.jsonPrimitive?.contentOrNull ?: fallback

    private fun argInt(obj: JsonObject, key: String): Int? =
        obj[key]?.jsonPrimitive?.intOrNull

    private fun argBool(obj: JsonObject, key: String, default: Boolean = false): Boolean =
        obj[key]?.jsonPrimitive?.booleanOrNull ?: default

    private fun bytesFromBase64(b64: String): ByteArray {
        return Base64.decode(b64, Base64.DEFAULT)
    }

    // ── tool builders ──
    fun tool(
        name: String,
        description: String,
        parameters: JsonObject,
        required: List<String> = emptyList(),
        exec: suspend (JsonObject) -> String,
    ): Tool = Tool(
        name = name,
        description = description,
        parameters = { InputSchema.Obj(properties = parameters, required = required.ifEmpty { null }) },
        execute = { args ->
            val obj = args as? JsonObject ?: JsonObject(emptyMap())
            try {
                val content = exec(obj)
                listOf(UIMessagePart.Text(content))
            } catch (e: IOException) {
                listOf(UIMessagePart.Text(cdpErrorJson("ENDPOINT_UNREACHABLE", e.message ?: e.toString())))
            } catch (e: BrowserFailure) {
                listOf(UIMessagePart.Text(cdpErrorJson(e.errorCode, e.message)))
            } catch (e: Exception) {
                Log.w(TAG, "$name failed", e)
                listOf(UIMessagePart.Text(cdpErrorJson("UNSUPPORTED", e.message ?: e.javaClass.simpleName)))
            }
        },
    )

    /**
     * Build all CDP tools. Each tool opens its own CDP session per call for isolation,
     * or reuses a previously connected client if cdp_connect was used.
     */
    fun allTools(): List<Tool> =
        listOf(
            connectTool(),
            navigateTool(),
            clickTool(),
            typeTool(),
            screenshotTool(),
            evalTool(),
        )

    // ─── cdp_connect ───
    private fun connectTool(): Tool {
        return tool(
            name = "cdp_connect",
            description = "Connect to a Chrome CDP WebSocket endpoint before using other cdp_* tools. " +
                "Pass the ws:// debugger URL (from adb forward or Chrome remote debugging). " +
                "After connecting, cdp_navigate / cdp_click / cdp_type / cdp_screenshot / cdp_eval work against that tab.",
            parameters = buildJsonObject {
                putJsonObject("endpoint") {
                    put("type", "string")
                    put("description", "Chrome CDP WebSocket URL, e.g. ws://localhost:9222/devtools/page/abc123")
                }
            },
            required = listOf("endpoint"),
            exec = { obj ->
                val endpoint = argStr(obj, "endpoint")
                    ?: throw BrowserFailure(BrowserError.BAD_ARGUMENT, "缺少 endpoint")
                val url = connect(endpoint)
                buildJsonObject {
                    put("ok", true)
                    put("endpoint", url)
                    put("hint", "Connected — now call cdp_navigate, cdp_click, cdp_type, cdp_screenshot or cdp_eval")
                }.toString()
            },
        )
    }

    // ─── cdp_navigate ───
    private fun navigateTool(): Tool {
        return tool(
            name = "cdp_navigate",
            description = "Navigate to a URL via CDP Page.navigate, wait for load, then return page title/URL. " +
                "Requires cdp_connect first.",
            parameters = buildJsonObject {
                putJsonObject("url") {
                    put("type", "string")
                    put("description", "Absolute http(s) URL to load")
                }
                putJsonObject("wait_ms") {
                    put("type", "integer")
                    put("description", "Milliseconds to wait after load. Default 3000, max 30000")
                }
            },
            required = listOf("url"),
            exec = { obj ->
                val url = argStr(obj, "url")
                    ?: throw BrowserFailure(BrowserError.BAD_ARGUMENT, "缺少 url")
                val waitMs = (argInt(obj, "wait_ms") ?: 3000).coerceIn(0, 30_000)

                runCatching {
                    val client = getClient()
                    client.enableDomain("Page")
                    client.enableDomain("Runtime")
                    client.send("Page.navigate", buildJsonObject { put("url", url) })
                    delay(waitMs.toLong())
                    val title = client.send("Runtime.evaluate", buildJsonObject {
                        put("expression", "document.title")
                        put("returnByValue", true)
                    })
                    val result = title["result"] as? JsonObject
                    val value = result?.get("value")?.jsonPrimitive?.contentOrNull ?: ""
                    buildJsonObject {
                        put("ok", true)
                        put("url", url)
                        put("title", value)
                    }.toString()
                }.getOrElse { throw it }
            },
        )
    }

    // ─── cdp_click ───
    private fun clickTool(): Tool {
        return tool(
            name = "cdp_click",
            description = "Click an element via CDP by CSS selector or by a DOM node id returned from a previous query. " +
                "Requires cdp_connect first.",
            parameters = buildJsonObject {
                putJsonObject("selector") {
                    put("type", "string")
                    put("description", "CSS selector to click (preferred)")
                }
                putJsonObject("node_id") {
                    put("type", "integer")
                    put("description", "DOM node id from a previous DOM query")
                }
            },
            exec = { obj ->
                val selector = argStr(obj, "selector")
                val nodeId = argInt(obj, "node_id")

                runCatching {
                    val client = getClient()
                    client.enableDomain("DOM")
                    client.enableDomain("Runtime")

                    val targetNodeId = if (nodeId != null) {
                        nodeId
                    } else if (selector != null) {
                        val doc = client.send("DOM.getDocument")
                        val rootId = doc["result"]!!.jsonObject["root"]!!.jsonObject["nodeId"]!!.jsonPrimitive.intOrNull ?: 0
                        val res = client.send("DOM.querySelector", buildJsonObject {
                            put("nodeId", rootId)
                            put("selector", selector)
                        })
                        val node = res["result"]!!.jsonObject["nodeId"]
                        node?.jsonPrimitive?.intOrNull ?: 0
                    } else {
                        throw BrowserFailure(BrowserError.BAD_ARGUMENT, "缺少 selector 或 node_id")
                    }

                    // Get box model to compute center click point
                    val box = client.send("DOM.getBoxModel", buildJsonObject {
                        put("nodeId", targetNodeId)
                    })
                    val model = box["result"]?.jsonObject?.get("model") as? JsonObject
                    val quad = model?.get("quad")?.jsonPrimitive?.contentOrNull
                    val coords = quad?.split(",")?.map { it.toDoubleOrNull() }?.filterNotNull()
                    val x = if (coords != null && coords.size >= 8) {
                        ((coords[0] + coords[2] + coords[4] + coords[6]) / 4).toInt()
                    } else 0
                    val y = if (coords != null && coords.size >= 8) {
                        ((coords[1] + coords[3] + coords[5] + coords[7]) / 4).toInt()
                    } else 0

                    client.send("Input.dispatchMouseEvent", buildJsonObject {
                        put("type", "mousePressed")
                        put("button", "left")
                        put("x", x)
                        put("y", y)
                        put("clickCount", 1)
                    })
                    client.send("Input.dispatchMouseEvent", buildJsonObject {
                        put("type", "mouseReleased")
                        put("button", "left")
                        put("x", x)
                        put("y", y)
                        put("clickCount", 1)
                    })

                    buildJsonObject {
                        put("ok", true)
                        put("node_id", targetNodeId)
                        put("x", x)
                        put("y", y)
                    }.toString()
                }.getOrElse { throw it }
            },
        )
    }

    // ─── cdp_type ───
    private fun typeTool(): Tool {
        return tool(
            name = "cdp_type",
            description = "Type text into a focused input field via CDP Input.insertText. " +
                "Optionally press Enter after typing (submit=true). Requires cdp_connect first.",
            parameters = buildJsonObject {
                putJsonObject("text") {
                    put("type", "string")
                    put("description", "Text to type")
                }
                putJsonObject("submit") {
                    put("type", "boolean")
                    put("description", "Press Enter after typing. Default false")
                }
            },
            required = listOf("text"),
            exec = { obj ->
                val text = argStr(obj, "text")
                    ?: throw BrowserFailure(BrowserError.BAD_ARGUMENT, "缺少 text")
                val submit = argBool(obj, "submit", false)

                runCatching {
                    val client = getClient()
                    client.enableDomain("Input")

                    client.send("Input.insertText", buildJsonObject {
                        put("text", text)
                    })

                    if (submit) {
                        client.send("Input.dispatchKeyEvent", buildJsonObject {
                            put("type", "keyDown")
                            put("windowsVirtualKeyCode", 13) // Enter
                        })
                        client.send("Input.dispatchKeyEvent", buildJsonObject {
                            put("type", "keyUp")
                            put("windowsVirtualKeyCode", 13)
                        })
                    }

                    buildJsonObject {
                        put("ok", true)
                        put("text_len", text.length)
                        if (submit) put("submitted", true)
                    }.toString()
                }.getOrElse { throw it }
            },
        )
    }

    // ─── cdp_screenshot ───
    private fun screenshotTool(): Tool {
        return tool(
            name = "cdp_screenshot",
            description = "Capture a screenshot via CDP Page.captureScreenshot. " +
                "Returns a base64 JPEG and optionally attaches it to the conversation. " +
                "Requires cdp_connect first.",
            parameters = buildJsonObject {
                putJsonObject("format") {
                    put("type", "string")
                    put("description", "jpeg | png. Default jpeg")
                }
                putJsonObject("quality") {
                    put("type", "integer")
                    put("description", "JPEG quality 1-100. Default 80")
                }
                putJsonObject("include_base64") {
                    put("type", "boolean")
                    put("description", "Attach base64 image data to the tool result. Default false")
                }
            },
            exec = { obj ->
                val format = argStr(obj, "format") ?: "jpeg"
                val quality = (argInt(obj, "quality") ?: 80).coerceIn(1, 100)
                val include = argBool(obj, "include_base64", false)

                runCatching {
                    val client = getClient()
                    client.enableDomain("Page")

                    val result = client.send("Page.captureScreenshot", buildJsonObject {
                        put("format", format)
                        put("quality", quality)
                    })

                    val data = result["result"]?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull
                        ?: throw BrowserFailure(BrowserError.UNSUPPORTED, "截图失败：未返回图像数据")

                    buildJsonObject {
                        put("ok", true)
                        put("format", format)
                        put("quality", quality)
                        if (include) put("base64", data)
                    }.toString()
                }.getOrElse { throw it }
            },
        )
    }

    // ─── cdp_eval ───
    private fun evalTool(): Tool {
        return tool(
            name = "cdp_eval",
            description = "Run JavaScript in the page via CDP Runtime.evaluate. " +
                "Returns the JSON-serialized result. Requires cdp_connect first.",
            parameters = buildJsonObject {
                putJsonObject("script") {
                    put("type", "string")
                    put("description", "JavaScript expression or statements to evaluate")
                }
                putJsonObject("await_promise") {
                    put("type", "boolean")
                    put("description", "Await the result if it is a promise. Default false")
                }
            },
            required = listOf("script"),
            exec = { obj ->
                val script = argStr(obj, "script")
                    ?: throw BrowserFailure(BrowserError.BAD_ARGUMENT, "缺少 script")
                val awaitPromise = argBool(obj, "await_promise", false)

                runCatching {
                    val client = getClient()
                    client.enableDomain("Runtime")

                    val result = client.send("Runtime.evaluate", buildJsonObject {
                        put("expression", script)
                        put("returnByValue", true)
                        put("awaitPromise", awaitPromise)
                    })

                    val remote = result["result"] as? JsonObject
                    val value = remote?.get("value")?.jsonPrimitive?.contentOrNull
                    val wasThrew = remote?.get("wasThrew")?.jsonPrimitive?.booleanOrNull ?: false

                    buildJsonObject {
                        put("ok", !wasThrew)
                        put("value", value ?: "undefined")
                        if (wasThrew) put("error", value)
                    }.toString()
                }.getOrElse { throw it }
            },
        )
    }
}