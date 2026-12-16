package com.smartmanager.installments.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.smartmanager.installments.core.update.UpdateInfo
import com.smartmanager.installments.core.update.UpdateParser
import com.smartmanager.installments.core.update.UpdatePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class UpdateProblem { NETWORK, CORRUPT, PERMISSION_NEEDED, INSTALL_FAILED }

data class UpdateUi(
    val available: UpdateInfo? = null,
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val percent: Int = 0,
    val problem: UpdateProblem? = null,
    /** True after a manual check that found nothing newer. */
    val upToDate: Boolean = false,
    /** Pop-up shown automatically (once per app start per version) when an update was found. */
    val popup: Boolean = false,
)

/**
 * In-app updates for customers who installed the APK directly (not via Google Play). The app reads a small release feed (latest.json,
 * published by CI only for versions the owner tagged), downloads the new APK, checks its SHA-256, and hands it to Android's installer.
 * Android itself refuses the APK unless it is signed with the SAME key as the installed app, and always asks the customer to confirm.
 */
class UpdateManager(
    private val context: Context,
    private val installedCode: Long,
    private val feedUrl: String,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val prefs = context.getSharedPreferences("smi_update", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UpdateUi())
    val state: StateFlow<UpdateUi> = _state.asStateFlow()

    private var popupShownFor = 0L

    /**
     * Runs every time the app is opened (a few seconds after, so startup stays fast), at most once per 5 minutes;
     * [manual] checks always run and report "up to date". An update found automatically also opens a pop-up.
     */
    fun check(manual: Boolean = false) {
        val last = prefs.getLong("last_check", 0L)
        if (!manual && (nowMs() - last < 5 * 60_000L || _state.value.checking || _state.value.downloading)) return
        scope.launch {
            if (!manual) kotlinx.coroutines.delay(2_500)
            _state.value = _state.value.copy(checking = true, problem = null, upToDate = false)
            val info = try {
                val c = URL(feedUrl).openConnection() as HttpURLConnection
                c.connectTimeout = 10_000; c.readTimeout = 15_000
                try { if (c.responseCode == 200) UpdateParser.parse(c.inputStream.bufferedReader().use { it.readText() }) else null } finally { c.disconnect() }
            } catch (e: Exception) { _state.value = _state.value.copy(checking = false, problem = if (manual) UpdateProblem.NETWORK else null); return@launch }
            prefs.edit().putLong("last_check", nowMs()).apply()
            val offer = info != null && UpdatePolicy.shouldOffer(
                installedCode, info, prefs.getLong("later_code", 0L).takeIf { it > 0 }, prefs.getLong("later_at", 0L).takeIf { it > 0 }, nowMs(),
            ) || (manual && info != null && info.versionCode > installedCode)
            val popup = offer && !manual && info != null && popupShownFor != info.versionCode
            if (popup) popupShownFor = info!!.versionCode
            _state.value = _state.value.copy(checking = false, available = if (offer) info else null, upToDate = manual && !offer, popup = popup || (_state.value.popup && offer))
        }
    }

    fun hidePopup() { _state.value = _state.value.copy(popup = false) }

    fun later() {
        _state.value.available?.let { prefs.edit().putLong("later_code", it.versionCode).putLong("later_at", nowMs()).apply() }
        _state.value = _state.value.copy(available = null, problem = null, popup = false)
    }

    fun clearProblem() { _state.value = _state.value.copy(problem = null) }

    /** Download, verify, then open Android's installer. The first time, Android asks the customer to allow installs from this app. */
    fun update() {
        val info = _state.value.available ?: return
        if (_state.value.downloading) return
        if (!context.packageManager.canRequestPackageInstalls()) {
            _state.value = _state.value.copy(problem = UpdateProblem.PERMISSION_NEEDED)
            runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        scope.launch {
            _state.value = _state.value.copy(downloading = true, percent = 0, problem = null, popup = false)
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "update.apk")
            try {
                val c = URL(info.apkUrl).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                val md = MessageDigest.getInstance("SHA-256")
                try {
                    if (c.responseCode != 200) throw java.io.IOException("http ${c.responseCode}")
                    val total = c.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
                    var done = 0L
                    c.inputStream.use { ins -> file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buf); if (n < 0) break
                            out.write(buf, 0, n); md.update(buf, 0, n); done += n
                            if (total > 0) _state.value = _state.value.copy(percent = (done * 100 / total).toInt().coerceIn(0, 100))
                        }
                    } }
                } finally { c.disconnect() }
                val sha = md.digest().joinToString("") { "%02x".format(it) }
                if (!sha.equals(info.sha256, ignoreCase = true)) { file.delete(); _state.value = _state.value.copy(downloading = false, problem = UpdateProblem.CORRUPT); return@launch }
            } catch (e: Exception) {
                file.delete(); _state.value = _state.value.copy(downloading = false, problem = UpdateProblem.NETWORK); return@launch
            }
            _state.value = _state.value.copy(downloading = false, percent = 100)
            try {
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e: Exception) { _state.value = _state.value.copy(problem = UpdateProblem.INSTALL_FAILED) }
        }
    }
}
