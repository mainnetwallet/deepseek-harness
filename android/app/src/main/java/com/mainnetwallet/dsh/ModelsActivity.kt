package com.mainnetwallet.dsh

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/** Download, import, start and delete on-device models. */
class ModelsActivity : Activity() {
    private companion object {
        const val REQ_IMPORT = 2001
        val SUGGESTED = listOf("Qwen2.5-Coder-7B-Instruct GGUF", "Qwen3-8B GGUF", "Qwen3-4B GGUF")
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var stopButton: Button
    private lateinit var progressText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var cancelButton: Button
    private lateinit var mine: LinearLayout
    private lateinit var results: LinearLayout
    private lateinit var search: EditText
    private var wasBusy = false

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = column().apply { setPadding(dp(16), dp(24), dp(16), dp(32)) }
        page.addView(text("Local models", 24f))

        val card = column().apply {
            background = rounded("#1A2133")
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        status = text("", 14f)
        card.addView(status)
        stopButton = button("Stop model") { Thread { LlamaServer.stop() }.start() }
        card.addView(stopButton)
        page.addView(card, spaced())

        progressText = text("", 13f, "#8E97B5")
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        cancelButton = button("Cancel") { ModelStore.cancel() }
        page.addView(progressText, spaced())
        page.addView(progress)
        page.addView(cancelButton)

        page.addView(text("On this phone", 18f), spaced())
        mine = column()
        page.addView(mine)
        page.addView(button("Import a .gguf file") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            startActivityForResult(i, REQ_IMPORT)
        })

        page.addView(text("Download from Hugging Face", 18f), spaced())
        search = EditText(this).apply {
            hint = "Model name or owner/repo"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E97B5"))
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> runSearch(); true }
        }
        page.addView(search)
        page.addView(button("Search") { runSearch() })
        results = column()
        SUGGESTED.forEach { s -> results.addView(row(s, "Suggested for 12 GB phones") { search.setText(s); runSearch() }, spaced()) }
        page.addView(results)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#101522"))
            addView(page)
        })
        showMine()
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK && uri != null) ModelStore.import(this, uri)
    }

    private fun refresh() {
        val name = LlamaServer.model?.substringAfter("__")
        status.text = when (LlamaServer.state) {
            LlamaServer.State.STOPPED -> "No model is running"
            LlamaServer.State.LOADING -> "Loading $name…"
            LlamaServer.State.READY -> "Ready: $name\nIn chat, pick the model “On-device model”."
            LlamaServer.State.FAILED -> LlamaServer.error
        }
        stopButton.visibility = if (LlamaServer.state in listOf(LlamaServer.State.LOADING, LlamaServer.State.READY)) View.VISIBLE else View.GONE

        val busy = ModelStore.busy
        val show = if (busy) View.VISIBLE else View.GONE
        progress.visibility = show
        cancelButton.visibility = show
        progressText.visibility = if (busy || ModelStore.error.isNotEmpty()) View.VISIBLE else View.GONE
        progressText.text = if (busy) "${ModelStore.label}\n${gb(ModelStore.done)} of ${gb(ModelStore.total)}" else ModelStore.error
        if (ModelStore.total > 0) progress.progress = (ModelStore.done * 1000 / ModelStore.total).toInt()
        if (wasBusy && !busy) showMine()
        wasBusy = busy
    }

    private fun showMine() {
        mine.removeAllViews()
        val models = ModelStore.list(this)
        if (models.isEmpty()) mine.addView(text("Nothing yet. Import a file or download one below.", 13f, "#8E97B5"))
        for (f in models) {
            val size = ModelStore.parts(f).sumOf { it.length() }
            mine.addView(row(f.name.substringAfter("__"), "${gb(size)}. Tap to run, hold to delete.") {
                confirmRam(size) { Thread { LlamaServer.start(applicationContext, f) }.start() }
            }.apply {
                setOnLongClickListener {
                    AlertDialog.Builder(this@ModelsActivity).setMessage("Delete ${f.name.substringAfter("__")}?")
                        .setPositiveButton("Delete") { _, _ ->
                            if (LlamaServer.model == f.name) LlamaServer.stop()
                            ModelStore.parts(f).forEach { it.delete() }
                            showMine()
                        }.setNegativeButton("Keep", null).show()
                    true
                }
            }, spaced())
        }
    }

    private fun totalRam(): Long {
        val info = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return info.totalMem
    }

    private fun confirmRam(size: Long, go: () -> Unit) {
        if (size < totalRam() * 0.55) return go()
        AlertDialog.Builder(this)
            .setMessage("This model (${gb(size)}) is large for this phone. It may be very slow or close the app.")
            .setPositiveButton("Continue") { _, _ -> go() }.setNegativeButton("Cancel", null).show()
    }

    private fun <T> background(work: () -> T, show: (T) -> Unit) {
        results.removeAllViews()
        results.addView(text("Loading…", 13f, "#8E97B5"))
        Thread {
            val r = runCatching(work)
            handler.post {
                results.removeAllViews()
                r.onSuccess(show).onFailure { results.addView(text("Could not load: ${it.message}", 13f, "#FF8A8A")) }
            }
        }.start()
    }

    private fun runSearch() {
        val q = search.text.toString().trim()
        if (q.isEmpty()) return
        // Suggestions end in "GGUF"; the API already filters to GGUF repositories.
        background({ ModelStore.search(q.removeSuffix(" GGUF")) }) { repos ->
            if (repos.isEmpty()) results.addView(text("No GGUF models match. Try a shorter name.", 13f, "#8E97B5"))
            repos.forEach { repo -> results.addView(row(repo, "Show files") { showFiles(repo) }, spaced()) }
        }
    }

    private fun showFiles(repo: String) = background({ ModelStore.files(repo) }) { files ->
        if (files.isEmpty()) results.addView(text("No GGUF files in $repo.", 13f, "#8E97B5"))
        for (m in files) {
            val ratio = m.size.toDouble() / totalRam()
            val fit = when {
                ratio < 0.45 -> "fits well"
                ratio < 0.6 -> "may be slow"
                else -> "too large for this phone"
            }
            results.addView(row(m.name, "${gb(m.size)}, $fit") {
                confirmRam(m.size) { ModelStore.download(applicationContext, m) }
            }, spaced())
        }
    }

    // ---- view helpers ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun gb(b: Long) = String.format(Locale.US, "%.2f GB", b / 1e9)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun spaced() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    private fun rounded(color: String) = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = dp(10).toFloat() }

    private fun text(s: String, size: Float, color: String = "#FFFFFF") = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Color.parseColor(color))
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun row(title: String, detail: String, action: () -> Unit) = column().apply {
        background = rounded("#1A2133")
        setPadding(dp(14), dp(12), dp(14), dp(12))
        addView(text(title, 15f))
        addView(text(detail, 12f, "#8E97B5"))
        setOnClickListener { action() }
    }
}
