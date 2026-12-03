package ooo.penguin.remote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID

internal class HarnessDownload(private val activity: Activity) {
    private data class Transfer(
        val id: String,
        val file: File,
        val sink: OutputStream,
        val name: String,
        val mime: String,
    ) {
        fun remove() {
            runCatching { sink.close() }
            file.delete()
        }
    }

    private var receiving: Transfer? = null
    private var awaitingDestination: Transfer? = null
    private var saving = false

    fun removeAbandonedDownloads() {
        if (cleanedAbandonedDownloads) return
        cleanedAbandonedDownloads = true
        File(activity.cacheDir, STAGING_DIRECTORY).deleteRecursively()
    }

    fun receive(raw: String): String? {
        if (raw.length > MAX_BASE64 + 256) return "error"
        val message = runCatching { JSONObject(raw) }.getOrNull() ?: return "error"
        val operation = message.optString("op")
        if (operation == "busy") {
            notify(R.string.download_busy)
            return null
        }
        val id = message.optString("id")
        if (!ID.matches(id)) return "error"
        return try {
            when (operation) {
                "begin" -> begin(id, message.optString("name"), message.optString("mime"))
                "chunk" -> {
                    val transfer = receiving?.takeIf { it.id == id } ?: return "error"
                    val encoded = message.optString("data")
                    require(encoded.length <= MAX_BASE64)
                    transfer.sink.write(Base64.decode(encoded, Base64.NO_WRAP))
                    "ok"
                }
                "finish" -> {
                    val transfer = receiving?.takeIf { it.id == id } ?: return "error"
                    transfer.sink.close()
                    awaitingDestination = transfer
                    receiving = null
                    openDestination(transfer)
                    "ok"
                }
                "error" -> {
                    val transfer = receiving
                    if (transfer == null || transfer.id == id) {
                        cancelTransfer()
                        notify(R.string.download_failed)
                    }
                    "ok"
                }
                else -> "error"
            }
        } catch (_: Exception) {
            cancelTransfer()
            "error"
        }
    }

    private fun begin(id: String, name: String, mime: String): String {
        if (receiving != null || awaitingDestination != null || saving) {
            notify(R.string.download_busy)
            return "busy"
        }
        val directory = File(activity.cacheDir, STAGING_DIRECTORY)
        check(directory.isDirectory || directory.mkdir())
        val file = File.createTempFile("harness-", ".part", directory)
        val sink = try {
            file.outputStream().buffered()
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        val safeName = name.substringAfterLast('/').substringAfterLast('\\')
            .filterNot(Char::isISOControl).trim().takeUnless { it.isEmpty() || it == "." || it == ".." }
        receiving = Transfer(id, file, sink, safeName ?: "download",
            mime.takeIf { MIME.matches(it) } ?: "application/octet-stream")
        return "ok"
    }

    @Suppress("DEPRECATION")
    private fun openDestination(transfer: Transfer) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = transfer.mime
            putExtra(Intent.EXTRA_TITLE, transfer.name)
        }
        try {
            activity.startActivityForResult(intent, REQUEST_CODE)
        } catch (_: Exception) {
            awaitingDestination = null
            transfer.remove()
            notify(R.string.download_save_failed)
        }
    }

    fun complete(resultCode: Int, uri: Uri?) {
        val transfer = awaitingDestination
        awaitingDestination = null
        if (resultCode != Activity.RESULT_OK) {
            transfer?.remove()
            return
        }
        if (uri?.scheme != "content") {
            transfer?.remove()
            notify(R.string.download_save_failed)
            return
        }

        saving = true
        Thread {
            val resolver = activity.contentResolver
            val saved = runCatching {
                checkNotNull(transfer)
                transfer.file.inputStream().use { input ->
                    checkNotNull(resolver.openOutputStream(uri, "wt")).use { output -> input.copyTo(output) }
                }
            }.isSuccess
            if (!saved) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            transfer?.remove()
            activity.runOnUiThread {
                saving = false
                if (!activity.isDestroyed) {
                    notify(if (saved) R.string.download_saved else R.string.download_save_failed)
                }
            }
        }.start()
    }

    fun cancelTransfer() {
        receiving?.remove()
        receiving = null
    }

    fun reset() {
        cancelTransfer()
        awaitingDestination?.remove()
        awaitingDestination = null
    }

    private fun notify(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    companion object {
        const val BRIDGE = "PenguinRemoteDownload"
        const val REQUEST_CODE = 0
        private const val STAGING_DIRECTORY = "harness-downloads"
        private const val MAX_BASE64 = 87_384 // Base64 length of 64 KiB
        private val ID = Regex("[a-f0-9-]{36}")
        private val MIME = Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")
        private var cleanedAbandonedDownloads = false
    }
}
