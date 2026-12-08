package com.flowstudio.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.webkit.WebViewAssetLoader
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var flowWebView: WebView
    private lateinit var extensionWebView: WebView
    private lateinit var geminiWebView: WebView
    private lateinit var studioContainer: ScrollView
    private lateinit var agentContainer: LinearLayout
    private lateinit var tvExtStatus: TextView
    private lateinit var tvStudioOutput: TextView

    private lateinit var flowBridge: FlowBridge
    private lateinit var geminiAgent: GeminiAgent
    private lateinit var chatAdapter: ChatAdapter
    private val chatMessages = mutableListOf<ChatMessage>()

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var isGeminiWebMode = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        fileUploadCallback?.onReceiveValue(uris)
        fileUploadCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        flowWebView = findViewById(R.id.flowWebView)
        geminiWebView = findViewById(R.id.geminiWebView)
        studioContainer = findViewById(R.id.studioContainer)
        agentContainer = findViewById(R.id.agentContainer)
        tvExtStatus = findViewById(R.id.tvExtStatus)
        tvStudioOutput = findViewById(R.id.tvStudioOutput)

        extensionWebView = WebView(this)
        flowBridge = FlowBridge(this, flowWebView, extensionWebView) { ready ->
            tvExtStatus.text = if (ready) "Plugin: Ready" else "Plugin: Loading"
            tvExtStatus.setTextColor(if (ready) 0xFF81C995.toInt() else 0xFF9AA0A6.toInt())
        }

        setupFlowWebView()
        setupExtensionWebView()
        setupGeminiWebView()
        setupStudioControls()
        setupAgentChat()
        setupNavigation()

        findViewById<ImageButton>(R.id.btnReload).setOnClickListener {
            when {
                flowWebView.visibility == View.VISIBLE -> flowWebView.reload()
                geminiWebView.visibility == View.VISIBLE -> geminiWebView.reload()
                else -> extensionWebView.reload()
            }
        }

        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener {
            showSettingsDialog()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureBrowserWebView(webView: WebView) {
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Remove "; wv" so Google Sign-In works cleanly in WebView
            userAgentString = userAgentString.replace("; wv", "")
        }
    }

    private fun setupFlowWebView() {
        configureBrowserWebView(flowWebView)
        flowWebView.addJavascriptInterface(flowBridge, "__FlowPageBridge")
        flowWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }
        }
        flowWebView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }
        flowWebView.loadUrl("https://labs.google/fx/tools/flow")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupExtensionWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        extensionWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
        }
        extensionWebView.addJavascriptInterface(flowBridge, "AndroidBridge")
        extensionWebView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }
        }
        extensionWebView.loadUrl("https://appassets.androidplatform.net/assets/flow-extension/runner.html")
    }

    private fun setupGeminiWebView() {
        configureBrowserWebView(geminiWebView)
        geminiWebView.webViewClient = WebViewClient()
        geminiWebView.loadUrl("https://gemini.google.com")
    }

    private fun setupStudioControls() {
        val spImageModel = findViewById<Spinner>(R.id.spImageModel)
        val spImageAspect = findViewById<Spinner>(R.id.spImageAspect)
        val spVideoModel = findViewById<Spinner>(R.id.spVideoModel)
        val spVideoAspect = findViewById<Spinner>(R.id.spVideoAspect)

        spImageModel.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("Nano Banana 2.1", "Nano Banana Pro", "Nano Banana 2 Lite")
        )
        spImageAspect.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("16:9", "9:16", "1:1", "4:3", "3:4")
        )
        spVideoModel.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("Omni 1.1 Flash", "Veo 3.1 - Lite", "Veo 3.1 - Fast", "Veo 3.1 - Quality")
        )
        spVideoAspect.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("16:9", "9:16")
        )

        findViewById<Button>(R.id.btnCheckStatus).setOnClickListener {
            runStudioTool("flow_status", JSONObject())
        }
        findViewById<Button>(R.id.btnListProjects).setOnClickListener {
            runStudioTool("flow_list_projects", JSONObject().put("limit", 15))
        }
        findViewById<Button>(R.id.btnGenImage).setOnClickListener {
            val prompt = findViewById<EditText>(R.id.etImagePrompt).text.toString().trim()
            if (prompt.isEmpty()) {
                tvStudioOutput.text = "Please enter an image prompt."
                return@setOnClickListener
            }
            val args = JSONObject()
                .put("prompt", prompt)
                .put("model", spImageModel.selectedItem.toString())
                .put("aspect_ratio", spImageAspect.selectedItem.toString())
                .put("count", 1)
            runStudioTool("flow_generate_image", args)
        }
        findViewById<Button>(R.id.btnGenVideo).setOnClickListener {
            val prompt = findViewById<EditText>(R.id.etVideoPrompt).text.toString().trim()
            if (prompt.isEmpty()) {
                tvStudioOutput.text = "Please enter a video prompt."
                return@setOnClickListener
            }
            val args = JSONObject()
                .put("prompt", prompt)
                .put("model", spVideoModel.selectedItem.toString())
                .put("aspect_ratio", spVideoAspect.selectedItem.toString())
                .put("duration", 8)
            runStudioTool("flow_generate_video", args)
        }
    }

    private fun runStudioTool(tool: String, args: JSONObject) {
        tvStudioOutput.text = "Running $tool..."
        lifecycleScope.launch {
            val res = try {
                flowBridge.callTool(tool, args)
            } catch (e: Exception) {
                JSONObject().put("error", e.message)
            }
            tvStudioOutput.text = res.toString(2)
        }
    }

    private fun setupAgentChat() {
        val rvChat = findViewById<RecyclerView>(R.id.rvChat)
        val etChatInput = findViewById<EditText>(R.id.etChatInput)
        val btnSendChat = findViewById<Button>(R.id.btnSendChat)
        val btnToggle = findViewById<Button>(R.id.btnToggleGeminiWeb)
        val tvAgentMode = findViewById<TextView>(R.id.tvAgentMode)
        val agentChatLayout = findViewById<LinearLayout>(R.id.agentChatLayout)

        chatAdapter = ChatAdapter(chatMessages)
        rvChat.layoutManager = LinearLayoutManager(this)
        rvChat.adapter = chatAdapter

        geminiAgent = GeminiAgent(flowBridge) { log ->
            chatAdapter.addMessage(ChatMessage("Tool", log))
            rvChat.scrollToPosition(chatMessages.size - 1)
        }

        val initialKey = getActiveGeminiKey()
        if (initialKey.isBlank()) {
            chatAdapter.addMessage(
                ChatMessage(
                    "System",
                    "Tip: Sign in on the Flow tab first. To use AI Agent mode without an API key, tap 'Switch to Gemini Web' above (uses your Google login), or set a Gemini API key in Settings."
                )
            )
        } else {
            chatAdapter.addMessage(
                ChatMessage("Flow AI", "Ready! Ask me to check Flow status, create projects, or generate images & videos.")
            )
        }

        btnToggle.setOnClickListener {
            isGeminiWebMode = !isGeminiWebMode
            if (isGeminiWebMode) {
                agentChatLayout.visibility = View.GONE
                geminiWebView.visibility = View.VISIBLE
                tvAgentMode.text = "Gemini Web (Google Login)"
                btnToggle.text = "Switch to AI Agent"
            } else {
                geminiWebView.visibility = View.GONE
                agentChatLayout.visibility = View.VISIBLE
                tvAgentMode.text = "Agent Mode"
                btnToggle.text = "Switch to Gemini Web"
            }
        }

        btnSendChat.setOnClickListener {
            val text = etChatInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            etChatInput.setText("")
            chatAdapter.addMessage(ChatMessage("You", text))
            rvChat.scrollToPosition(chatMessages.size - 1)

            btnSendChat.isEnabled = false
            lifecycleScope.launch {
                val reply = geminiAgent.chat(text, getActiveGeminiKey())
                chatAdapter.addMessage(ChatMessage("Flow AI", reply))
                rvChat.scrollToPosition(chatMessages.size - 1)
                btnSendChat.isEnabled = true
            }
        }
    }

    private fun setupNavigation() {
        val bottomNav = findViewById<BottomNavigationView>(R.id.bottomNav)
        bottomNav.setOnItemSelectedListener { item ->
            flowWebView.visibility = if (item.itemId == R.id.nav_flow) View.VISIBLE else View.GONE
            studioContainer.visibility = if (item.itemId == R.id.nav_studio) View.VISIBLE else View.GONE
            agentContainer.visibility = if (item.itemId == R.id.nav_agent) View.VISIBLE else View.GONE
            true
        }
    }

    private fun getActiveGeminiKey(): String {
        val prefs = getSharedPreferences("flow_studio_prefs", MODE_PRIVATE)
        val saved = prefs.getString("gemini_api_key", "").orEmpty().trim()
        return saved.ifEmpty { BuildConfig.GEMINI_API_KEY }
    }

    private fun showSettingsDialog() {
        val prefs = getSharedPreferences("flow_studio_prefs", MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "Optional Gemini API key (leave blank to use built-in)"
            setText(prefs.getString("gemini_api_key", ""))
        }

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setMessage("End-users sign in with Google directly on the Flow tab. Developer can optionally set a Gemini API key here or via GitHub Secrets.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString("gemini_api_key", input.text.toString().trim()).apply()
            }
            .setNeutralButton("Clear Cookies") { _, _ ->
                CookieManager.getInstance().removeAllCookies(null)
                flowWebView.reload()
                geminiWebView.reload()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (flowWebView.visibility == View.VISIBLE && flowWebView.canGoBack()) {
            flowWebView.goBack()
        } else if (geminiWebView.visibility == View.VISIBLE && geminiWebView.canGoBack()) {
            geminiWebView.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
