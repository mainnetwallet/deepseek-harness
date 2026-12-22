package com.mainnetwallet.dsh

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs llama.cpp's OpenAI-compatible server natively in router mode. Every downloaded model is listed,
 * one is kept in RAM at a time, and a chat request for another one swaps it in.
 */
object LlamaServer {
    const val PORT = 8089
    const val CONTEXT = 16384

    /** Provider name of the on-device models in the harness model menu. */
    const val PROVIDER = "local"
    private const val MARKER = "# managed by dsh-android: on-device model"

    enum class State { STOPPED, LOADING, READY, FAILED }

    @Volatile private var process: Process? = null
    private var drain: Thread? = null

    private val switcher = Executors.newSingleThreadExecutor()
    private val switches = AtomicInteger()

    /** Models the app stopped itself. Stopping one mid-load makes the server report it as failed. */
    private val cancelled: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** The model that Run was tapped for, until the server has taken over reporting its state. */
    @Volatile var pending: String? = null
        private set

    /** Why the last start or load failed; empty when nothing is wrong. */
    @Volatile var error = ""
        private set

    private val recent = ArrayDeque<String>()

    /** The most useful recent server lines: errors if there are any, otherwise the last output. */
    fun logTail(): String = synchronized(recent) {
        recent.filter { " E " in it }.ifEmpty { recent.toList() }.takeLast(8).joinToString("\n")
    }

    /** Random per-install key, so other apps on the phone cannot use the server. */
    fun apiKey(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("dsh", Context.MODE_PRIVATE)
        return prefs.getString("local_key", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("local_key", it).commit() }
    }

    fun id(file: File) = ModelStore.baseName(file).replace(Regex("[^A-Za-z0-9._-]"), "-")

    /** Call after the set of models changes, never on the main thread. */
    @Synchronized
    fun sync(ctx: Context) {
        val models = ModelStore.list(ctx)
        writeProvider(ctx, models)
        if (models.isEmpty()) {
            stop()
            return
        }
        val preset = File(DshPaths(ctx).base, "models.ini")
        preset.writeText("version = 1\n" + models.joinToString("") { "\n[${id(it)}]\nmodel = ${it.path}\n" })
        if (process?.let { running(it) } == true) {
            runCatching { request(ctx, "/models?reload=1") }
            return
        }
        val binary = File(ctx.applicationInfo.nativeLibraryDir, "libllama-server.so")
        val pb = ProcessBuilder(
            binary.path, "--models-preset", preset.path, "--models-max", "1",
            "--host", "127.0.0.1", "--port", PORT.toString(),
            "-c", CONTEXT.toString(), "-np", "1", "-t", "4", "--jinja",
        ).redirectErrorStream(true)
        // Passed through the environment so the key does not show up in the command line.
        pb.environment()["LLAMA_API_KEY"] = apiKey(ctx)
        pb.environment()["LLAMA_CACHE"] = File(DshPaths(ctx).base, "llama-cache").path
        // Android apps start without a usable HOME or /tmp.
        val paths = DshPaths(ctx)
        paths.tmp.mkdirs()
        paths.logs.mkdirs()
        pb.directory(paths.base)
        pb.environment()["HOME"] = paths.base.path
        pb.environment()["TMPDIR"] = paths.tmp.path
        synchronized(recent) { recent.clear() }
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            error = "Could not run llama-server: ${e.message}"
            return
        }
        process = proc
        val log = File(paths.logs, "llama-server.log")
        // Drain the output so the server never blocks on a full pipe, and keep it for diagnosis.
        drain = Thread {
            runCatching {
                log.writeText("")
                proc.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(recent) {
                        recent.addLast(line)
                        if (recent.size > 60) recent.removeFirst()
                    }
                    if (log.length() > 1_000_000) log.writeText("")
                    log.appendText(line + "\n")
                }
            }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            // stop() clears the reference first, so this only reports unexpected exits.
            if (process === proc) error = "llama-server stopped (exit code $code)\n${logTail()}"
        }.also { it.start() }
    }

    private fun running(p: Process) = try {
        p.exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    private fun request(ctx: Context, path: String, body: String? = null): String {
        val c = URL("http://127.0.0.1:$PORT$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 2000
        c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer ${apiKey(ctx)}")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        check(code == 200) {
            "Local server returned $code: ${c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().take(300)}"
        }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    /** State of each model by id; empty while the server is not reachable. */
    fun states(ctx: Context): Map<String, State> = runCatching {
        val data = JSONObject(request(ctx, "/models")).getJSONArray("data")
        (0 until data.length()).associate { i ->
            val model = data.getJSONObject(i)
            val status = model.getJSONObject("status")
            val name = model.getString("id")
            val state = when {
                status.optBoolean("failed") -> if (name in cancelled) State.STOPPED else State.FAILED
                status.getString("value") == "loading" -> State.LOADING
                status.getString("value") == "unloaded" -> State.STOPPED
                else -> State.READY
            }
            // Running again, so a later failure is a real one.
            if (state == State.LOADING || state == State.READY) cancelled.remove(name)
            name to state
        }
    }.getOrDefault(emptyMap())

    /**
     * Applies a model switch: a model of [PROVIDER] is started in place of the running one, and a model of
     * any other provider stops it. Returns at once; of several quick switches only the last one is applied.
     */
    fun select(ctx: Context, provider: String, model: String) {
        val turn = switches.incrementAndGet()
        switcher.execute {
            if (turn != switches.get()) return@execute
            if (provider != PROVIDER) {
                unloadExcept(ctx, null)
                error = ""
            } else {
                ModelStore.list(ctx).firstOrNull { id(it) == model }?.let { load(ctx, it) }
            }
        }
    }

    private fun load(ctx: Context, file: File) {
        pending = id(file)
        cancelled.remove(id(file))
        error = ""
        try {
            sync(ctx)
            waitUntilUp(ctx)
            // Stop the previous model first, so the two are never in memory together.
            unloadExcept(ctx, id(file))
            val state = states(ctx)[id(file)]
            // The server rejects a load request for a model that is already up.
            if (state != State.LOADING && state != State.READY) {
                request(ctx, "/models/load", JSONObject().put("model", id(file)).toString())
            }
            error = ""
        } catch (e: Exception) {
            // Give the output thread a moment to report why the process exited.
            drain?.join(1000)
            if (error.isEmpty()) error = "Could not start the model: ${e.message}\n${logTail()}"
        } finally {
            pending = null
        }
    }

    /** A freshly started server needs a moment before it accepts requests. */
    private fun waitUntilUp(ctx: Context) {
        repeat(60) {
            if (runCatching { request(ctx, "/health") }.isSuccess) return
            check(process?.let { running(it) } == true) { "llama-server is not running" }
            Thread.sleep(500)
        }
        throw IllegalStateException("llama-server did not answer within 30 seconds")
    }

    fun unload(ctx: Context, file: File) = unload(ctx, id(file))

    private fun unload(ctx: Context, model: String) {
        cancelled.add(model)
        runCatching { request(ctx, "/models/unload?wait=1", JSONObject().put("model", model).toString()) }
    }

    private fun unloadExcept(ctx: Context, keep: String?) {
        for ((model, state) in states(ctx)) {
            if (model != keep && (state == State.LOADING || state == State.READY)) unload(ctx, model)
        }
    }

    /**
     * Lists each model in the machine-wide patch, which the server reloads on change. A file the user
     * wrote themselves is left alone.
     */
    private fun writeProvider(ctx: Context, models: List<File>) {
        val file = File(DshPaths(ctx).home, ".dsh/cordis.patch.yml")
        if (file.exists() && !file.readText().startsWith(MARKER)) return
        if (models.isEmpty()) {
            file.delete()
            return
        }
        file.parentFile?.mkdirs()
        val head = """
            |$MARKER
            |- insert:
            |    - id: llm-pi-ai-local
            |      name: '@deepseek-ai/dsh-llm-pi-ai/provider'
            |      config:
            |        provider: $PROVIDER
            |        displayName: On-device
            |        apiKeyEnv: LOCAL_LLM_API_KEY
            |        api: openai-completions
            |        baseURL: http://127.0.0.1:$PORT/v1
            |        compat:
            |          maxTokensField: max_tokens
            |        models:
            |""".trimMargin()
        file.writeText(head + models.joinToString("") {
            "          - id: '${id(it)}'\n" +
                "            name: '${ModelStore.displayName(it).replace("'", "''")}'\n" +
                "            contextWindow: $CONTEXT\n" +
                "            maxTokens: 4096\n"
        })
    }

    @Synchronized
    fun stop() {
        val p = process
        process = null
        if (p != null) {
            p.destroy()
            try {
                p.waitFor()
            } catch (e: InterruptedException) {
            }
        }
    }
}
