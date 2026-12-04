package com.capivaraec.smwc.app.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.util.Log
import com.capivaraec.smwc.core.update.AppRelease
import com.capivaraec.smwc.core.update.AppReleaseClient
import com.capivaraec.smwc.core.update.AppVersion
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

private const val TAG = "SmwcUpdate"

/** Where a manual update check is, for the Settings screen. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val latest: AppVersion) : UpdateState

    /** A newer release; [installable] is false when it has no APK or this is a debug build. */
    data class Available(val release: AppRelease, val installable: Boolean) : UpdateState

    /** Android must allow this app to install apps first (Settings → Install unknown apps). */
    data class NeedsPermission(val release: AppRelease) : UpdateState

    /** [progress] from 0 to 1, or null when the size is unknown. */
    data class Downloading(val release: AppRelease, val progress: Float?) : UpdateState

    /** Handed to Android's installer, which asks the user to confirm. */
    data class Installing(val release: AppRelease) : UpdateState
    data class Failed(val message: String, val release: AppRelease?) : UpdateState
}

/**
 * Checks GitHub for a newer release and installs its APK over this app with Android's
 * [PackageInstaller]; Android asks the user to confirm, and the app closes once it is updated.
 *
 * Only a release build can update itself: debug builds have their own package
 * (com.capivaraec.smwc.debug) and signing key, so the release APK would be a separate app.
 * Before installing, the APK is checked against GitHub's SHA-256, and Android's view of it must
 * be this app's package, a higher version and the same signing certificate as the installed app,
 * so a failure is explained here rather than as a vague installer error.
 */
class AppUpdater(
    private val context: Context,
    private val http: HttpClient,
    private val releases: AppReleaseClient,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var job: Job? = null

    private val installed: PackageInfo
        get() = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)

    /** The installed version name, e.g. "0.11.0" or "0.1.0-debug". */
    val installedVersionName: String get() = installed.versionName.orEmpty()

    /** Debug builds are a separate app (see the class comment), so they can't install releases. */
    val canSelfUpdate: Boolean get() = context.packageName == RELEASE_PACKAGE

    /** Whether Android lets this app install APKs ("Install unknown apps" for this app). */
    val canInstallPackages: Boolean get() = context.packageManager.canRequestPackageInstalls()

    fun check() {
        if (job?.isActive == true) return
        job = scope.launch {
            _state.value = UpdateState.Checking
            _state.value = runCatching { releases.latest() }.fold(
                onSuccess = { release ->
                    val current = AppVersion.parse(installedVersionName)
                    if (current != null && release.version <= current) {
                        UpdateState.UpToDate(release.version)
                    } else {
                        UpdateState.Available(release, installable = canSelfUpdate && release.apk != null)
                    }
                },
                onFailure = {
                    Log.w(TAG, "Could not check for updates", it)
                    UpdateState.Failed("Could not check for updates: ${it.message ?: it.javaClass.simpleName}", null)
                },
            )
        }
    }

    /** Downloads and installs [release]; asks for the install permission first if needed. */
    fun install(release: AppRelease) {
        if (job?.isActive == true) return
        val apk = release.apk ?: return
        if (!canSelfUpdate) return
        if (!canInstallPackages) {
            _state.value = UpdateState.NeedsPermission(release)
            return
        }
        job = scope.launch {
            try {
                _state.value = UpdateState.Downloading(release, progress = null)
                val file = download(release, apk.downloadUrl, apk.size, apk.sha256)
                verify(file)
                _state.value = UpdateState.Installing(release)
                startInstall(file)
            } catch (e: Exception) {
                Log.w(TAG, "Could not update to ${release.tag}", e)
                _state.value = UpdateState.Failed(e.message ?: e.javaClass.simpleName, release)
            }
        }
    }

    /** Called when the user comes back from the permission screen. */
    fun onResume() {
        val state = _state.value
        if (state is UpdateState.NeedsPermission && canInstallPackages) install(state.release)
    }

    private suspend fun download(release: AppRelease, url: String, expectedSize: Long, sha256: String?): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "smwc-backlog-${release.tag}.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        http.prepareGet(url) { timeout { requestTimeoutMillis = DOWNLOAD_TIMEOUT_MILLIS } }.execute { response ->
            if (response.status.value !in 200..299) throw UpdateException("Download failed (HTTP ${response.status.value})")
            val channel = response.bodyAsChannel()
            val total = expectedSize.takeIf { it > 0 }
            var read = 0L
            var lastReported = -1
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = channel.readAvailable(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    read += n
                    if (total != null) {
                        val percent = (read * 100 / total).toInt()
                        if (percent != lastReported) {
                            lastReported = percent
                            _state.value = UpdateState.Downloading(release, (read.toFloat() / total).coerceAtMost(1f))
                        }
                    }
                }
            }
            if (total != null && read != total) throw UpdateException("Download incomplete ($read of $total bytes)")
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha256 != null && actual != sha256) throw UpdateException("The download is corrupted (SHA-256 does not match GitHub's)")
        file
    }

    /** Checks the APK is an update Android will accept: same package and key, higher version. */
    private fun verify(file: File) {
        val current = installed
        val apk = context.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw UpdateException("The download is not a valid APK")
        if (apk.packageName != current.packageName) throw UpdateException("The APK is for another app (${apk.packageName})")
        if (apk.longVersionCode <= current.longVersionCode) {
            throw UpdateException("The APK is not newer than this version (${apk.versionName})")
        }
        if (signers(apk) != signers(current) || signers(apk).isEmpty()) {
            throw UpdateException("The APK is signed with a different key than this app, so Android would refuse it")
        }
    }

    private fun signers(info: PackageInfo): Set<String> =
        info.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()

    private suspend fun startInstall(file: File) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            // Once this app installed itself, later updates may skip the confirmation.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_INSTALL_STATUS)
                // Mutable: the installer adds the status extras.
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            installer.abandonSession(sessionId)
            throw e
        }
    }

    /** From [UpdateInstallReceiver]: the installer's answer. */
    internal fun onInstallStatus(status: Int, message: String?) {
        val release = (_state.value as? UpdateState.Installing)?.release
        _state.value = when (status) {
            // On success Android restarts nothing: the process is simply killed and replaced.
            PackageInstaller.STATUS_SUCCESS -> UpdateState.Idle
            // The user dismissed the confirmation: offer the update again.
            PackageInstaller.STATUS_FAILURE_ABORTED -> release?.let { UpdateState.Available(it, installable = true) } ?: UpdateState.Idle
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                UpdateState.Failed("Android refused the update: ${message ?: "incompatible package"}", release)
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateState.Failed("Not enough storage to install the update", release)
            else -> UpdateState.Failed("The update was not installed${message?.let { ": $it" }.orEmpty()}", release)
        }
        if (status != PackageInstaller.STATUS_FAILURE_ABORTED) File(context.cacheDir, "updates").deleteRecursively()
    }

    internal fun onConfirmationFailed() {
        val release = (_state.value as? UpdateState.Installing)?.release
        _state.value = UpdateState.Failed("Could not show the install confirmation", release)
    }

    companion object {
        const val RELEASE_PACKAGE = "com.capivaraec.smwc"
        internal const val ACTION_INSTALL_STATUS = "com.capivaraec.smwc.app.INSTALL_STATUS"
        private const val DOWNLOAD_TIMEOUT_MILLIS = 5 * 60_000L
    }
}

class UpdateException(message: String) : Exception(message)

/** Receives [PackageInstaller]'s status for an update; shows Android's confirmation when asked. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AppUpdater.ACTION_INSTALL_STATUS) return
        val updater = (context.applicationContext as com.capivaraec.smwc.app.SmwcApplication).updater
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            if (confirm == null) {
                updater.onConfirmationFailed()
                return
            }
            runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure {
                    Log.w(TAG, "Could not show the install confirmation", it)
                    updater.onConfirmationFailed()
                }
            return
        }
        updater.onInstallStatus(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}
