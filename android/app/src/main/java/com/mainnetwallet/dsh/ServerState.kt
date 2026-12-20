package com.mainnetwallet.dsh

import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList

/** Process-wide state shared by [ServerService] (writer) and [MainActivity] (reader). */
object ServerState {
    enum class Phase { IDLE, INSTALLING, STARTING, RUNNING, ERROR }

    interface Listener {
        fun onChange()
    }

    @Volatile var phase: Phase = Phase.IDLE
        private set
    @Volatile var message: String = ""
        private set
    @Volatile var progress: Int = -1
        private set
    @Volatile var url: String? = null
        private set

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private val logLines = ArrayDeque<String>()
    private const val MAX_LOG_LINES = 300

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun update(phase: Phase, message: String, progress: Int = -1, url: String? = null) {
        this.phase = phase
        this.message = message
        this.progress = progress
        this.url = if (phase == Phase.RUNNING) url else null
        notifyListeners()
    }

    fun appendLog(line: String) {
        synchronized(logLines) {
            logLines.addLast(line)
            while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        }
    }

    fun logTail(count: Int = 60): String = synchronized(logLines) {
        logLines.toList().takeLast(count).joinToString("\n")
    }

    private fun notifyListeners() {
        main.post { listeners.forEach { it.onChange() } }
    }
}
