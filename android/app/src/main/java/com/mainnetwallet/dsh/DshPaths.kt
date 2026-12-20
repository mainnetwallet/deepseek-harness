package com.mainnetwallet.dsh

import android.content.Context
import java.io.File

/** Every on-device location the app uses. */
class DshPaths(ctx: Context) {
    /** Everything lives under filesDir/dsh. */
    val base = File(ctx.filesDir, "dsh")

    /** The Linux root filesystem. Replaced whenever the app ships a new runtime. */
    val rootfs = File(base, "rootfs")

    /** Bound at /root inside Linux. Survives runtime updates, so sessions and settings are kept. */
    val home = File(base, "home")

    val tmp = File(base, "tmp")
    val fakeProc = File(base, "fakeproc")
    val logs = File(base, "logs")
    val logFile = File(logs, "server.log")
    val versionMarker = File(base, "rootfs.version")

    val nativeDir: String = ctx.applicationInfo.nativeLibraryDir
    val proot = File(nativeDir, "libproot.so")
    val prootLoader = File(nativeDir, "libproot-loader.so")
}
