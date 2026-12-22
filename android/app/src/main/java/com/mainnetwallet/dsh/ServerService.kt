package com.mainnetwallet.dsh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.BufferedReader
import java.io.File
import java.io.FileWriter
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that owns the Linux guest. It keeps `dsh --profile web` running while the
 * app is minimised or swiped away, restarts it if it dies, and publishes the login URL via [ServerState].
 */
class ServerService : Service(), ServerState.Listener {
    companion object {
        const val ACTION_START = "com.mainnetwallet.dsh.START"
        const val ACTION_STOP = "com.mainnetwallet.dsh.STOP"
        const val PORT = 3080

        private const val CHANNEL_ID = "dsh-server"
        private const val NOTIFICATION_ID = 1
        private val URL_REGEX = Regex("""https?://\S+""")
        private val TOKEN_REGEX = Regex("""token=[A-Za-z0-9_\-]+""")

        fun start(ctx: Context) {
            val i = Intent(ctx, ServerService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ServerService::class.java).setAction(ACTION_STOP))
        }
    }

    private class RunResult(val exitCode: Int, val gotUrl: Boolean)

    @Volatile private var stopRequested = false
    @Volatile private var process: Process? = null
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServerState.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        // Must happen immediately after startForegroundService().
        startForeground(NOTIFICATION_ID, buildNotification("Starting…"))
        acquireWakeLock()
        if (worker?.isAlive != true) {
            stopRequested = false
            worker = Thread({ runLoop() }, "dsh-server").also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        ServerState.removeListener(this)
        stopRequested = true
        killProcess()
        releaseWakeLock()
        super.onDestroy()
    }

    // ---- ServerState.Listener (main thread) ----

    override fun onChange() {
        val text = when (ServerState.phase) {
            ServerState.Phase.RUNNING -> "Running at 127.0.0.1:$PORT — tap to open"
            ServerState.Phase.ERROR -> "Stopped: ${ServerState.message}"
            else -> ServerState.message.ifEmpty { "Starting…" }
        }
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: Exception) {
        }
    }

    // ---- worker ----

    private fun runLoop() {
        val paths = DshPaths(this)
        paths.logs.mkdirs()
        try {
            if (paths.logFile.exists() && paths.logFile.length() > 2_000_000) paths.logFile.delete()
        } catch (e: Exception) {
        }

        try {
            if (!RootfsInstaller.isInstalled(this, paths)) {
                ServerState.update(ServerState.Phase.INSTALLING, "Installing the Linux runtime (first launch only)…", 0)
                RootfsInstaller.install(this, paths) { pct, msg ->
                    ServerState.update(ServerState.Phase.INSTALLING, msg, pct)
                }
            }
        } catch (t: Throwable) {
            log(paths, "install failed: $t")
            failAndStop("Could not install the Linux runtime: ${t.message ?: t.javaClass.simpleName}")
            return
        }

        var fastFailures = 0
        while (!stopRequested) {
            ServerState.update(ServerState.Phase.STARTING, "Starting the server…")
            val startedAt = System.currentTimeMillis()
            val result = try {
                runOnce(paths, noSeccomp = fastFailures >= 1)
            } catch (t: Throwable) {
                log(paths, "launch failed: $t")
                RunResult(-1, false)
            }
            if (stopRequested) break

            val lived = System.currentTimeMillis() - startedAt
            fastFailures = if (lived < 20_000 && !result.gotUrl) fastFailures + 1 else 0
            log(paths, "server exited with code ${result.exitCode} after ${lived / 1000}s")
            if (fastFailures >= 4) {
                failAndStop("The server keeps exiting (code ${result.exitCode}). See the log below.")
                return
            }
            ServerState.update(ServerState.Phase.STARTING, "Server stopped, restarting…")
            try {
                Thread.sleep(minOf(3000L * (fastFailures + 1), 10_000L))
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun runOnce(p: DshPaths, noSeccomp: Boolean): RunResult {
        prepareGuestFiles(p)
        val pb = ProcessBuilder(buildCommand(p))
        pb.directory(p.base)
        pb.redirectErrorStream(true)
        val env = pb.environment()
        env["PROOT_TMP_DIR"] = p.tmp.path
        env["PROOT_LOADER"] = p.prootLoader.path
        env["LD_LIBRARY_PATH"] = p.nativeDir
        env["TMPDIR"] = p.tmp.path
        env.remove("LD_PRELOAD")
        if (noSeccomp) {
            env["PROOT_NO_SECCOMP"] = "1"
            log(p, "retrying with PROOT_NO_SECCOMP=1")
        }

        val proc = pb.start()
        process = proc
        var gotUrl = false
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                val safe = TOKEN_REGEX.replace(line, "token=***")
                ServerState.appendLog(safe)
                log(p, safe)
                if (!gotUrl && line.contains("token=")) {
                    val url = URL_REGEX.find(line)?.value
                    if (url != null) {
                        gotUrl = true
                        ServerState.update(ServerState.Phase.RUNNING, "Server running", url = url)
                    }
                }
            }
        }
        val code = try {
            proc.waitFor()
        } catch (e: InterruptedException) {
            -1
        }
        process = null
        return RunResult(code, gotUrl)
    }

    private fun buildCommand(p: DshPaths): List<String> {
        val fake = p.fakeProc.path
        return listOf(
            p.proot.path,
            "--kill-on-exit",
            "--link2symlink",
            "--root-id",
            "-r", p.rootfs.path,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "$fake/stat:/proc/stat",
            "-b", "$fake/loadavg:/proc/loadavg",
            "-b", "$fake/uptime:/proc/uptime",
            "-b", "$fake/version:/proc/version",
            "-b", "${p.home.path}:/root",
            "-w", "/root/workspace",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "USER=root",
            "LOGNAME=root",
            "SHELL=/bin/bash",
            "LANG=C.UTF-8",
            "TERM=xterm-256color",
            "TMPDIR=/tmp",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "DSH_HOME=/root/.dsh",
            "LOCAL_LLM_API_KEY=${LlamaServer.apiKey(this)}",
            "/usr/local/bin/dsh",
            "--profile", "web",
            "--no-open",
            "--port", PORT.toString(),
        )
    }

    /** Android hides parts of /proc from apps; give the guest plausible stand-ins. */
    private fun prepareGuestFiles(p: DshPaths) {
        p.tmp.mkdirs()
        p.fakeProc.mkdirs()
        File(p.home, "workspace").mkdirs()
        writeLocalProvider(p)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val stat = StringBuilder()
        stat.append("cpu  ${cores * 1000} 0 ${cores * 1000} ${cores * 100000} 0 0 0 0 0 0\n")
        for (i in 0 until cores) stat.append("cpu$i 1000 0 1000 100000 0 0 0 0 0 0\n")
        stat.append("intr 0\nctxt 0\nbtime 1700000000\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n")
        File(p.fakeProc, "stat").writeText(stat.toString())
        File(p.fakeProc, "loadavg").writeText("0.00 0.00 0.00 1/100 1\n")
        File(p.fakeProc, "uptime").writeText("10000.00 10000.00\n")
        File(p.fakeProc, "version").writeText("Linux version 6.1.0-proot (proot@android) (gcc 12.2.0) #1 SMP PREEMPT\n")
    }

    /**
     * Registers the on-device model as a provider in the machine-wide patch. The Models page never writes this
     * file, and the model id stays "local" so switching models needs no server restart. A file the user
     * wrote themselves is left alone.
     */
    private fun writeLocalProvider(p: DshPaths) {
        val file = File(p.home, ".dsh/cordis.patch.yml")
        val marker = "# managed by dsh-android: on-device model"
        if (file.exists() && !file.readText().startsWith(marker)) {
            log(p, "cordis.patch.yml has custom content; on-device provider not added")
            return
        }
        file.parentFile?.mkdirs()
        file.writeText(
            """
            |$marker
            |- insert:
            |    - id: llm-pi-ai-local
            |      name: '@deepseek-ai/dsh-llm-pi-ai/provider'
            |      config:
            |        provider: local
            |        displayName: On-device
            |        apiKeyEnv: LOCAL_LLM_API_KEY
            |        api: openai-completions
            |        baseURL: http://127.0.0.1:${LlamaServer.PORT}/v1
            |        compat:
            |          maxTokensField: max_tokens
            |        models:
            |          - id: local
            |            name: On-device model
            |            contextWindow: ${LlamaServer.CONTEXT}
            |            maxTokens: 4096
            |""".trimMargin()
        )
    }

    private fun failAndStop(message: String) {
        ServerState.update(ServerState.Phase.ERROR, message)
        stopForegroundCompat()
        stopSelf()
    }

    private fun shutdown() {
        stopRequested = true
        killProcess()
        Thread { LlamaServer.stop() }.start()
        ServerState.update(ServerState.Phase.IDLE, "Server stopped")
        stopForegroundCompat()
        stopSelf()
    }

    private fun killProcess() {
        val proc = process ?: return
        try {
            proc.destroy()
            Thread {
                try {
                    Thread.sleep(3000)
                    if (stillRunning(proc)) {
                        if (Build.VERSION.SDK_INT >= 26) proc.destroyForcibly() else proc.destroy()
                    }
                } catch (e: Exception) {
                }
            }.start()
        } catch (e: Exception) {
        }
    }

    /** Process.isAlive() needs API 26; this works on API 24+. */
    private fun stillRunning(proc: Process): Boolean = try {
        proc.exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dsh:server").also {
            it.setReferenceCounted(false)
            it.acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
        }
        wakeLock = null
    }

    private fun log(p: DshPaths, line: String) {
        try {
            FileWriter(p.logFile, true).use {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                it.write("[$ts] $line\n")
            }
        } catch (e: Exception) {
        }
    }

    // ---- notification ----

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("DeepSeek Harness")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_launcher), "Stop", stop).build()
            )
            .build()
    }
}
