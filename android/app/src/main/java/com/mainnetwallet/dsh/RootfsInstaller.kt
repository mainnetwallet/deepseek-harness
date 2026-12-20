package com.mainnetwallet.dsh

import android.content.Context
import android.content.res.AssetManager
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * Unpacks the Linux root filesystem that CI bundles into the APK as
 *   assets/rootfs.zip             regular files (deflated)
 *   assets/rootfs.manifest.jsonl  one JSON object per entry: {"t":"f|d|l","p":path,"m":mode,"l":target}
 *   assets/rootfs.version         opaque build id
 * The manifest carries what zip cannot: directories, symlinks and unix modes.
 */
object RootfsInstaller {
    private const val ASSET_ZIP = "rootfs.zip"
    private const val ASSET_MANIFEST = "rootfs.manifest.jsonl"
    private const val ASSET_VERSION = "rootfs.version"

    private const val MODE_MASK = 0x1FF // 0777
    private const val DIR_MIN = 0x1C0 // 0700
    private const val FILE_MIN = 0x180 // 0600
    private const val FILE_DEFAULT = 0x1A4 // 0644

    fun bundledVersion(ctx: Context): String =
        ctx.assets.open(ASSET_VERSION).bufferedReader().use { it.readText().trim() }

    fun isInstalled(ctx: Context, p: DshPaths): Boolean {
        if (!p.versionMarker.exists()) return false
        if (p.versionMarker.readText().trim() != bundledVersion(ctx)) return false
        return File(p.rootfs, "usr/local/bin/dsh").exists()
    }

    fun install(ctx: Context, p: DshPaths, onProgress: (percent: Int, message: String) -> Unit) {
        val version = bundledVersion(ctx)
        onProgress(0, "Preparing…")

        p.versionMarker.delete()
        if (p.rootfs.exists()) {
            onProgress(0, "Removing the previous runtime…")
            deleteTree(p.rootfs)
        }
        p.rootfs.mkdirs()
        p.home.mkdirs()
        p.tmp.mkdirs()
        p.logs.mkdirs()

        val root = p.rootfs

        // 1. Read the manifest.
        val modes = HashMap<String, Int>()
        val dirs = ArrayList<Pair<String, Int>>()
        val links = ArrayList<Pair<String, String>>()
        ctx.assets.open(ASSET_MANIFEST).bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.isBlank()) continue
                val o = JSONObject(line)
                when (o.getString("t")) {
                    "f" -> modes[o.getString("p")] = o.getInt("m")
                    "d" -> dirs.add(o.getString("p") to o.getInt("m"))
                    "l" -> links.add(o.getString("p") to o.getString("l"))
                }
            }
        }
        val total = modes.size.coerceAtLeast(1)

        // 2. Directories, then symlinks.
        for ((path, mode) in dirs) {
            if (!isSafe(path)) continue
            val d = File(root, path)
            d.mkdirs()
            try {
                Os.chmod(d.path, (mode and MODE_MASK) or DIR_MIN)
            } catch (e: Exception) {
            }
        }
        for ((path, target) in links) {
            if (!isSafe(path)) continue
            val l = File(root, path)
            l.parentFile?.mkdirs()
            try {
                Os.remove(l.path)
            } catch (e: Exception) {
            }
            try {
                Os.symlink(target, l.path)
            } catch (e: Exception) {
                ServerState.appendLog("symlink failed: $path -> $target: $e")
            }
        }

        // 3. Regular files, streamed straight out of the APK.
        var done = 0
        val buf = ByteArray(128 * 1024)
        val zipIn = ZipInputStream(
            BufferedInputStream(ctx.assets.open(ASSET_ZIP, AssetManager.ACCESS_STREAMING), 256 * 1024)
        )
        zipIn.use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name
                if (!isSafe(name)) continue
                val out = File(root, name)
                out.parentFile?.mkdirs()
                FileOutputStream(out).use { fos ->
                    while (true) {
                        val n = zin.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                    }
                }
                try {
                    Os.chmod(out.path, ((modes[name] ?: FILE_DEFAULT) and MODE_MASK) or FILE_MIN)
                } catch (e: Exception) {
                }
                done++
                if (done % 250 == 0) {
                    onProgress(done * 100 / total, "Installing the Linux runtime… $done / $total files")
                }
            }
        }

        // 4. Files the guest expects to exist.
        File(root, "tmp").mkdirs()
        File(root, "etc").mkdirs()
        writeFresh(File(root, "etc/resolv.conf"), "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        writeFresh(File(root, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        File(p.home, "workspace").mkdirs()

        p.versionMarker.writeText(version)
        onProgress(100, "Linux runtime ready")
    }

    private fun isSafe(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("/") && !path.split('/').contains("..")

    private fun writeFresh(f: File, text: String) {
        try {
            Os.remove(f.path)
        } catch (e: Exception) {
        }
        f.writeText(text)
    }

    /** Deletes a tree without ever following symlinks (the guest has absolute links). */
    private fun deleteTree(f: File) {
        val isDir = try {
            OsConstants.S_ISDIR(Os.lstat(f.path).st_mode)
        } catch (e: Exception) {
            return
        }
        if (isDir) {
            try {
                Os.chmod(f.path, DIR_MIN)
            } catch (e: Exception) {
            }
            f.listFiles()?.forEach { deleteTree(it) }
        }
        try {
            Os.remove(f.path)
        } catch (e: Exception) {
        }
    }
}
