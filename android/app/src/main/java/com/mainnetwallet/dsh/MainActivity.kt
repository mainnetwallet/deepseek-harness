package com.mainnetwallet.dsh

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/** Hosts the Web UI in a WebView and shows setup / error status until the local server is ready. */
class MainActivity : Activity(), ServerState.Listener {
    private companion object {
        const val REQ_FILE = 1001
        const val PREFS = "dsh"
        const val PREF_BATTERY_ASKED = "battery_asked"
    }

    private lateinit var web: WebView
    private lateinit var panel: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var messageView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var logView: TextView
    private lateinit var actionButton: Button

    private var loadedUrl: String? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        ServerState.addListener(this)
        ServerService.start(this)
        onChange()
    }

    override fun onDestroy() {
        ServerState.removeListener(this)
        web.destroy()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.visibility == View.VISIBLE && web.canGoBack()) {
            web.goBack()
        } else {
            // Keep the server running in the background.
            moveTaskToBack(true)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        } else {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    // ---- state -> UI ----

    override fun onChange() {
        when (ServerState.phase) {
            ServerState.Phase.RUNNING -> showWeb(ServerState.url)
            ServerState.Phase.INSTALLING -> showPanel(
                "Setting up", ServerState.message, ServerState.progress, null,
            )
            ServerState.Phase.STARTING -> showPanel(
                "Starting the server", ServerState.message, -1, null,
            )
            ServerState.Phase.ERROR -> showPanel(
                "Something went wrong", ServerState.message, null, "Try again",
            )
            ServerState.Phase.IDLE -> showPanel(
                "Server is not running", "", null, "Start server",
            )
        }
        logView.text = ServerState.logTail()
    }

    private fun showWeb(url: String?) {
        if (url == null) return
        panel.visibility = View.GONE
        web.visibility = View.VISIBLE
        if (loadedUrl != url) {
            loadedUrl = url
            web.loadUrl(url)
        }
        askForBatteryExemptionOnce()
    }

    /**
     * @param progress 0..100 for a determinate bar, -1 for an indeterminate one, null to hide the bar
     * @param buttonLabel null to hide the button
     */
    private fun showPanel(title: String, message: String, progress: Int?, buttonLabel: String?) {
        web.visibility = View.GONE
        loadedUrl = null
        panel.visibility = View.VISIBLE
        titleView.text = title
        messageView.text = message
        if (progress == null) {
            progressBar.visibility = View.GONE
        } else {
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = progress < 0
            if (progress >= 0) progressBar.progress = progress
        }
        if (buttonLabel == null) {
            actionButton.visibility = View.GONE
        } else {
            actionButton.visibility = View.VISIBLE
            actionButton.text = buttonLabel
        }
    }

    private fun askForBatteryExemptionOnce() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(PREF_BATTERY_ASKED, false)) return
        prefs.edit().putBoolean(PREF_BATTERY_ASKED, true).apply()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            }
        } catch (e: Exception) {
            // Some vendors remove this screen; the foreground service still works without it.
        }
    }

    // ---- UI construction (no layout XML on purpose) ----

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#101522"))

        web = WebView(this)
        web.visibility = View.GONE
        configureWebView(web)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.gravity = Gravity.CENTER_VERTICAL
        panel.setPadding(dp(24), dp(24), dp(24), dp(24))

        titleView = TextView(this)
        titleView.setTextColor(Color.WHITE)
        titleView.textSize = 22f
        panel.addView(titleView)

        messageView = TextView(this)
        messageView.setTextColor(Color.parseColor("#C5CBE0"))
        messageView.textSize = 15f
        messageView.setPadding(0, dp(8), 0, dp(12))
        panel.addView(messageView)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progressBar.max = 100
        panel.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        actionButton = Button(this)
        actionButton.setOnClickListener { ServerService.start(this) }
        panel.addView(actionButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        logView = TextView(this)
        logView.setTextColor(Color.parseColor("#8E97B5"))
        logView.textSize = 11f
        logView.typeface = android.graphics.Typeface.MONOSPACE
        logView.setTextIsSelectable(true)
        val scroll = ScrollView(this)
        scroll.addView(logView)
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // Small draggable button that opens the local model screen.
        val models = TextView(this)
        models.text = "Local models"
        models.textSize = 12f
        models.setTextColor(Color.WHITE)
        models.setPadding(dp(12), dp(8), dp(12), dp(8))
        models.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.parseColor("#E64D6BFE"))
            cornerRadius = dp(18).toFloat()
        }
        var downY = 0f
        var startY = 0f
        var moved = false
        models.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY
                    startY = v.translationY
                    moved = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawY - downY) > dp(8)) moved = true
                    if (moved) v.translationY = startY + e.rawY - downY
                }
                android.view.MotionEvent.ACTION_UP -> if (!moved) v.performClick()
            }
            true
        }
        models.setOnClickListener { startActivity(Intent(this, ModelsActivity::class.java)) }
        root.addView(models, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))

        setContentView(root)
    }

    private fun configureWebView(w: WebView) {
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = false
        s.allowContentAccess = true
        CookieManager.getInstance().setAcceptCookie(true)

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host
                if (host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]") return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    true
                } catch (e: Exception) {
                    false
                }
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?,
            ): Boolean {
                if (filePathCallback == null || fileChooserParams == null) return false
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                return try {
                    startActivityForResult(fileChooserParams.createIntent(), REQ_FILE)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }
    }
}
