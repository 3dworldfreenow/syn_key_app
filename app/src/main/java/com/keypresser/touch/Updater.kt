package com.keypresser.touch

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Self-update strictly from the connected KeyPresser server using the same
 * HMAC-SHA256 signed headers as the heartbeat (never from GitHub).
 */
object Updater {
    @Volatile var available: JSONObject? = null
    @Volatile var progress: Double? = null
    @Volatile var downloading: Boolean = false
    @Volatile private var started = false
    private val main = Handler(Looper.getMainLooper())
    private const val CHECK_EVERY_MS = 6L * 3600L * 1000L
    private const val APK_NAME = "KeyPresser.apk"
    private const val INFO_PATH = "/api/update/info?kind=phone"
    private const val FILE_PATH = "/api/update/file?kind=phone&name=$APK_NAME"

    fun installedBuild(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (_: Throwable) { 0L }

    fun installedVersion(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        pi.versionName?.ifBlank { "2.${installedBuild(ctx)}" } ?: "2.${installedBuild(ctx)}"
    } catch (_: Throwable) { "2.${installedBuild(ctx)}" }

    fun ensurePeriodicCheck(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            if (started) return
            started = true
        }
        Thread({
            // Small delay so Remote/Store are ready on launch
            try { Thread.sleep(4000L) } catch (_: Throwable) {}
            while (true) {
                if (Remote.on) {
                    try { check(app) } catch (_: Throwable) {}
                }
                try { Thread.sleep(CHECK_EVERY_MS) } catch (_: Throwable) {}
            }
        }, "kp update check").apply { isDaemon = true; start() }
    }

    private data class Info(val build: Long, val version: String, val size: Long, val sha256: String)

    private fun fetchInfo(): Info {
        val d = Remote.http("GET", INFO_PATH, timeout = 15)
        val build = d.optLong("build", 0L)
        val version = d.optString("version", "2.$build").ifBlank { "2.$build" }
        val fileObj = d.optJSONObject("files")?.optJSONObject(APK_NAME)
        val size = fileObj?.optLong("size", 0L) ?: 0L
        val sha = fileObj?.optString("sha256", "")?.trim()?.lowercase() ?: ""
        return Info(build, version, size, sha)
    }

    fun check(ctx: Context): Pair<Boolean, String> {
        if (!Remote.on) return false to "✖ not connected to a KeyPresser server"
        return try {
            val info = fetchInfo()
            val curBuild = installedBuild(ctx)
            val curVer = installedVersion(ctx)
            if (info.build > curBuild && info.build > 0L) {
                available = JSONObject()
                    .put("build", info.build)
                    .put("version", info.version)
                Engine.rev++
                Remote.poke()
                true to "🆕 update ready: ${info.version}"
            } else {
                available = null
                Engine.rev++
                Remote.poke()
                true to "already the newest ($curVer)"
            }
        } catch (e: Exception) {
            false to "✖ ${e.message ?: "update check failed"}"
        }
    }

    fun startUpdate(ctx: Context): Pair<Boolean, String> {
        val app = ctx.applicationContext
        if (downloading) return false to "✖ already downloading update"
        if (!Remote.on) return false to "✖ not connected to a KeyPresser server"
        if (Engine.running) return false to "✖ KeyPresser is running - stop it first"

        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            try {
                val i = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${app.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(i)
            } catch (_: Throwable) {}
            return false to "allow Install unknown apps, then press Update again"
        }

        val info = try {
            fetchInfo()
        } catch (e: Exception) {
            return false to "✖ ${e.message ?: "update check failed"}"
        }

        val curBuild = installedBuild(app)
        val curVer = installedVersion(app)
        if (info.build <= 0L || info.build <= curBuild) {
            available = null
            Engine.rev++
            Remote.poke()
            return true to "already the newest ($curVer)"
        }

        available = JSONObject().put("build", info.build).put("version", info.version)
        downloading = true
        progress = 0.0
        Engine.status = "⬇ downloading ${info.version}…"
        Engine.rev++
        Remote.poke()

        Thread({
            downloadAndInstall(app, info)
        }, "kp update download").apply { isDaemon = true; start() }

        return true to "⬇ downloading ${info.version}…"
    }

    private fun downloadAndInstall(ctx: Context, info: Info) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(dir, APK_NAME)
        val tmpFile = File(dir, "$APK_NAME.part")
        try {
            showPanel(ctx, "⬇ Downloading ${info.version}… 0%")
            downloadSigned(FILE_PATH, tmpFile, info.size) { frac ->
                progress = frac
                val pct = (frac * 100.0).toInt().coerceIn(0, 100)
                val msg = "⬇ Downloading ${info.version}… $pct%"
                Engine.status = msg
                showPanel(ctx, msg)
            }

            // Compute and verify SHA-256
            val sha = sha256Hex(tmpFile)
            if (info.sha256.isNotEmpty() && sha != info.sha256) {
                tmpFile.delete()
                apkFile.delete()
                finishError(ctx, "✖ checksum wrong - not installed")
                return
            }
            if (info.size > 0L && tmpFile.length() != info.size) {
                tmpFile.delete()
                apkFile.delete()
                finishError(ctx, "✖ checksum wrong - not installed")
                return
            }

            if (apkFile.exists()) apkFile.delete()
            if (!tmpFile.renameTo(apkFile)) {
                tmpFile.copyTo(apkFile, overwrite = true)
                tmpFile.delete()
            }

            // Never install while a run is going - wait until it ends
            if (Engine.running) {
                showPanel(ctx, "⬇ ${info.version} ready - waiting for run to finish…")
                Engine.status = "⬇ ${info.version} ready - waiting for run to finish…"
                Engine.rev++
                while (Engine.running) {
                    Thread.sleep(500L)
                }
            }

            progress = null
            downloading = false
            hidePanel()
            Engine.status = "⬇ Installing ${info.version}…"
            Engine.rev++
            Remote.poke()

            main.post {
                try {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(intent)
                } catch (e: Exception) {
                    val m = "✖ ${e.message ?: "could not open installer"}"
                    Engine.status = m
                    Engine.rev++
                    Remote.poke()
                    Toast.makeText(ctx, m, Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            tmpFile.delete()
            finishError(ctx, "✖ ${e.message ?: "download failed"}")
        }
    }

    private fun downloadSigned(
        path: String,
        outFile: File,
        expectedSize: Long,
        again: Boolean = true,
        onProgress: (Double) -> Unit
    ) {
        val conn = URL(Remote.url + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            for ((k, v) in Remote.sign("GET", path, null)) conn.setRequestProperty(k, v)
            val code = conn.responseCode
            if (code == 401 && again) {
                val txt = conn.errorStream?.bufferedReader()?.readText() ?: ""
                val d = try { JSONObject(txt) } catch (_: Exception) { JSONObject() }
                if (d.optString("error") == "clock" && d.has("time")) {
                    Remote.adjustClock(d.optDouble("time"))
                    conn.disconnect()
                    downloadSigned(path, outFile, expectedSize, false, onProgress)
                    return
                }
                throw RuntimeException("server says: " + d.optString("error", "wrong token"))
            }
            if (code !in 200..299) throw RuntimeException("server error $code")

            val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else expectedSize
            var done = 0L
            var lastUi = 0L
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUi >= 200L) {
                            lastUi = now
                            val frac = if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 0.99) else 0.0
                            onProgress(frac)
                        }
                    }
                }
            }
            onProgress(1.0)
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun finishError(ctx: Context, msg: String) {
        progress = null
        downloading = false
        hidePanel()
        Engine.status = msg
        Engine.rev++
        Remote.poke()
        main.post { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
    }

    private fun showPanel(ctx: Context, text: String) {
        main.post { Overlay.showProgress(ctx, text) }
    }

    private fun hidePanel() {
        main.post { Overlay.hideProgress() }
    }
}
