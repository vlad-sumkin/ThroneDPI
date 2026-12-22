package io.nekohasekai.sagernet.antidpi

import org.json.JSONArray
import org.json.JSONObject

/**
 * Patches generated sing-box (and Xray) JSON configs so that every outbound
 * dials through the local Anti-DPI SOCKS5 proxy at 127.0.0.1:<port>.
 */
object AntiDpiConfigPatcher {

    const val OUTBOUND_TAG = "antidpi-front"
    private const val LOOPBACK = "127.0.0.1"

    private val NON_DIALING_TYPES = setOf(
        "direct", "block", "dns", "selector", "urltest",
    )

    private val UDP_TUNNEL_TYPES = setOf(
        "wireguard", "tuic", "hysteria", "hysteria2", "amneziawg", "masque", "quic",
    )

    /** Returns patched sing-box JSON string, or [coreConfig] unchanged on parse errors. */
    fun patchSingBox(coreConfig: String, port: Int, proxyUdp: Boolean): String {
        if (port !in 1024..65535 || coreConfig.isBlank()) return coreConfig
        return runCatching {
            val root = JSONObject(coreConfig)
            val outbounds = root.optJSONArray("outbounds") ?: return coreConfig
            var patchedAny = false
            var hasFront = false

            for (i in 0 until outbounds.length()) {
                val obj = outbounds.optJSONObject(i) ?: continue
                val tag = obj.optString("tag")
                if (tag == OUTBOUND_TAG) {
                    hasFront = true
                    continue
                }
                val type = obj.optString("type").lowercase()
                if (type in NON_DIALING_TYPES) continue
                if (!proxyUdp && type in UDP_TUNNEL_TYPES) continue
                // Preserve existing chain detours; only attach to outbounds that dial the network directly.
                if (obj.optString("detour").isNotEmpty()) continue
                if (isLoopback(obj.optString("server"))) continue
                // Ignore custom/endpoint objects without a remote server field.
                if (!obj.has("server") && type != "custom") continue

                obj.put("detour", OUTBOUND_TAG)
                patchedAny = true
            }

            if (patchedAny && !hasFront) {
                outbounds.put(
                    JSONObject()
                        .put("type", "socks")
                        .put("tag", OUTBOUND_TAG)
                        .put("server", LOOPBACK)
                        .put("server_port", port)
                        .put("version", "5")
                )
                root.put("outbounds", outbounds)
            }
            if (patchedAny) root.toString() else coreConfig
        }.getOrDefault(coreConfig)
    }

    /** Patches an Xray JSON config so its non-loopback outbounds chain through Anti-DPI SOCKS5. */
    fun patchXray(xrayConfig: String?, port: Int): String? {
        if (xrayConfig.isNullOrBlank() || port !in 1024..65535) return xrayConfig
        return runCatching {
            val root = JSONObject(xrayConfig)
            val outbounds = root.optJSONArray("outbounds") ?: return xrayConfig
            var patchedAny = false
            var hasFront = false

            for (i in 0 until outbounds.length()) {
                val obj = outbounds.optJSONObject(i) ?: continue
                val tag = obj.optString("tag")
                if (tag == OUTBOUND_TAG) {
                    hasFront = true
                    continue
                }
                val protocol = obj.optString("protocol").lowercase()
                if (protocol == "freedom" || protocol == "blackhole" || protocol == "dns") continue
                val stream = obj.optJSONObject("streamSettings")
                if (stream?.optJSONObject("sockopt")?.optString("dialerProxy")?.isNotEmpty() == true) continue
                if (obj.optJSONObject("proxySettings")?.optString("tag")?.isNotEmpty() == true) continue
                if (xrayHasLoopbackTarget(obj)) continue

                obj.put("proxySettings", JSONObject().put("tag", OUTBOUND_TAG))
                patchedAny = true
            }

            if (patchedAny && !hasFront) {
                outbounds.put(
                    JSONObject()
                        .put("tag", OUTBOUND_TAG)
                        .put("protocol", "socks")
                        .put(
                            "settings",
                            JSONObject().put(
                                "servers",
                                JSONArray().put(
                                    JSONObject()
                                        .put("address", LOOPBACK)
                                        .put("port", port)
                                )
                            )
                        )
                )
                root.put("outbounds", outbounds)
            }
            if (patchedAny) root.toString() else xrayConfig
        }.getOrDefault(xrayConfig)
    }

    private fun xrayHasLoopbackTarget(outbound: JSONObject): Boolean {
        val settings = outbound.optJSONObject("settings") ?: return false
        val servers = settings.optJSONArray("servers")
        if (servers != null && servers.length() > 0) {
            return isLoopback(servers.optJSONObject(0)?.optString("address").orEmpty())
        }
        val vnext = settings.optJSONArray("vnext")
        if (vnext != null && vnext.length() > 0) {
            return isLoopback(vnext.optJSONObject(0)?.optString("address").orEmpty())
        }
        return false
    }

    private fun isLoopback(host: String): Boolean {
        val normalized = host.trim().lowercase()
        return normalized == "127.0.0.1" || normalized == "::1" || normalized == "localhost"
    }
}
