package cn.kosync.app.utils

import java.net.URI

data class PeerEndpoint(
    val scheme: String,
    val host: String,
    val port: Int,
    val basePath: String = "",
) {
    fun baseUrl(): String {
        val formattedHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
        val isDefaultPort = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
        val portPart = if (isDefaultPort) "" else ":$port"
        return "$scheme://$formattedHost$portPart$basePath"
    }
}

object PeerSyncLogic {
    const val DEFAULT_PORT = 5000
    const val DEFAULT_LIMIT = 200
    const val MAX_LIMIT = 500
    const val PROBE_TIMEOUT_MS = 2000

    fun buildPeerId(deviceMark: String, msgId: Long): String {
        val mark = deviceMark.trim().ifEmpty { "unknown" }
        return "$mark:$msgId"
    }

    fun normalizeLimit(limit: Int): Int {
        if (limit <= 0) return DEFAULT_LIMIT
        return minOf(limit, MAX_LIMIT)
    }

    fun isBlankPeerId(peerId: String?): Boolean = peerId.isNullOrBlank()

    fun isDuplicate(existingId: Long?): Boolean = existingId != null && existingId > 0

    fun hasScheme(address: String): Boolean {
        val trimmed = address.trim()
        return trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)
    }

    /**
     * 解析 Peer 端点：
     * - 带 http:// 或 https:// 时以完整 URL 为准（忽略独立端口框，未写端口按 80/443，保留子路径如 /kosync）
     * - 不带协议时按旧版纯 IP/域名 + port 解析
     */
    fun parseEndpoint(rawAddress: String, rawPort: Int): PeerEndpoint? {
        val trimmed = rawAddress.trim()
        if (trimmed.isBlank()) return null

        if (hasScheme(trimmed)) {
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty() || !uri.rawUserInfo.isNullOrEmpty()) {
                return null
            }
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
            if (!isValidPort(port)) return null
            val basePath = (uri.rawPath ?: "").trimEnd('/')
            return PeerEndpoint(scheme = scheme, host = host, port = port, basePath = basePath)
        }

        if (!isValidHost(trimmed) || !isValidPort(rawPort)) return null
        return PeerEndpoint(scheme = "http", host = trimmed, port = rawPort, basePath = "")
    }

    fun extractHost(address: String): String {
        val trimmed = address.trim()
        if (hasScheme(trimmed)) {
            return parseEndpoint(trimmed, 0)?.host ?: ""
        }
        return trimmed
    }

    fun buildBaseUrl(address: String, port: Int): String {
        val parsed = parseEndpoint(address, port)
        if (parsed != null) return parsed.baseUrl()
        val host = if (address.contains(":") && !address.startsWith("[")) "[$address]" else address
        return "http://$host:$port"
    }

    fun isValidHost(host: String): Boolean {
        if (host.isBlank()) return false
        val trimmed = host.trim()
        if (hasScheme(trimmed)) {
            return parseEndpoint(trimmed, 0) != null
        }
        if (trimmed.contains(".")) {
            val chunkIPv4 = "([\\d]|[1-9][\\d]|1[\\d][\\d]|2[0-4][\\d]|25[0-5])"
            if (Regex("^($chunkIPv4\\.){3}$chunkIPv4$").matches(trimmed)) return true
            val domain = Regex("^(?=^.{3,255}$)(?:(?:(?:[a-zA-Z\\d]|[a-zA-Z\\d][a-zA-Z\\d\\-]*[a-zA-Z\\d])\\.){1,126}(?:[A-Za-z\\d]|[A-Za-z\\d][A-Za-z\\d\\-]*[A-Za-z\\d]))$")
            if (domain.matches(trimmed)) return true
        }
        if (trimmed.contains(":")) {
            return trimmed.startsWith("[") && trimmed.endsWith("]") || trimmed.contains(":")
        }
        return trimmed.matches(Regex("^[A-Za-z0-9]([A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?$"))
    }

    fun isValidPort(port: Int): Boolean = port in 1..65535

    fun nextCursor(items: List<Pair<Long, Long>>): Pair<Long, Long>? {
        if (items.isEmpty()) return null
        return items.maxWithOrNull(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })
    }
}
