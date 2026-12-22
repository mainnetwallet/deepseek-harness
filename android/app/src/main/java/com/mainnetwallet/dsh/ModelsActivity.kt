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
import java.io.File
import android.widget.TextView
import java.util.Locale

/** Download, import, start and delete on-device models. */
class ModelsActivity : Activity() {
    private companion object {
        const val REQ_IMPORT = 2001
        val SUGGESTED = listOf("Qwen2.5-Coder-7B-Instruct GGUF", "Qwen3-8B GGUF", "Qwen3-4B GGUF")
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var progressCard: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var cancelButton: Button
    private lateinit var mine: LinearLayout
    private lateinit var problem: TextView
    private lateinit var hub: LinearLayout
    private lateinit var results: LinearLayout
    private lateinit var search: EditText
    private var shown = ""
    @Volatile private var polling = false

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = column().apply { setPadding(dp(16), dp(24), dp(16), dp(32)) }
        page.addView(text("Local models", 24f))
        page.addView(text("One model runs at a time. Picking one in the chat's model menu starts it.", 13f, "#8E97B5"))

        problem = text("", 12f, "#FF8A8A").apply {
            background = rounded("#1A2133")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        page.addView(problem, spaced())

        mine = column()
        page.addView(mine)

        progressCard = column().apply {
            background = rounded("#1A2133")
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        progressText = text("", 13f)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        cancelButton = button("Cancel") { ModelStore.cancel() }
        progressCard.addView(progressText)
        progressCard.addView(progress)
        progressCard.addView(cancelButton)
        page.addView(progressCard, spaced())

        hub = column().apply { visibility = View.GONE }
        page.addView(button("Add from Hugging Face") {
            hub.visibility = if (hub.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }, spaced())
        page.addView(hub)
        page.addView(button("Import a .gguf file") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            startActivityForResult(i, REQ_IMPORT)
        })

        search = EditText(this).apply {
            hint = "Model name or owner/repo"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E97B5"))
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> runSearch(); true }
        }
        hub.addView(search)
        hub.addView(button("Search") { runSearch() })
        results = column()
        SUGGESTED.forEach { s -> results.addView(row(s, "Suggested for 12 GB phones") { search.setText(s); runSearch() }, spaced()) }
        hub.addView(results)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#101522"))
            addView(page)
        })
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
        val busy = ModelStore.busy
        progressCard.visibility = if (busy || ModelStore.error.isNotEmpty()) View.VISIBLE else View.GONE
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        cancelButton.visibility = progress.visibility
        progressText.text = if (busy) "${ModelStore.label}\n${gb(ModelStore.done)} of ${gb(ModelStore.total)}" else ModelStore.error
        if (ModelStore.total > 0) progress.progress = (ModelStore.done * 1000 / ModelStore.total).toInt()

        if (polling) return
        polling = true
        val app = applicationContext
        Thread {
            val states = LlamaServer.states(app)
            handler.post {
                showProblem(states)
                showMine(states)
                polling = false
            }
        }.start()
    }

    private fun showProblem(states: Map<String, LlamaServer.State>) {
        val message = LlamaServer.error.ifEmpty {
            if (LlamaServer.State.FAILED in states.values) "The model failed to load\n${LlamaServer.logTail()}" else ""
        }
        problem.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        // Setting the same text again would drop the user's selection.
        if (problem.text.toString() != message) problem.text = message
    }

    private fun showMine(states: Map<String, LlamaServer.State>) {
        val models = ModelStore.list(this)
        fun stateOf(f: File): LlamaServer.State {
            val state = states[LlamaServer.id(f)] ?: LlamaServer.State.STOPPED
            val starting = LlamaServer.pending == LlamaServer.id(f) && state != LlamaServer.State.READY
            return if (starting) LlamaServer.State.LOADING else state
        }
        val snapshot = models.joinToString { "${it.name}=${stateOf(it)}" }
        if (snapshot == shown && mine.childCount > 0) return
        shown = snapshot
        mine.removeAllViews()
        if (models.isEmpty()) mine.addView(text("Nothing yet. Import a file or download one below.", 13f, "#8E97B5"), spaced())
        for (f in models) mine.addView(card(f, stateOf(f)), spaced())
    }

    private fun card(f: File, state: LlamaServer.State) = column().apply {
        val app = applicationContext
        val size = ModelStore.parts(f).sumOf { it.length() }
        val label = when (state) {
            LlamaServer.State.STOPPED -> "Stopped"
            LlamaServer.State.LOADING -> "Loading…"
            LlamaServer.State.READY -> "Running"
            LlamaServer.State.FAILED -> "Failed to load"
        }
        background = rounded("#1A2133")
        setPadding(dp(14), dp(12), dp(14), dp(8))
        addView(text(ModelStore.displayName(f), 15f))
        addView(text("${gb(size)}, $label", 12f, if (state == LlamaServer.State.READY) "#6EDC8C" else "#8E97B5"))
        val actions = LinearLayout(this@ModelsActivity)
        val active = state == LlamaServer.State.READY || state == LlamaServer.State.LOADING
        actions.addView(button(if (active) "Stop" else "Run") {
            if (active) Thread { LlamaServer.unload(app, f) }.start()
            else confirmRam(size) { LlamaServer.select(app, LlamaServer.PROVIDER, LlamaServer.id(f)) }
        })
        actions.addView(button("Delete") {
            AlertDialog.Builder(this@ModelsActivity).setMessage("Delete ${ModelStore.displayName(f)}?")
                .setPositiveButton("Delete") { _, _ ->
                    Thread {
                        LlamaServer.unload(app, f)
                        ModelStore.parts(f).forEach { it.delete() }
                        LlamaServer.sync(app)
                    }.start()
                }.setNegativeButton("Keep", null).show()
        })
        addView(actions)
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
