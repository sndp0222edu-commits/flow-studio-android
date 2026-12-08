package com.flowstudio.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class FlowBridge(
    private val context: Context,
    private val flowWebView: WebView,
    private val extensionWebView: WebView,
    private val onReadyChanged: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTools = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val mediaDir: File = File(context.getExternalFilesDir(null), "flow-media").apply { mkdirs() }

    @Volatile
    var isExtensionReady: Boolean = false
        private set

    private fun resolvePath(rawPath: String): File {
        val cleaned = rawPath
            .removePrefix("~/flow-media/")
            .removePrefix("~/")
            .trimStart('/')
        return File(mediaDir, cleaned).also { it.parentFile?.mkdirs() }
    }

    @JavascriptInterface
    fun onScriptResult(callId: String, resultJson: String?, errorMsg: String?) {
        resolveBridge(callId, resultJson, errorMsg)
    }

    @JavascriptInterface
    fun onExtensionReady() {
        isExtensionReady = true
        mainHandler.post { onReadyChanged(true) }
    }

    @JavascriptInterface
    fun onToolResult(requestId: String, resultJson: String) {
        val deferred = pendingTools.remove(requestId) ?: return
        try {
            val obj = if (resultJson.trimStart().startsWith("{")) {
                JSONObject(resultJson)
            } else {
                JSONObject().put("result", JSONObject.wrap(
                    if (resultJson.trimStart().startsWith("[")) JSONArray(resultJson) else resultJson
                ))
            }
            deferred.complete(obj)
        } catch (e: Exception) {
            deferred.complete(JSONObject().put("raw", resultJson))
        }
    }

    @JavascriptInterface
    fun call(callId: String, method: String, payloadJson: String) {
        val payload = try { JSONObject(payloadJson) } catch (_: Exception) { JSONObject() }
        when (method) {
            "tabs.query" -> mainHandler.post {
                val url = flowWebView.url ?: "https://flow.google.com/"
                val arr = JSONArray().put(
                    JSONObject().put("id", 1).put("url", url).put("active", true)
                )
                resolveBridge(callId, arr.toString(), null)
            }

            "tabs.create", "tabs.update" -> mainHandler.post {
                val url = payload.optString("url", "")
                if (url.isNotEmpty()) flowWebView.loadUrl(url)
                val tab = JSONObject().put("id", 1).put("url", url.ifEmpty { flowWebView.url })
                resolveBridge(callId, tab.toString(), null)
            }

            "scripting.executeFiles" -> {
                val files = payload.optJSONArray("files") ?: JSONArray()
                Thread {
                    try {
                        val sb = StringBuilder()
                        for (i in 0 until files.length()) {
                            val name = files.getString(i).trimStart('/')
                            val js = context.assets.open("flow-extension/$name").bufferedReader().use { it.readText() }
                            sb.append(js).append("\n")
                        }
                        val combined = sb.toString()
                        mainHandler.post {
                            flowWebView.evaluateJavascript(combined) {
                                resolveBridge(callId, "true", null)
                            }
                        }
                    } catch (e: Exception) {
                        resolveBridge(callId, null, e.message ?: "Failed to inject files")
                    }
                }.start()
            }

            "scripting.executeScript" -> {
                val code = payload.optString("code", "null")
                mainHandler.post {
                    val wrapped = """
                        (function() {
                            Promise.resolve().then(function() {
                                return ($code);
                            }).then(function(val) {
                                window.__FlowPageBridge.onScriptResult(
                                    ${JSONObject.quote(callId)},
                                    JSON.stringify(val === undefined ? null : val),
                                    null
                                );
                            }).catch(function(e) {
                                window.__FlowPageBridge.onScriptResult(
                                    ${JSONObject.quote(callId)},
                                    null,
                                    String(e && e.message ? e.message : e)
                                );
                            });
                        })();
                    """.trimIndent()
                    flowWebView.evaluateJavascript(wrapped, null)
                }
            }

            "antigem.writeFile" -> Thread {
                try {
                    val file = resolvePath(payload.getString("path"))
                    val data = payload.getString("data")
                    val append = payload.optBoolean("append", false)
                    val encoding = payload.optString("encoding", "utf8")
                    if (encoding == "base64") {
                        val bytes = Base64.decode(data, Base64.DEFAULT)
                        file.outputStream().use { out ->
                            if (append && file.exists()) {
                                val existing = file.readBytes()
                                out.write(existing)
                            }
                            out.write(bytes)
                        }
                    } else {
                        if (append) file.appendText(data) else file.writeText(data)
                    }
                    resolveBridge(callId, JSONObject().put("path", file.absolutePath).toString(), null)
                } catch (e: Exception) {
                    resolveBridge(callId, null, e.message)
                }
            }.start()

            "antigem.readFile" -> Thread {
                try {
                    val file = resolvePath(payload.getString("path"))
                    val encoding = payload.optString("encoding", "utf8")
                    val out = if (encoding == "base64") {
                        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    } else {
                        file.readText()
                    }
                    resolveBridge(callId, JSONObject.quote(out), null)
                } catch (e: Exception) {
                    resolveBridge(callId, null, e.message)
                }
            }.start()

            "antigem.stat" -> {
                val file = resolvePath(payload.getString("path"))
                val res = JSONObject()
                    .put("exists", file.exists())
                    .put("path", file.absolutePath)
                    .put("size", if (file.exists()) file.length() else 0)
                resolveBridge(callId, res.toString(), null)
            }

            "antigem.listFiles" -> {
                val dir = resolvePath(payload.optString("path", ""))
                val arr = JSONArray()
                dir.listFiles()?.forEach { arr.put(it.absolutePath) }
                resolveBridge(callId, arr.toString(), null)
            }

            "antigem.automation" -> {
                if (payload.has("tap")) {
                    val tap = payload.getJSONObject("tap")
                    val fx = tap.optDouble("fx", 0.5).toFloat()
                    val fy = tap.optDouble("fy", 0.5).toFloat()
                    mainHandler.post {
                        val w = flowWebView.width.coerceAtLeast(1)
                        val h = flowWebView.height.coerceAtLeast(1)
                        val x = fx * w
                        val y = fy * h
                        val downTime = SystemClock.uptimeMillis()
                        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
                        val up = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, x, y, 0)
                        flowWebView.dispatchTouchEvent(down)
                        flowWebView.dispatchTouchEvent(up)
                        down.recycle()
                        up.recycle()
                        resolveBridge(callId, "{}", null)
                    }
                } else {
                    resolveBridge(callId, "{}", null)
                }
            }

            "antigem.download" -> Thread {
                try {
                    val urlStr = payload.getString("url")
                    val dest = resolvePath(payload.optString("path", "download_${System.currentTimeMillis()}"))
                    val reuse = payload.optBoolean("reuse", false)
                    if (reuse && dest.exists() && dest.length() > 0) {
                        resolveBridge(callId, JSONObject().put("path", dest.absolutePath).toString(), null)
                        return@Thread
                    }
                    val conn = URL(urlStr).openConnection() as HttpURLConnection
                    val cookie = CookieManager.getInstance().getCookie(urlStr)
                    if (!cookie.isNullOrEmpty()) {
                        conn.setRequestProperty("Cookie", cookie)
                    }
                    conn.connect()
                    conn.inputStream.use { input ->
                        dest.outputStream().use { output -> input.copyTo(output) }
                    }
                    resolveBridge(callId, JSONObject().put("path", dest.absolutePath).toString(), null)
                } catch (e: Exception) {
                    resolveBridge(callId, null, e.message)
                }
            }.start()

            else -> resolveBridge(callId, "{}", null)
        }
    }

    private fun resolveBridge(callId: String, resultJson: String?, errorMsg: String?) {
        val resArg = if (resultJson != null) JSONObject.quote(resultJson) else "null"
        val errArg = if (errorMsg != null) JSONObject.quote(errorMsg) else "null"
        mainHandler.post {
            extensionWebView.evaluateJavascript(
                "window.__resolveBridgeCall(${JSONObject.quote(callId)}, $resArg, $errArg);",
                null
            )
        }
    }

    suspend fun callTool(tool: String, args: JSONObject = JSONObject()): JSONObject {
        if (!isExtensionReady) {
            return JSONObject().put("isError", true).put("error", "Flow extension is still loading")
        }
        val reqId = UUID.randomUUID().toString().take(8)
        val deferred = CompletableDeferred<JSONObject>()
        pendingTools[reqId] = deferred

        mainHandler.post {
            val js = "window.__dispatchMcpTool(${JSONObject.quote(reqId)}, ${JSONObject.quote(tool)}, ${JSONObject.quote(args.toString())});"
            extensionWebView.evaluateJavascript(js, null)
        }

        return withTimeout(65_000L) { deferred.await() }
    }
}
