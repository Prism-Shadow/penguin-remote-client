package ooo.penguin.remote

import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

private const val OSS_ROOT = "https://penguin-remote-client-releases.oss-cn-beijing.aliyuncs.com"
private const val GITHUB_ROOT = "https://github.com/$REPO/releases/download"
private const val GITHUB_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
private const val SMALL = 64 * 1024L
private const val LARGE = 1024 * 1024L
private val desktopTag = Regex("""desktop-v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")

// Interrupting a worker alone may leave it blocked in HttpsURLConnection.
internal class ProbeStage(
    private val deadline: Long,
    private val connect: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    private val active = mutableSetOf<HttpsURLConnection>()
    private var closed = false

    @Synchronized fun remainingMillis(): Int {
        if (closed || Thread.currentThread().isInterrupted) throw InterruptedException()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw SocketTimeoutException("Probe deadline exceeded")
        return maxOf(1, TimeUnit.NANOSECONDS.toMillis(remaining).toInt())
    }

    @Synchronized fun open(url: URL): HttpsURLConnection {
        remainingMillis()
        return connect(url).also { active.add(it) }
    }

    fun release(connection: HttpsURLConnection) {
        if (synchronized(this) { active.remove(connection) }) connection.disconnect()
    }

    fun <T> run(pool: ExecutorService, tasks: List<Callable<T>>): List<T?> {
        try {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return List(tasks.size) { null }
            val futures = pool.invokeAll(tasks, remaining, TimeUnit.NANOSECONDS)
            return futures.map { if (it.isCancelled) null else it.get() }
        } finally {
            val pending = synchronized(this) {
                closed = true
                active.toList().also { active.clear() }
            }
            pending.forEach { it.disconnect() }
        }
    }
}

// Only use the desktop release to locate probes. The Android manifest pins both APKs.
internal class UpdateSources(
    private val readText: (String, Int, ProbeStage) -> String = UpdateNetwork::readText,
    private val probe: (String, Long, String, Int, ProbeStage) -> Unit = UpdateNetwork::probe,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private data class Probe(val name: String, val size: Long, val digest: String)

    private fun manifest(base: String, tag: String, stage: ProbeStage): Pair<Probe, Probe> {
        val lines = readText("$base/release-download-manifest.tsv", 4096, stage).split('\n')
        require(lines.size == 4 && lines.last().isEmpty())
        require(lines.first() == "penguin-release-download-manifest\t1\t$tag")
        fun parse(line: String, label: String, name: String, size: Long): Probe {
            val fields = line.split('\t')
            require(fields.size == 5 && fields.take(4) == listOf("probe", label, name, size.toString()))
            require(fields.last().matches(Regex("[0-9a-f]{64}")))
            return Probe(name, size, fields.last())
        }
        return parse(lines[1], "small", "probe-64k.bin", SMALL) to
            parse(lines[2], "large", "probe-1m.bin", LARGE)
    }

    fun preferGitHub(): Boolean {
        val pool = Executors.newFixedThreadPool(2)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(26)
        // A socket read timeout alone does not bound a slow trickle or a redirect.
        fun <T> runStage(timeoutMs: Int, vararg tasks: (ProbeStage) -> T): List<T?> {
            val now = System.nanoTime()
            val remaining = minOf(TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong()), deadline - now)
            val stage = ProbeStage(now + remaining)
            val requests = tasks.map { task ->
                Callable {
                    try {
                        task(stage)
                    } catch (_: Exception) {
                        // A failed request only disqualifies its own result.
                        null
                    }
                }
            }
            return stage.run(pool, requests)
        }

        fun measure(base: String, file: Probe, timeoutMs: Int, stage: ProbeStage): Long {
            val start = nanoTime()
            probe("$base/${file.name}", file.size, file.digest, timeoutMs, stage)
            val elapsed = maxOf(1, TimeUnit.NANOSECONDS.toMillis(nanoTime() - start))
            return file.size * 1000 / elapsed
        }

        try {
            val (githubTag, ossTag) = runStage(8000, {
                val json = JSONObject(readText(GITHUB_LATEST, 1024 * 1024, it))
                require(json.get("draft") == false && json.get("prerelease") == false)
                json.getString("tag_name").also { require(desktopTag.matches(it)) }
            }, {
                val json = JSONObject(readText("$OSS_ROOT/latest.json", 16384, it))
                val tag = json.getString("tag")
                require(desktopTag.matches(tag) && json.get("schemaVersion") == 1)
                require(json.get("version") == tag.removePrefix("desktop-v"))
                require(json.get("releaseBaseUrl") == "$OSS_ROOT/releases/$tag")
                tag
            })
            // A missing or lagging desktop mirror says nothing about Android APK availability.
            val tag = ossTag ?: return false
            if (githubTag != null && githubTag != tag) return false
            val github = "$GITHUB_ROOT/$tag"
            val oss = "$OSS_ROOT/releases/$tag"
            val (small, large) = runStage(5000, { manifest(oss, tag, it) }).first()
                ?: runStage(5000, { manifest(github, tag, it) }).first() ?: return false
            val (ghSmall, ossSmall) = runStage(5000,
                { measure(github, small, 5000, it) }, { measure(oss, small, 5000, it) })
            if (ghSmall == null) return false
            if (ossSmall == null) return true

            val ghSpeed = runStage(8000, { measure(github, large, 8000, it) }).first() ?: 0L
            if (ghSpeed >= 256 * 1024) return true
            val ossSpeed = runStage(8000, { measure(oss, large, 8000, it) }).first() ?: 0L
            return ossSpeed <= ghSpeed * 1.5
        } finally {
            pool.shutdownNow()
        }
    }
}
