package ooo.penguin.remote

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal const val UPDATE_DAY = 24 * 60 * 60 * 1000L
internal const val UPDATE_RETRY = 30 * 60 * 1000L

internal fun withinInterval(now: Long, previous: Long, interval: Long) =
    previous > 0 && now - previous in 0 until interval

private const val OSS = "https://download.qying.site/releases/android"
private const val REPO = "Prism-Shadow/penguin-remote-client"
private const val MAX_MANIFEST = 16384

internal data class AppUpdate(val version: String, val code: Long, val size: Long, val digest: String) {
    fun isNewerThan(installedCode: Long) = code > installedCode

    private val path get() = "android-v$version/penguin-remote-android-$version.apk"
    val urls get() = listOf("$OSS/$path", "https://github.com/$REPO/releases/download/$path")

    companion object {
        fun parse(raw: String): AppUpdate {
            val json = JSONObject(raw)
            fun number(key: String): Long = when (val value = json.get(key)) {
                is Int -> value.toLong()
                is Long -> value
                else -> error("Invalid $key")
            }
            require(number("schemaVersion") == 2L)
            val version = json.get("versionName") as String
            require(version.matches(Regex("""[0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9}""")))
            val update = AppUpdate(version, number("versionCode"), number("size"), json.get("sha256") as String)
            require(update.code in 1..2100000000L && update.size in 1..150L * 1024 * 1024)
            require(update.digest.matches(Regex("[0-9a-f]{64}")))
            require(json.get("tag") == "android-v$version" && json.get("apkFile") == update.path.substringAfter('/'))
            require(json.get("apkUrl") == update.urls.first() && json.get("githubApkUrl") == update.urls.last())
            return update
        }
    }

    fun copyVerified(input: InputStream, file: File, progress: (Int) -> Unit) {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        var percent = -1
        file.outputStream().use { output ->
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer)
                if (count == -1) break
                total += count
                require(total <= size)
                hash.update(buffer, 0, count)
                output.write(buffer, 0, count)
                val value = (total * 100 / size).toInt()
                if (value != percent) {
                    percent = value
                    progress(value)
                }
            }
        }
        require(total == size && hash.digest().joinToString("") { "%02x".format(it) } == digest)
    }
}

internal object UpdateNetwork {
    fun latest(): AppUpdate = withMirror(
        listOf("$OSS/latest.json", "https://raw.githubusercontent.com/$REPO/android-latest/latest.json")
    ) { url ->
        fetch(url, 5000) { input ->
            val buffer = ByteArray(MAX_MANIFEST + 1)
            var offset = 0
            while (offset < buffer.size) {
                val count = input.read(buffer, offset, buffer.size - offset)
                if (count == -1) break
                offset += count
            }
            require(offset <= MAX_MANIFEST)
            AppUpdate.parse(String(buffer, 0, offset, Charsets.UTF_8))
        }
    }

    fun download(update: AppUpdate, file: File, progress: (Int) -> Unit) {
        withMirror(update.urls) { url ->
            fetch(url, 15000) { input -> update.copyVerified(input, file, progress) }
        }
    }

    private fun <T> withMirror(urls: List<String>, action: (String) -> T): T = try {
        action(urls.first())
    } catch (e: Exception) {
        if (e is InterruptedException || Thread.currentThread().isInterrupted) throw e
        action(urls.last())
    }

    private fun <T> fetch(url: String, timeout: Int, read: (InputStream) -> T): T {
        var target = URL(url)
        // GitHub release links redirect to short-lived asset URLs. Never follow arbitrary redirects.
        repeat(2) {
            val connection = target.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 5000
                connection.readTimeout = timeout
                connection.setRequestProperty("Accept-Encoding", "identity")
                when (connection.responseCode) {
                    200 -> return connection.inputStream.use(read)
                    301, 302, 303, 307, 308 -> {
                        require(target.host == "github.com")
                        target = URL(connection.getHeaderField("Location"))
                        require(target.protocol == "https" && target.userInfo == null && target.port == -1 &&
                            target.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com"))
                    }
                    else -> throw IOException("Update request failed")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }
}
