package ooo.penguin.remote

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class UpdateSourcesTest {
    private val tag = "desktop-v0.1.15"
    private val root = "https://penguin-remote-client-releases.oss-cn-beijing.aliyuncs.com"
    private val manifest = "penguin-release-download-manifest\t1\t$tag\n" +
        "probe\tsmall\tprobe-64k.bin\t65536\t${"a".repeat(64)}\n" +
        "probe\tlarge\tprobe-1m.bin\t1048576\t${"b".repeat(64)}\n"
    private val requests = ConcurrentLinkedQueue<String>()

    private fun metadata(url: String, limit: Int, stage: ProbeStage): String {
        stage.remainingMillis()
        requests.add(url)
        return when (url) {
            "https://api.github.com/repos/Prism-Shadow/penguin-remote-client/releases/latest" ->
                """{"tag_name":"$tag","draft":false,"prerelease":false}"""
            "$root/latest.json" ->
                """{"schemaVersion":1,"tag":"$tag","version":"0.1.15","releaseBaseUrl":"$root/releases/$tag"}"""
            "$root/releases/$tag/release-download-manifest.tsv" -> manifest
            else -> throw IOException(url)
        }.also { require(it.length <= limit) }
    }

    private fun select(githubMs: Long, ossMs: Long, unavailable: String = ""): Boolean {
        val clock = AtomicLong()
        return UpdateSources(::metadata, { url, size, digest, timeout, _ ->
            requests.add(url)
            if (unavailable.isNotEmpty() && url.startsWith(unavailable)) throw IOException()
            if (size == 65536L) {
                assertEquals("a".repeat(64), digest)
                assertEquals(5000, timeout)
            } else {
                assertEquals(1048576L, size)
                assertEquals("b".repeat(64), digest)
                assertEquals(8000, timeout)
                val elapsed = if (url.startsWith(root)) ossMs else githubMs
                clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(elapsed))
            }
        }, clock::get).preferGitHub()
    }

    @Test fun usesDesktopFilesAndSkipsLargeOssProbeAtThreshold() {
        assertTrue(select(4000, 500))
        val github = "https://github.com/Prism-Shadow/penguin-remote-client/releases/download/$tag"
        assertTrue(requests.contains("$github/probe-64k.bin"))
        assertTrue(requests.contains("$root/releases/$tag/probe-64k.bin"))
        assertTrue(requests.contains("$github/probe-1m.bin"))
        assertFalse(requests.contains("$root/releases/$tag/probe-1m.bin"))
    }

    @Test fun slowGitHubRequiresMoreThanFiftyPercentImprovement() {
        assertTrue(select(6000, 4100))
        assertFalse(select(6000, 3900))
    }

    @Test fun skipsLargeFilesIfOnlyOneSourceWorks() {
        assertFalse(select(1000, 1000, "https://github.com/"))
        assertTrue(select(1000, 1000, "$root/releases/$tag/probe"))
        assertFalse(requests.any { it.endsWith("probe-1m.bin") })
    }

    @Test fun invalidOrUnavailableProbeMetadataKeepsAndroidDefault() {
        val sources = UpdateSources({ url, limit, stage ->
            metadata(url, limit, stage).replace("probe-64k.bin", "../other.bin")
        }, { _, _, _, _, _ -> fail("Unexpected probe") })
        assertFalse(sources.preferGitHub())
        assertFalse(UpdateSources({ _, _, _ -> throw IOException() }).preferGitHub())
    }

    @Test fun ossPointerTimeoutKeepsOssFirstEvenWhenGitHubResponds() {
        val sources = UpdateSources({ url, limit, stage ->
            if (url == "$root/latest.json") throw SocketTimeoutException()
            metadata(url, limit, stage)
        })
        assertFalse(sources.preferGitHub())
        assertTrue(requests.any { it.endsWith("/releases/latest") })
        assertFalse(requests.any { it.endsWith(".tsv") })
    }

    @Test fun laggingOssDesktopVersionKeepsOssFirstForAndroid() {
        val sources = UpdateSources({ url, limit, stage ->
            val text = metadata(url, limit, stage)
            if (url == "$root/latest.json") text.replace("0.1.15", "0.1.14") else text
        })
        assertFalse(sources.preferGitHub())
        assertFalse(requests.any { it.endsWith(".tsv") })
    }

    @Test fun cancellationPropagatesInsteadOfSelectingAnotherSource() {
        val sources = UpdateSources({ _, _, _ -> Thread.sleep(3000); "" })
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedException::class.java) { sources.preferGitHub() }
        } finally {
            Thread.interrupted()
        }
    }
}
