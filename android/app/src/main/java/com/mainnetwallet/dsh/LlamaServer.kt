package com.mainnetwallet.dsh

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Runs llama.cpp's OpenAI-compatible server (natively, outside proot) for one local model at a time. */
object LlamaServer {
    const val PORT = 8089
    const val CONTEXT = 16384

    enum class State { STOPPED, LOADING, READY, FAILED }

    @Volatile var state = State.STOPPED
        private set
    @Volatile var model: String? = null
        private set
    @Volatile var error = ""
        private set
    private var process: Process? = null

    /** Random per-install key, so other apps on the phone cannot use the server. */
    fun apiKey(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("dsh", Context.MODE_PRIVATE)
        return prefs.getString("local_key", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("local_key", it).commit() }
    }

    @Synchronized
    fun start(ctx: Context, file: File) {
        stop()
        model = file.name
        val binary = File(ctx.applicationInfo.nativeLibraryDir, "libllama-server.so")
        val pb = ProcessBuilder(
            binary.path, "-m", file.path, "--alias", "local",
            "--host", "127.0.0.1", "--port", PORT.toString(),
            "-c", CONTEXT.toString(), "-np", "1", "-t", "4", "--jinja",
        ).redirectErrorStream(true)
        // Passed through the environment so the key does not show up in the command line.
        pb.environment()["LLAMA_API_KEY"] = apiKey(ctx)
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            state = State.FAILED
            error = e.message ?: "Could not start llama-server"
            return
        }
        process = proc
        state = State.LOADING
        error = ""
        val tail = ArrayDeque<String>()
        Thread {
            try {
                proc.inputStream.bufferedReader().forEachLine {
                    synchronized(tail) { tail.addLast(it); if (tail.size > 8) tail.removeFirst() }
                }
            } catch (e: Exception) {
            }
            val code = proc.waitFor()
            synchronized(this) {
                if (process === proc) {
                    process = null
                    state = State.FAILED
                    error = "Model stopped (code $code)\n" + synchronized(tail) { tail.joinToString("\n") }
                }
            }
        }.start()
        Thread {
            while (process === proc && state == State.LOADING) {
                try {
                    val c = URL("http://127.0.0.1:$PORT/health").openConnection() as HttpURLConnection
                    c.connectTimeout = 1000
                    c.readTimeout = 1000
                    if (c.responseCode == 200) synchronized(this) { if (process === proc) state = State.READY }
                    c.disconnect()
                } catch (e: Exception) {
                }
                Thread.sleep(1000)
            }
        }.start()
    }

    @Synchronized
    fun stop() {
        val p = process
        process = null
        state = State.STOPPED
        model = null
        if (p != null) {
            p.destroy()
            try {
                p.waitFor()
            } catch (e: InterruptedException) {
            }
        }
    }
}
