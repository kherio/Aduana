package com.kherio.aduana.update

import android.content.Context
import com.kherio.aduana.Prefs
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Self-updater. Looks at the latest GitHub release of [REPO], downloads its APK and installs it
 * silently as root (`pm install -r`). Android only accepts the update if it is signed with the
 * same key as the installed app, so a tampered APK from anywhere else is rejected by the system.
 */
object Updater {
    private const val REPO = "kherio/Aduana"
    private const val LOG = "/data/local/tmp/aduana_update.log"
    const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(
            val version: String,
            val url: String,
            val sha256: String?,
            val notes: String
        ) : State
        data class Downloading(val percent: Int) : State
        data object Installing : State
        data class Error(val msg: String) : State
    }

    val state = MutableStateFlow<State>(State.Idle)

    /** True once the automatic startup check has run in this process. */
    @Volatile
    var autoCheckDone = false

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    private fun busy() = state.value.let {
        it is State.Checking || it is State.Downloading || it is State.Installing
    }

    suspend fun check(ctx: Context) = withContext(Dispatchers.IO) {
        if (busy()) return@withContext
        state.value = State.Checking
        Prefs.setLastUpdateCheck(ctx, System.currentTimeMillis())
        state.value = try {
            fetchLatest(ctx)
        } catch (e: Exception) {
            State.Error("No se pudo comprobar actualizaciones: ${e.message}")
        }
    }

    private fun fetchLatest(ctx: Context): State {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest")
            .openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "Aduana-updater")
        try {
            if (c.responseCode == 404) return State.UpToDate // no releases yet
            if (c.responseCode != 200) return State.Error("GitHub respondió ${c.responseCode}")
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = json.getString("tag_name").removePrefix("v")
            if (!isNewer(tag, currentVersion(ctx))) return State.UpToDate

            val assets = json.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (!a.getString("name").endsWith(".apk")) continue
                val digest = a.optString("digest", "")
                val sha = if (digest.startsWith("sha256:")) digest.substring(7) else null
                return State.Available(
                    tag, a.getString("browser_download_url"), sha, json.optString("body", "")
                )
            }
            return State.Error("La versión $tag no incluye ningún APK")
        } finally {
            c.disconnect()
        }
    }

    private fun parts(v: String): List<Int> =
        v.split('.', '-').map { p -> p.filter { it.isDigit() }.toIntOrNull() ?: 0 }

    fun isNewer(candidate: String, current: String): Boolean {
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Downloads, verifies and installs [a]. On success the app is killed and relaunched. */
    suspend fun install(ctx: Context, a: State.Available) = withContext(Dispatchers.IO) {
        if (state.value is State.Downloading || state.value is State.Installing) return@withContext
        try {
            val f = File(ctx.cacheDir, "update.apk")
            f.delete()
            state.value = State.Downloading(0)
            download(a.url, f) { state.value = State.Downloading(it) }

            if (a.sha256 != null && !sha256(f).equals(a.sha256, ignoreCase = true)) {
                f.delete()
                state.value = State.Error("La suma SHA-256 del APK no coincide; descarga descartada")
                return@withContext
            }
            val info = ctx.packageManager.getPackageArchiveInfo(f.absolutePath, 0)
            if (info == null || info.packageName != ctx.packageName) {
                f.delete()
                state.value = State.Error("El archivo descargado no es un APK de Aduana")
                return@withContext
            }

            state.value = State.Installing
            val path = f.absolutePath
            Shell.cmd("rm -f $LOG").exec()
            // Detached: installing over ourselves kills this process, so the relaunch has to
            // be done by a shell that survives it.
            Shell.cmd(
                "nohup sh -c 'pm install -r \"$path\" > $LOG 2>&1; " +
                    "am start -n ${ctx.packageName}/.MainActivity >/dev/null 2>&1' >/dev/null 2>&1 &"
            ).exec()

            // If we are still alive after a while, the install did not go through.
            delay(15_000)
            val out = Shell.cmd("cat $LOG").exec().out.joinToString(" ").trim()
            state.value = if (out.contains("Success")) {
                State.UpToDate
            } else {
                State.Error("La instalación falló: ${out.ifEmpty { "sin respuesta de pm" }.take(200)}")
            }
        } catch (e: Exception) {
            state.value = State.Error("Error al actualizar: ${e.message}")
        }
    }

    fun dismiss() {
        if (state.value is State.Error) state.value = State.Idle
    }

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Aduana-updater")
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val p = (read * 100 / total).toInt()
                            if (p != last) {
                                last = p
                                onProgress(p)
                            }
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
