package ooo.penguin.remote

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future

class UpdateFileProvider : FileProvider()

internal class AppUpdateManager(
    private val activity: Activity,
    private val canPrompt: () -> Boolean,
    private val onChecking: (Boolean) -> Unit,
    private val onOffer: () -> Unit,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val preferences = activity.getSharedPreferences("app_updates", Activity.MODE_PRIVATE)
    private val packages = activity.packageManager
    private val installed = packages.getPackageInfo(activity.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val version = installed.versionName.orEmpty()
    private val directory = File(activity.cacheDir, "app-updates")
    private var resumed = false
    var checking = false
        private set
    private var manual = false
    private var offer: AppUpdate? = null
    private var dialog: AlertDialog? = null
    private var download: Future<*>? = null
    private var ready: File? = null
    private var waitingForPermission = false

    fun resume() {
        resumed = true
        if (waitingForPermission) {
            waitingForPermission = false
            if (!packages.canRequestPackageInstalls()) {
                ready?.delete()
                ready = null
                message(R.string.update_permission_denied)
            }
        }
        check(false)
        present()
    }

    fun pause() { resumed = false }

    fun save(state: Bundle) {
        if (waitingForPermission) state.putString("pending_update", ready?.name)
    }

    fun restore(state: Bundle?) {
        // The OS may recreate the activity when unknown-source access changes.
        val pending = state?.getString("pending_update")
        if (pending != null && pending.matches(Regex("remote-[0-9]+[.]apk"))) {
            ready = File(directory, pending).takeIf { it.isFile }
            waitingForPermission = ready != null
        }
        worker.execute {
            directory.listFiles()?.filter { it.name != pending && it.lastModified() < System.currentTimeMillis() - UPDATE_DAY }
                ?.forEach { it.delete() }
        }
    }

    fun close() {
        resumed = false
        dialog?.dismiss()
        worker.shutdownNow()
        main.removeCallbacksAndMessages(null)
    }

    fun check(userInitiated: Boolean) {
        if (offer != null || download != null || ready != null) {
            if (userInitiated) onOffer()
            present()
            return
        }
        if (dialog != null) return
        if (userInitiated) manual = true
        if (checking) return
        val now = System.currentTimeMillis()
        if (!manual && preferences.getLong("installed", 0) == installed.longVersionCode &&
            (withinInterval(now, preferences.getLong("success", 0), UPDATE_DAY) ||
                withinInterval(now, preferences.getLong("attempt", 0), UPDATE_RETRY))) return

        checking = true
        onChecking(true)
        preferences.edit().apply {
            if (preferences.getLong("installed", 0) != installed.longVersionCode) clear()
            putLong("installed", installed.longVersionCode)
            putLong("attempt", now)
        }.apply()
        worker.execute {
            val release = try { UpdateNetwork.latest() } catch (_: Exception) { null }
            main.post {
                if (worker.isShutdown) return@post
                checking = false
                onChecking(false)
                val finished = System.currentTimeMillis()
                if (release != null) preferences.edit().putLong("success", finished).apply()
                when {
                    release == null -> if (manual) message(R.string.update_failed)
                    !release.isNewerThan(installed.longVersionCode) -> if (manual) message(R.string.update_latest)
                    manual || preferences.getLong("promptCode", 0) != release.code ||
                        !withinInterval(finished, preferences.getLong("promptTime", 0), UPDATE_DAY) -> {
                        offer = release
                        onOffer()
                        present()
                    }
                }
                manual = false
            }
        }
    }

    fun dismissForNotification() {
        // A progress dialog owns its download callbacks. Dismiss the window without cancelling the job.
        dialog?.dismiss()
        if (download == null) dialog = null
    }

    fun present() {
        if (!resumed || !activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed ||
            waitingForPermission || !canPrompt()) return
        dialog?.let {
            if (download != null && !it.isShowing) it.show()
            return
        }
        ready?.let { install(it); return }
        val release = offer ?: return
        offer = null
        preferences.edit().putLong("promptCode", release.code).putLong("promptTime", System.currentTimeMillis()).apply()
        dialog = AlertDialog.Builder(activity, R.style.UpdateDialog)
            .setTitle(R.string.update_found)
            .setMessage(activity.getString(R.string.update_detail, version, release.version))
            .setNegativeButton(R.string.update_later, null)
            .setPositiveButton(R.string.update_now) { _, _ -> startDownload(release) }
            .setOnDismissListener { if (dialog === it) dialog = null }
            .show()
    }

    private fun startDownload(update: AppUpdate) {
        val progress = AlertDialog.Builder(activity, R.style.UpdateDialog)
            .setTitle(R.string.update_downloading)
            .setMessage(activity.getString(R.string.update_percent, 0))
            .setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            .setOnCancelListener {
                download?.cancel(true)
                download = null
                dialog = null
            }.show()
        progress.setCanceledOnTouchOutside(false)
        dialog = progress
        download = worker.submit {
            var apk: File? = null
            val result = runCatching {
                directory.mkdirs()
                val file = File.createTempFile("remote-", ".apk", directory)
                apk = file
                UpdateNetwork.download(update, file) { percent ->
                    main.post {
                        if (dialog === progress) progress.setMessage(activity.getString(R.string.update_percent, percent))
                    }
                }
                main.post { if (dialog === progress) progress.setMessage(activity.getString(R.string.update_verifying)) }
                requireCompatiblePackage(file, update)
                file
            }
            if (result.isFailure) apk?.delete()
            main.post {
                if (worker.isShutdown || dialog !== progress) {
                    apk?.delete()
                    return@post
                }
                progress.dismiss()
                dialog = null
                download = null
                ready = result.getOrNull()
                if (ready == null) message(R.string.update_invalid)
                // Wait until the activity window has focus again before starting another activity.
                present()
            }
        }
    }

    private fun requireCompatiblePackage(file: File, update: AppUpdate) {
        val archive = requireNotNull(packages.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES))
        require(archive.packageName == installed.packageName && archive.longVersionCode == update.code &&
            archive.versionName == update.version && archive.longVersionCode > installed.longVersionCode)
        val signers = installed.signingInfo?.apkContentsSigners?.toSet()
        require(!signers.isNullOrEmpty() && signers == archive.signingInfo?.apkContentsSigners?.toSet())
    }

    private fun install(file: File) {
        try {
            if (!packages.canRequestPackageInstalls()) {
                waitingForPermission = true
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.packageName)))
                return
            }
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".updates", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            ready = null
        } catch (_: RuntimeException) {
            waitingForPermission = false
            ready = null
            file.delete()
            message(R.string.update_install_failed)
        }
    }

    private fun message(id: Int) {
        if (resumed) Toast.makeText(activity, id, Toast.LENGTH_SHORT).show()
    }
}
