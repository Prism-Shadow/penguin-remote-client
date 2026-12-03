package ooo.penguin.remote

import android.net.Uri
import org.json.JSONObject
import java.net.URI

internal object RemoteWebFlow {
    const val GO_ORIGIN = "https://go.penguin.ooo"
    const val LANDING_URL = "$GO_ORIGIN/?page=remote"
    const val LOGIN_BRIDGE = "PenguinRemoteResult"
    val loginUrl: String = Uri.parse("$GO_ORIGIN/api/auth/oauth/login").buildUpon()
        .appendQueryParameter("return_to", "/?page=remote")
        .build().toString()

    private val loginHosts = setOf("qying.site", "github.com", "watcha.cn", "www.watcha.cn")

    fun isGo(url: Uri) = httpsHost(url) == "go.penguin.ooo"

    fun isLanding(url: Uri) =
        isGo(url) && url.path == "/" && url.getQueryParameter("page") == "remote"

    fun isLoginFailure(url: Uri) =
        isGo(url) && url.path == "/" && url.getQueryParameter("auth_error") != null

    fun isTrustedLoginPage(url: Uri): Boolean {
        val host = httpsHost(url) ?: return false
        return if (isGo(url)) url.path.orEmpty().startsWith("/api/auth/oauth/") else host in loginHosts
    }

    fun isGatewayLogin(url: Uri, tunnel: Uri): Boolean {
        if (!isGo(url) || url.path != "/api/auth/oauth/login") return false
        val returnTo = url.getQueryParameter("return_to") ?: return false
        return sameOrigin(Uri.parse(returnTo), tunnel)
    }

    fun sameOrigin(url: Uri, target: Uri) = httpsHost(url)?.let { it == httpsHost(target) } == true

    fun isBrowserLink(url: Uri): Boolean {
        val parsed = try {
            URI(url.toString())
        } catch (_: java.net.URISyntaxException) {
            return false
        }
        val host = parsed.host?.lowercase()?.trimEnd('.') ?: return false
        return parsed.scheme in setOf("https", "http") && parsed.rawUserInfo == null &&
            host != "localhost" && !host.endsWith(".localhost") && !host.startsWith("127.") &&
            host != "[::1]" && host != "0.0.0.0"
    }

    fun tunnelUrl(body: String): Uri? {
        val devices = JSONObject(body).getJSONArray("devices")
        var firstSlot = Int.MAX_VALUE
        var selected: Uri? = null
        for (deviceIndex in 0 until devices.length()) {
            val device = devices.getJSONObject(deviceIndex)
            if (device.getString("status") != "authorized" || !device.isNull("revokedAt")) continue
            val tunnels = device.getJSONArray("tunnels")
            for (tunnelIndex in 0 until tunnels.length()) {
                val tunnel = tunnels.getJSONObject(tunnelIndex)
                if (tunnel.getString("status") != "active" || !tunnel.isNull("revokedAt")) continue
                val slot = tunnel.getInt("slotIndex")
                if (slot <= 0 || (selected != null && slot >= firstSlot)) continue
                val url = Uri.parse(tunnel.getString("publicUrl"))
                val host = httpsHost(url) ?: continue
                if (!host.contains('.') || host != tunnel.getString("publicHost").lowercase() ||
                    isGo(url) || url.query != null || url.fragment != null
                ) continue
                firstSlot = slot
                selected = url
            }
        }
        return selected
    }

    fun devicesScript(probe: String) = """
        (() => {
            if (location.origin !== "$GO_ORIGIN" || location.pathname !== "/" ||
                new URLSearchParams(location.search).get("page") !== "remote") return;
            const probe = ${JSONObject.quote(probe)};
            const controller = new AbortController();
            const timeout = setTimeout(() => controller.abort(), 15000);
            fetch("/api/remote/devices", {
                credentials: "same-origin",
                redirect: "error",
                cache: "no-store",
                signal: controller.signal
            }).then(async response => {
                window.$LOGIN_BRIDGE.postMessage(JSON.stringify({
                    probe, status: response.status, body: response.ok ? await response.text() : ""
                }));
            }).catch(() => {
                window.$LOGIN_BRIDGE.postMessage(JSON.stringify({probe, status: 0}));
            }).finally(() => clearTimeout(timeout));
        })();
    """.trimIndent()

    private fun httpsHost(url: Uri): String? {
        val parsed = try {
            URI(url.toString())
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (parsed.scheme != "https" || parsed.rawUserInfo != null ||
            (parsed.port != -1 && parsed.port != 443)
        ) return null
        return parsed.host?.lowercase()
    }
}
