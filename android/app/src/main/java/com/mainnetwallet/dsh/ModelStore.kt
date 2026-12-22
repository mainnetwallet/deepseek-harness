package com.mainnetwallet.dsh

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** GGUF files on the phone: list, download from Hugging Face, import from storage. */
object ModelStore {
    /** A model to download; [paths] has several entries for split GGUF files. */
    class Remote(val repo: String, val name: String, val paths: List<String>, val size: Long)

    private val SPLIT = Regex("""-(\d{5})-of-(\d{5})\.gguf$""")

    @Volatile var busy = false
        private set
    @Volatile var label = ""
        private set
    @Volatile var done = 0L
        private set
    @Volatile var total = 0L
        private set
    @Volatile var error = ""
        private set
    @Volatile private var cancelled = false

    fun dir(ctx: Context) = File(DshPaths(ctx).base, "models").apply { mkdirs() }

    /** Loadable models (for split files, only the first part). */
    fun list(ctx: Context): List<File> = dir(ctx).listFiles().orEmpty()
        .filter { f -> f.name.endsWith(".gguf") && (SPLIT.find(f.name)?.groupValues?.get(1)?.toInt() ?: 1) == 1 }
        .sortedBy { it.name }

    fun baseName(model: File) = SPLIT.replace(model.name, "").removeSuffix(".gguf")

    fun displayName(model: File) = baseName(model).substringAfter("__")

    fun parts(model: File): List<File> {
        if (!SPLIT.containsMatchIn(model.name)) return listOf(model)
        val prefix = SPLIT.replace(model.name, "")
        return model.parentFile?.listFiles().orEmpty()
            .filter { SPLIT.containsMatchIn(it.name) && SPLIT.replace(it.name, "") == prefix }
    }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        c.setRequestProperty("User-Agent", "dsh-android")
        return c
    }

    private fun json(url: String): JSONArray {
        val c = open(url)
        check(c.responseCode == 200) { "Hugging Face returned ${c.responseCode}" }
        return JSONArray(c.inputStream.bufferedReader().use { it.readText() })
    }

    fun search(query: String): List<String> {
        val q = URLEncoder.encode(query, "UTF-8")
        val a = json("https://huggingface.co/api/models?search=$q&filter=gguf&sort=downloads&limit=30")
        return (0 until a.length()).map { a.getJSONObject(it).getString("id") }
    }

    fun files(repo: String): List<Remote> {
        val a = json("https://huggingface.co/api/models/$repo/tree/main?recursive=true")
        val groups = LinkedHashMap<String, MutableList<Pair<String, Long>>>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val path = o.getString("path")
            if (!path.endsWith(".gguf") || path.contains("mmproj", ignoreCase = true)) continue
            val key = SPLIT.replace(path, "").removeSuffix(".gguf")
            groups.getOrPut(key) { mutableListOf() }.add(path to o.getLong("size"))
        }
        return groups.map { (key, v) ->
            Remote(repo, key.substringAfterLast('/'), v.map { it.first }.sorted(), v.sumOf { it.second })
        }.sortedBy { it.size }
    }

    private fun begin(name: String, size: Long): Boolean {
        synchronized(this) {
            if (busy) return false
            busy = true
        }
        label = name
        done = 0
        total = size
        error = ""
        cancelled = false
        return true
    }

    private fun copy(input: InputStream, out: FileOutputStream) {
        val buf = ByteArray(1 shl 16)
        while (true) {
            check(!cancelled) { "Cancelled" }
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
        }
    }

    fun cancel() {
        cancelled = true
    }

    /** Downloads in the background. A partial file is kept and resumed next time. */
    fun download(ctx: Context, m: Remote) {
        if (!begin(m.name, m.size)) return
        val dir = dir(ctx)
        Thread {
            try {
                for (path in m.paths) {
                    val target = File(dir, m.repo.replace('/', '_') + "__" + path.substringAfterLast('/'))
                    if (target.exists()) {
                        done += target.length()
                        continue
                    }
                    val part = File(target.path + ".part")
                    var have = part.length()
                    check(dir.usableSpace > m.size - done - have + 500_000_000L) { "Not enough free storage" }
                    val c = open("https://huggingface.co/${m.repo}/resolve/main/" + Uri.encode(path, "/"))
                    if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                    val code = c.responseCode
                    check(code == 200 || code == 206) {
                        if (code == 401 || code == 403) "This model is gated or private" else "Download failed ($code)"
                    }
                    if (code == 200) have = 0
                    val expected = have + c.contentLengthLong
                    done += have
                    c.inputStream.use { i -> FileOutputStream(part, code == 206).use { copy(i, it) } }
                    check(c.contentLengthLong < 0 || part.length() == expected) { "Connection lost, tap again to resume" }
                    check(part.renameTo(target)) { "Could not save the file" }
                }
                LlamaServer.sync(ctx.applicationContext)
            } catch (e: Exception) {
                error = e.message ?: "Download failed"
            }
            busy = false
        }.start()
    }

    fun import(ctx: Context, uri: Uri) {
        var name = "imported.gguf"
        var size = 0L
        ctx.contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) {
                val n = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val s = it.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0) name = File(it.getString(n)).name.replace(Regex("[^A-Za-z0-9._-]"), "-")
                if (s >= 0) size = it.getLong(s)
            }
        }
        if (!begin(name, size)) return
        val app = ctx.applicationContext
        Thread {
            val part = File(dir(app), "$name.part")
            try {
                check(name.endsWith(".gguf")) { "Pick a .gguf file" }
                check(dir(app).usableSpace > size + 500_000_000L) { "Not enough free storage" }
                app.contentResolver.openInputStream(uri)!!.use { i -> FileOutputStream(part).use { copy(i, it) } }
                val magic = part.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
                check(String(magic) == "GGUF") { "This is not a valid GGUF file" }
                check(part.renameTo(File(dir(app), name))) { "Could not save the file" }
                LlamaServer.sync(app)
            } catch (e: Exception) {
                part.delete()
                error = e.message ?: "Import failed"
            }
            busy = false
        }.start()
    }
}
