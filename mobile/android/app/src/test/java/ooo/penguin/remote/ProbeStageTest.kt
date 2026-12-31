package ooo.penguin.remote

import org.junit.Assert.*
import org.junit.Test
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

class ProbeStageTest {
    private val github = "https://github.com/$REPO/releases/download/desktop-v0.1.15/probe-64k.bin"

    // Simulate a socket that ignores interruption and delivers a buffered redirect on disconnect.
    private class DelayedRedirect(url: URL, val onRequest: () -> Unit) : HttpsURLConnection(url) {
        val disconnected = CountDownLatch(1)

        override fun getResponseCode(): Int {
            onRequest()
            try {
                disconnected.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                disconnected.await(5, TimeUnit.SECONDS)
            }
            return 302
        }

        override fun getHeaderField(name: String) = "https://release-assets.githubusercontent.com/asset"
        override fun disconnect() = disconnected.countDown()
        override fun connect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "unused"
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = null
    }

    private fun verifyLateRedirect(cancel: Boolean) {
        val caller = Thread.currentThread()
        val connection = DelayedRedirect(URL(github)) {
            if (cancel) caller.interrupt()
        }
        val opens = AtomicInteger()
        val budget = if (cancel) 5000L else 1000L
        val stage = ProbeStage(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget)) {
            opens.incrementAndGet()
            connection
        }
        val pool = Executors.newSingleThreadExecutor()
        val request = Callable { UpdateNetwork.readText(github, 4096, stage) }
        try {
            if (cancel) {
                assertThrows(InterruptedException::class.java) { stage.run(pool, listOf(request)) }
            } else {
                assertNull(stage.run(pool, listOf(request)).single())
            }
            assertEquals(0L, connection.disconnected.count)
            assertTrue(connection.readTimeout in 1..budget)
            pool.shutdown()
            assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals("Redirect opened after cancellation or timeout", 1, opens.get())
        } finally {
            Thread.interrupted()
            connection.disconnect()
            pool.shutdownNow()
        }
    }

    @Test fun cancellationDisconnectsAndRejectsLateRedirect() = verifyLateRedirect(cancel = true)

    @Test fun deadlineDisconnectsAndRejectsLateRedirect() = verifyLateRedirect(cancel = false)
}
