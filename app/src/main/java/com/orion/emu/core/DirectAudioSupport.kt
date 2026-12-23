package com.orion.emu.core

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.orion.emu.contents.ContentsManager
import com.orion.emu.xenvironment.ImageFs
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Resolves which Wine/Proton layers support DirectAudio (the Wine -> AAudio native audio driver,
 * winedirectaudio.drv) and keeps eligible layers updated to the bundled v1.4.1 driver build.
 */
object DirectAudioSupport {
    private const val TAG = "DirectAudio"
    private const val MARKER = ".directaudio_bundled"
    private val WINE10_BUILDS = listOf("10.0-4", "10.0-34")

    const val UNSUPPORTED_NOTE = "This Wine/Proton layer doesn't support DirectAudio"
    const val MIC_ENV_KEY = "BANNER_AUDIO_DIRECT_MIC"
    private const val MIC_ENV_ON = "$MIC_ENV_KEY=1"

    @Volatile
    private var app: Context? = null

    @Volatile
    private var known: Map<String, String>? = null

    @JvmStatic
    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Resolves the Wine/Proton install directory for [wineVersionName] (system opt/ or installed contents/). */
    @JvmStatic
    fun layerDir(context: Context, wineVersionName: String?): File? {
        val name = wineVersionName?.takeIf { it.isNotBlank() } ?: WineInfo.MAIN_WINE_VERSION.identifier()
        val optDir = File(ImageFs.find(context).rootDir, "opt/$name")
        if (optDir.isDirectory) return optDir

        val dash = name.indexOf('-')
        if (dash > 0) {
            val typePart = name.substring(0, dash)
            val rest = name.substring(dash + 1)
            for (bucket in listOf(typePart, typePart.lowercase(), typePart.replaceFirstChar { it.uppercase() }).distinct()) {
                val candidate = File(context.filesDir, "contents/$bucket/$rest")
                if (candidate.isDirectory) return candidate
            }
        }

        val info = WineInfo.fromIdentifier(context, ContentsManager(context).apply { syncContents() }, name)
        return info.path?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isDirectory }
    }

    private fun wineDir(layer: File) = File(layer, "lib/wine")

    private fun isArm64ec(layer: File) =
        File(wineDir(layer), "aarch64-unix").isDirectory && File(wineDir(layer), "aarch64-windows").isDirectory

    private fun shipsDriver(layer: File) =
        File(wineDir(layer), "aarch64-unix/winedirectaudio.so").isFile &&
            File(wineDir(layer), "aarch64-windows/winedirectaudio.drv").isFile

    /** Selects the bundled asset set matching [layer]'s Wine audio ABI, or null when unsupported. */
    @JvmStatic
    fun bundledSet(layer: File): String? {
        if (!isArm64ec(layer)) return null
        val name = layer.name
        return when {
            name.contains("11.0-") || name.contains("-11-") || name.startsWith("11-") || name.startsWith("11.") ->
                if (usesSystemThreads(layer)) "wine11-systhread" else "wine11"
            WINE10_BUILDS.any { name.contains(it) } -> "wine10"
            else -> null
        }
    }

    /** Upstream Wine's system-thread audio loop: winepulse.so imports PsCreateSystemThread. */
    private fun usesSystemThreads(layer: File): Boolean {
        val pulse = File(wineDir(layer), "aarch64-unix/winepulse.so")
        if (!pulse.isFile) return false
        return runCatching { String(pulse.readBytes(), Charsets.ISO_8859_1).contains("PsCreateSystemThread") }
            .getOrDefault(false)
    }

    @JvmStatic
    fun isLayerSupported(layer: File?): Boolean =
        layer != null && layer.isDirectory && isArm64ec(layer) && (shipsDriver(layer) || bundledSet(layer) != null)

    @JvmStatic
    fun isSupported(context: Context, wineVersionName: String?): Boolean =
        isLayerSupported(layerDir(context, wineVersionName))

    @JvmStatic
    fun isSupported(wineVersionName: String?): Boolean =
        app?.let { isSupported(it, wineVersionName) } ?: false

    private fun bundledVersion(context: Context, set: String): String? =
        runCatching { context.assets.open("directaudio/$set/version.txt").bufferedReader().use { it.readText().trim() } }
            .getOrNull()

    private fun layerVersion(context: Context, layer: File): String? {
        val unixDir = File(wineDir(layer), "aarch64-unix")
        val so = File(unixDir, "winedirectaudio.so")
        if (!so.isFile) return null
        val marker = File(unixDir, MARKER)
        if (marker.isFile) {
            runCatching { marker.readText().trim().substringAfterLast(' ') }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return knownBuilds(context)[sha256(so)]
    }

    private fun knownBuilds(context: Context): Map<String, String> = known ?: runCatching {
        context.assets.open("directaudio/known-builds.txt").bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith("#") }
                .mapNotNull { line -> line.trim().split(' ').takeIf { it.size >= 2 }?.let { it[0] to it[1] } }
                .toMap()
        }
    }.getOrDefault(emptyMap()).also { known = it }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Compares dotted versions numerically ("1.3.10" > "1.3.2"); missing segments default to 0. */
    @JvmStatic
    fun compareVersions(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** Installs or upgrades winedirectaudio.{so,drv} on [wineVersionName]'s layer when older than bundled. */
    @JvmStatic
    fun installDriver(context: Context, wineVersionName: String?) {
        try {
            val layer = layerDir(context, wineVersionName) ?: return
            val set = bundledSet(layer) ?: return
            val want = bundledVersion(context, set) ?: return
            val unixDir = File(wineDir(layer), "aarch64-unix")
            val marker = File(unixDir, MARKER)
            val tag = "$set $want"
            if (marker.isFile && runCatching { marker.readText().trim() }.getOrNull() == tag) return
            if (shipsDriver(layer)) {
                val have = layerVersion(context, layer)
                if (have == null) {
                    Log.i(TAG, "${layer.name}: keeping unrecognised own DirectAudio driver")
                    return
                }
                if (compareVersions(have, want) > 0 || (compareVersions(have, want) == 0 && !marker.isFile)) {
                    Log.i(TAG, "${layer.name}: keeping own DirectAudio v$have (bundled v$want)")
                    return
                }
            }
            val sdk = if (Os.sysconf(OsConstants._SC_PAGESIZE) >= 16384) "sdk35" else "sdk28"
            val src = "directaudio/$set/$sdk/"
            copyAsset(context, src + "winedirectaudio.so", File(unixDir, "winedirectaudio.so"))
            copyAsset(context, src + "winedirectaudio-aarch64.drv", File(wineDir(layer), "aarch64-windows/winedirectaudio.drv"))
            val win32Dir = File(wineDir(layer), "i386-windows")
            if (win32Dir.isDirectory) {
                copyAsset(context, src + "winedirectaudio-i386.drv", File(win32Dir, "winedirectaudio.drv"))
            }
            marker.writeText(tag)
            Log.i(TAG, "installed DirectAudio v$want ($set/$sdk) -> ${layer.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "driver install failed (keeping existing)", t)
        }
    }

    private fun copyAsset(context: Context, asset: String, dst: File) {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, dst.name + ".new")
        context.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
        tmp.setReadable(true, false)
        tmp.setExecutable(true, false)
        if (!tmp.renameTo(dst)) {
            tmp.delete()
            throw IOException("could not replace ${dst.path}")
        }
    }

    @JvmStatic
    fun isMicEnabledInEnv(env: String?): Boolean =
        env != null && env.split(" ").any { it == MIC_ENV_ON }

    @JvmStatic
    fun withMicEnabled(env: String?, enabled: Boolean): String {
        val kept = (env ?: "").split(" ").filter { it.isNotBlank() && !it.startsWith("$MIC_ENV_KEY=") }
        val out = if (enabled) kept + MIC_ENV_ON else kept
        return out.joinToString(" ")
    }
}
