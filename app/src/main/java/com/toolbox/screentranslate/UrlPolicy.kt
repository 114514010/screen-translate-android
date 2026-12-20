package com.toolbox.screentranslate

import java.net.URI

/**
 * 出网地址策略（纯逻辑，无 Android 依赖，单测直接覆盖）。
 * 规则来自 screen-translate-spec/schema/server-api.md：
 *   https 随便用；http 只允许回环 / 私网 / .local；公网一律拒绝。
 */
object UrlPolicy {

    fun check(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return "地址为空"
        val u = try { URI(t) } catch (e: Exception) { return "地址格式不对，形如 http://192.168.1.5:5000" }
        val scheme = (u.scheme ?: "").lowercase()
        val host = (u.host ?: "").lowercase()
        if (scheme != "http" && scheme != "https") return "只支持 http/https"
        if (host.isEmpty()) return "缺少主机名"
        if (u.userInfo != null) return "地址里不要带用户名密码，token 单独填"
        if (scheme == "http" && !isPrivateHost(host)) {
            return "公网地址必须用 https —— 明文 http 会把整屏文本裸奔出网"
        }
        return null
    }

    fun isPrivateHost(h: String): Boolean {
        val host = h.lowercase()
        if (host == "localhost" || host == "::1" || host == "[::1]" || host.endsWith(".local")) return true
        if (host == "127.0.0.1" || host.startsWith("127.")) return true
        if (host.startsWith("10.")) return true
        if (host.startsWith("192.168.")) return true
        if (host.startsWith("169.254.")) return true
        return Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.").containsMatchIn(host)
    }
}
