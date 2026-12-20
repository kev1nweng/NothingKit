package io.github.kev1nweng.nothingkit.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.util.Log
import androidx.core.content.edit
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.ui.MainActivity
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A published version: its APK's SHA-256 (GitHub's asset digest) and its page. */
data class Release(val version: String, val sha256: String) {
    val apkName get() = "NothingKit-$version.apk"
    val page get() = "https://github.com/${Updater.REPO}/releases/tag/v$version"
}

sealed interface UpdateState {
    /** Nothing newer found ([UpdateState] before the first check too). */
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Available(val release: Release) : UpdateState
    data class Downloading(val release: Release, val progress: Float) : UpdateState
    data class Ready(val release: Release) : UpdateState

    /** [release] is null when the check itself failed. */
    data class Failed(val release: Release?) : UpdateState
}

/**
 * The module's own updates: finds the latest GitHub release, downloads its APK and hands it to the
 * system installer, which asks the user. With [auto] on (the default) it checks when the app opens
 * and once a day ([UpdateJob]), and downloads by itself on unmetered networks.
 *
 * GitHub is slow or blocked for some users, so both steps fall back to the mirror, which holds the
 * same files: `v<version>/NothingKit-<version>.apk` and `latest.json` (`{"version", "sha256"}`),
 * both uploaded with each release. An APK is kept only if it has the release's SHA-256, this
 * package's name and signer, and no lower version code.
 */
object Updater {
    const val REPO = "kev1nweng/NothingKit"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val MIRROR = "https://dl.kev1nweng.space/nothingkit"

    private const val TAG = "NothingKit"
    private const val KEY_AUTO = "auto_update"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_VERSION = "version"
    private const val KEY_SHA256 = "sha256"
    private const val KEY_NOTIFIED = "notified"
    private const val CHANNEL = "updates"
    private const val CHECK_EVERY_MS = 12 * 3600_000L

    /** GitHub is given up for the mirror below this rate, judged after [SLOW_AFTER_MS]. */
    private const val SLOW_BYTES_PER_S = 60_000L
    private const val SLOW_AFTER_MS = 8_000L

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val running = Mutex()

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    fun auto(context: Context) = prefs(context).getBoolean(KEY_AUTO, true)

    fun setAuto(context: Context, on: Boolean) {
        prefs(context).edit { putBoolean(KEY_AUTO, on) }
        UpdateJob.sync(context)
    }

    fun lastCheck(context: Context) = prefs(context).getLong(KEY_LAST_CHECK, 0)

    private fun dir(context: Context) = File(context.filesDir, "updates")
    private fun apk(context: Context, release: Release) = File(dir(context), release.apkName)

    /** Puts back what the last run found, and drops downloads no longer newer than this version. */
    suspend fun restore(context: Context) = withContext(Dispatchers.IO) {
        if (_state.value != UpdateState.Idle || !running.tryLock()) return@withContext
        try {
            val p = prefs(context)
            val release = p.getString(KEY_VERSION, null)?.let { Release(it, p.getString(KEY_SHA256, "").orEmpty()) }
            val newer = release?.takeIf { isNewer(it.version, BuildConfig.VERSION_NAME) }
            dir(context).listFiles()?.filter { it.name != newer?.apkName }?.forEach { it.delete() }
            if (newer != null) _state.value = if (apk(context, newer).exists()) UpdateState.Ready(newer) else UpdateState.Available(newer)
        } finally {
            running.unlock()
        }
    }

    /** The automatic check on opening the app, at most every [CHECK_EVERY_MS]. */
    suspend fun checkIfDue(context: Context) {
        val since = System.currentTimeMillis() - lastCheck(context)
        if (auto(context) && since !in 0..CHECK_EVERY_MS) check(context)
    }

    /** Looks for a newer release; with [auto] on and an unmetered network, downloads it too. */
    suspend fun check(context: Context) = withContext(Dispatchers.IO) {
        if (!running.tryLock()) return@withContext
        try {
            _state.value = UpdateState.Checking
            val release = runCatching { latest() }.getOrElse {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Update check failed", it)
                _state.value = UpdateState.Failed(null)
                return@withContext
            }
            // A release's APK may have been replaced since it was downloaded.
            if (prefs(context).getString(KEY_SHA256, null) != release.sha256) apk(context, release).delete()
            prefs(context).edit {
                putLong(KEY_LAST_CHECK, System.currentTimeMillis())
                putString(KEY_VERSION, release.version)
                putString(KEY_SHA256, release.sha256)
            }
            when {
                !isNewer(release.version, BuildConfig.VERSION_NAME) -> _state.value = UpdateState.Idle
                apk(context, release).exists() -> _state.value = UpdateState.Ready(release)
                auto(context) && !metered(context) -> fetch(context, release)
                else -> _state.value = UpdateState.Available(release)
            }
        } finally {
            settle()
            running.unlock()
        }
    }

    suspend fun download(context: Context, release: Release) = withContext(Dispatchers.IO) {
        if (!running.tryLock()) return@withContext
        try {
            fetch(context, release)
        } finally {
            settle()
            running.unlock()
        }
    }

    /** A cancelled run leaves no state that says it still runs. */
    private fun settle() {
        when (val s = _state.value) {
            is UpdateState.Checking -> _state.value = UpdateState.Idle
            is UpdateState.Downloading -> _state.value = UpdateState.Available(s.release)
            else -> {}
        }
    }

    private fun metered(context: Context) =
        context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    private fun latest(): Release = try {
        val json = JSONObject(open(API).text())
        val version = json.getString("tag_name").removePrefix("v")
        val name = Release(version, "").apkName
        val assets = json.getJSONArray("assets")
        val asset = (0 until assets.length()).map(assets::getJSONObject).first { it.getString("name") == name }
        Release(version, asset.getString("digest").removePrefix("sha256:"))
    } catch (e: Exception) {
        Log.w(TAG, "GitHub release not read, trying the mirror", e)
        val json = JSONObject(open("$MIRROR/latest.json").text())
        Release(json.getString("version"), json.getString("sha256"))
    }.also { check(it.version.matches(Regex("[0-9][0-9A-Za-z.-]*"))) { "bad version ${it.version}" } }

    private suspend fun fetch(context: Context, release: Release) {
        _state.value = UpdateState.Downloading(release, 0f)
        val target = apk(context, release)
        val part = File(target.path + ".part")
        target.parentFile?.mkdirs()
        val sources = listOf(
            "https://github.com/$REPO/releases/download/v${release.version}/${release.apkName}",
            "$MIRROR/v${release.version}/${release.apkName}",
        )
        for ((i, url) in sources.withIndex()) {
            try {
                val sha256 = transfer(url, part, leaveIfSlow = i < sources.lastIndex) {
                    _state.value = UpdateState.Downloading(release, it)
                }
                check(sha256.equals(release.sha256, ignoreCase = true)) { "SHA-256 is $sha256, not ${release.sha256}" }
                verify(context, part)
                check(part.renameTo(target)) { "could not keep the download" }
                _state.value = UpdateState.Ready(release)
                return
            } catch (e: Exception) {
                part.delete()
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Update not downloaded from $url", e)
            }
        }
        _state.value = UpdateState.Failed(release)
    }

    /** Downloads [url] into [file] and returns its SHA-256. */
    private suspend fun transfer(url: String, file: File, leaveIfSlow: Boolean, onProgress: (Float) -> Unit): String {
        val connection = open(url)
        try {
            val total = connection.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            val started = System.nanoTime()
            var done = 0L
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        if (total > 0) onProgress(done.toFloat() / total)
                        val ms = (System.nanoTime() - started) / 1_000_000
                        if (leaveIfSlow && ms > SLOW_AFTER_MS && done * 1000 / ms < SLOW_BYTES_PER_S) throw IOException("too slow")
                    }
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 15_000
        setRequestProperty("User-Agent", "NothingKit")
        if (responseCode != HttpURLConnection.HTTP_OK) {
            disconnect()
            throw IOException("HTTP $responseCode from $url")
        }
    }

    private fun HttpURLConnection.text() = try {
        inputStream.use { it.readBytes().decodeToString() }
    } finally {
        disconnect()
    }

    /** The system refuses an APK that fails these too, but only after asking the user to install it. */
    private fun verify(context: Context, file: File) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val new = checkNotNull(pm.getPackageArchiveInfo(file.path, flags)) { "not an APK" }
        val own = pm.getPackageInfo(context.packageName, flags)
        check(new.packageName == own.packageName) { "package ${new.packageName}" }
        check(new.longVersionCode >= own.longVersionCode) { "version code ${new.longVersionCode}" }
        check(new.signingInfo?.apkContentsSigners?.toSet() == own.signingInfo?.apkContentsSigners?.toSet()) { "signed with another key" }
    }

    /** Hands the download to the system installer; [InstallResultReceiver] opens its confirmation. */
    suspend fun install(context: Context, release: Release) = withContext(Dispatchers.IO) {
        runCatching {
            val file = apk(context, release)
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(file.length())
            }
            installer.openSession(installer.createSession(params)).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val result = PendingIntent.getBroadcast(
                    context, 0, Intent(context, InstallResultReceiver::class.java),
                    // Mutable: the installer adds its status and confirmation intent.
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(result.intentSender)
            }
        }.onFailure {
            Log.w(TAG, "Update not handed to the installer", it)
            apk(context, release).delete()
            _state.value = UpdateState.Failed(release)
        }
    }

    /** Tells of a version found in the background, once, if notifications are allowed. */
    fun notifyFound(context: Context) {
        val (release, ready) = when (val s = _state.value) {
            is UpdateState.Ready -> s.release to true
            is UpdateState.Available -> s.release to false
            else -> return
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled() || prefs(context).getString(KEY_NOTIFIED, null) == release.version) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(
            1,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle(context.getString(R.string.update_notification_title, release.version))
                .setContentText(context.getString(if (ready) R.string.update_notification_ready else R.string.update_notification_available))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
        prefs(context).edit { putString(KEY_NOTIFIED, release.version) }
    }

    /** Compares the numeric parts in order ("0.10.0" > "0.9.1"). */
    internal fun isNewer(version: String, than: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(version)
        val b = parts(than)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }
}
