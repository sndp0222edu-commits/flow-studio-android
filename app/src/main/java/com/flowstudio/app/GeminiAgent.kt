package com.flowstudio.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiAgent(
    private val flowBridge: FlowBridge,
    private val onToolLog: (String) -> Unit
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val history = JSONArray()

    private fun toolDeclarations(): JSONArray {
        return JSONArray().apply {
            put(toolDecl("flow_status", "Check Google Flow login status, account, credits, and active project.", JSONObject()))
            put(toolDecl("flow_list_projects", "List the user's Google Flow projects.", JSONObject().apply {
                put("limit", JSONObject().put("type", "INTEGER").put("description", "Max projects (default 20)"))
            }))
            put(toolDecl("flow_create_project", "Create and open a new Google Flow project.", JSONObject().apply {
                put("title", JSONObject().put("type", "STRING").put("description", "Project title"))
            }))
            put(toolDecl("flow_generate_image", "Generate image(s) in Google Flow.", JSONObject().apply {
                put("prompt", JSONObject().put("type", "STRING").put("description", "Image prompt"))
                put("model", JSONObject().put("type", "STRING").put("description", "Nano Banana 2.1, Nano Banana Pro, or Nano Banana 2 Lite"))
                put("aspect_ratio", JSONObject().put("type", "STRING").put("description", "16:9, 9:16, 1:1, 4:3, or 3:4"))
                put("count", JSONObject().put("type", "INTEGER").put("description", "1 to 4"))
            }, listOf("prompt")))
            put(toolDecl("flow_generate_video", "Generate a video in Google Flow.", JSONObject().apply {
                put("prompt", JSONObject().put("type", "STRING").put("description", "Video prompt"))
                put("model", JSONObject().put("type", "STRING").put("description", "Omni 1.1 Flash, Veo 3.1 - Lite, Veo 3.1 - Fast, or Veo 3.1 - Quality"))
                put("aspect_ratio", JSONObject().put("type", "STRING").put("description", "16:9 or 9:16"))
                put("duration", JSONObject().put("type", "INTEGER").put("description", "4, 6, 8, or 10 for Omni; 8 for Veo"))
            }, listOf("prompt")))
            put(toolDecl("flow_get_job", "Check status of a Flow generation job by job_id.", JSONObject().apply {
                put("job_id", JSONObject().put("type", "STRING").put("description", "Job ID"))
            }, listOf("job_id")))
            put(toolDecl("flow_list_media", "List generated media in the current Flow project.", JSONObject()))
        }
    }

    private fun toolDecl(
        name: String,
        description: String,
        props: JSONObject,
        required: List<String> = emptyList()
    ): JSONObject {
        val params = JSONObject()
            .put("type", "OBJECT")
            .put("properties", props)
        if (required.isNotEmpty()) {
            params.put("required", JSONArray(required))
        }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", params)
    }

    suspend fun chat(userMessage: String, apiKey: String): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext "No Gemini API key is configured. Either switch to 'Gemini Web' above (uses your Google login) or add a key in Settings / GitHub Secrets."
        }

        history.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
        )

        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put(
                    "text",
                    "You are Flow Studio AI, an Antigravity-style assistant inside an Android app. " +
                        "You help the user create images and videos on Google Flow using the flow_* tools. " +
                        "Always check flow_status first if you are unsure whether the user is signed in."
                )
            )
        )

        val toolsPayload = JSONArray().put(
            JSONObject().put("functionDeclarations", toolDeclarations())
        )

        repeat(8) {
            val bodyJson = JSONObject()
                .put("system_instruction", systemInstruction)
                .put("contents", history)
                .put("tools", toolsPayload)

            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val respStr = http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext "Gemini API error (${resp.code}): $raw"
                }
                raw
            }

            val respObj = JSONObject(respStr)
            val candidate = respObj.optJSONArray("candidates")?.optJSONObject(0)
                ?: return@withContext "No response from Gemini."
            val content = candidate.getJSONObject("content")
            history.put(content)

            val parts = content.optJSONArray("parts") ?: JSONArray()
            val functionCalls = mutableListOf<JSONObject>()
            val textParts = mutableListOf<String>()

            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.has("functionCall")) {
                    functionCalls.add(part.getJSONObject("functionCall"))
                } else if (part.has("text")) {
                    textParts.add(part.getString("text"))
                }
            }

            if (functionCalls.isEmpty()) {
                return@withContext textParts.joinToString("\n").ifBlank { "(Empty response)" }
            }

            val fnResponses = JSONArray()
            for (fc in functionCalls) {
                val name = fc.getString("name")
                val args = fc.optJSONObject("args") ?: JSONObject()
                withContext(Dispatchers.Main) {
                    onToolLog("Running $name...")
                }
                val toolResult = flowBridge.callTool(name, args)
                fnResponses.put(
                    JSONObject().put(
                        "functionResponse",
                        JSONObject()
                            .put("name", name)
                            .put("response", JSONObject().put("result", toolResult))
                    )
                )
            }

            history.put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", fnResponses)
            )
        }

        "Reached maximum tool-calling steps."
    }
}
