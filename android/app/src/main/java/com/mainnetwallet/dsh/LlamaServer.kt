package com.mainnetwallet.dsh

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Runs llama.cpp's OpenAI-compatible server natively in router mode. Every downloaded model is listed,
 * one is kept in RAM at a time, and a chat request for another one swaps it in.
 */
object LlamaServer {
    const val PORT = 8089
    const val CONTEXT = 16384
    private const val MARKER = "# managed by dsh-android: on-device model"

    enum class State { STOPPED, LOADING, READY, FAILED }

    private var process: Process? = null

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
        val proc = runCatching { pb.start() }.getOrNull() ?: return
        process = proc
        // Drain the output so the server never blocks on a full pipe.
        Thread { runCatching { proc.inputStream.bufferedReader().forEachLine { } } }.start()
    }

    private fun running(p: Process) = try {
        p.exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    private fun request(ctx: Context, path: String, body: String? = null): String {
        val c = URL("http://127.0.0.1:$PORT$path").openConnection() as HttpURLConnection
        c.connectTimeout = 2000
        c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer ${apiKey(ctx)}")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        check(c.responseCode == 200) { "Local server returned ${c.responseCode}" }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    /** State of each model by id; empty while the server is not reachable. */
    fun states(ctx: Context): Map<String, State> = runCatching {
        val data = JSONObject(request(ctx, "/models")).getJSONArray("data")
        (0 until data.length()).associate { i ->
            val model = data.getJSONObject(i)
            val status = model.getJSONObject("status")
            model.getString("id") to when {
                status.optBoolean("failed") -> State.FAILED
                status.getString("value") == "loading" -> State.LOADING
                status.getString("value") == "unloaded" -> State.STOPPED
                else -> State.READY
            }
        }
    }.getOrDefault(emptyMap())

    fun load(ctx: Context, file: File) {
        sync(ctx)
        // A freshly started server needs a moment before it accepts requests.
        var tries = 0
        while (tries++ < 20 && runCatching { request(ctx, "/health") }.isFailure) Thread.sleep(500)
        runCatching { request(ctx, "/models/load", JSONObject().put("model", id(file)).toString()) }
    }

    fun unload(ctx: Context, file: File) {
        runCatching { request(ctx, "/models/unload?wait=1", JSONObject().put("model", id(file)).toString()) }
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
            |        provider: local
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
