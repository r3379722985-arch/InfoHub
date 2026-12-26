package com.infohub.app.core

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale

class SSRFBlockedException(message: String) : IOException(message)

data class ResolvedTarget(
    val uri: URI,
    val host: String,
    val port: Int,
    val resolvedAddress: InetAddress
)

interface DnsResolver {
    fun resolveAll(host: String): Array<InetAddress>
}

object SystemDnsResolver : DnsResolver {
    override fun resolveAll(host: String): Array<InetAddress> = InetAddress.getAllByName(host)
}

/**
 * Connection-layer SSRF guard:
 * - Allows only http/https schemes and safely percent-encodes common unescaped URI chars (> < | { } ^ space).
 * - Blocks localhost, internal/local domains, private/loopback/link-local/CGNAT/metadata/multicast/reserved IPs.
 * - Proxy/VPN Fake-IP compatibility: when host is a public domain (non-IP literal, non-local/internal/metadata),
 *   DNS results in RFC 2544 198.18.0.0/15 or Fake-IPv6 fc00::/18 are permitted; direct IP literals to those ranges
 *   remain blocked unless allowPrivateLan is enabled.
 * - Optional allowPrivateLan mode (ONLY for user-opted LAN/local AI endpoints) allows RFC1918/loopback/ULA
 *   while STILL unconditionally blocking cloud metadata (169.254.169.254 / 169.254.0.0/16), link-local fe80::/10,
 *   0.0.0.0/8, multicast, and IPv4-mapped metadata addresses.
 * - Resolves ALL DNS records via getAllByName and rejects if ANY IP is blocked.
 */
object SSRFGuard {

    private val ALWAYS_BLOCKED_HOSTNAMES = setOf(
        "metadata.google.internal",
        "metadata"
    )

    private val LOCAL_HOSTNAMES = setOf(
        "localhost",
        "localhost.localdomain",
        "ip6-localhost",
        "ip6-loopback"
    )

    fun normalizeRawUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return trimmed
        val sb = StringBuilder(trimmed.length + 16)
        for (ch in trimmed) {
            when (ch) {
                ' ' -> sb.append("%20")
                '>' -> sb.append("%3E")
                '<' -> sb.append("%3C")
                '|' -> sb.append("%7C")
                '{' -> sb.append("%7B")
                '}' -> sb.append("%7D")
                '^' -> sb.append("%5E")
                '`' -> sb.append("%60")
                '\\' -> sb.append("%5C")
                '"' -> sb.append("%22")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isIpLiteral(host: String): Boolean {
        val bare = host.trim().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (bare.isEmpty()) return false
        if (bare.contains(':')) return true
        val parts = bare.split('.')
        if (parts.isEmpty() || parts.size > 4) return false
        return parts.all { seg ->
            seg.isNotEmpty() && (
                seg.all { it in '0'..'9' } ||
                    (seg.startsWith("0x", ignoreCase = true) && seg.length > 2 &&
                        seg.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                )
        }
    }

    fun resolveAndValidate(
        rawUrl: String,
        resolver: DnsResolver = SystemDnsResolver,
        allowPrivateLan: Boolean = false
    ): ResolvedTarget {
        val normalizedUrl = normalizeRawUrl(rawUrl)
        val uri = try {
            URI(normalizedUrl)
        } catch (_: Exception) {
            throw SSRFBlockedException("无效的 URL: $rawUrl")
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw SSRFBlockedException("仅允许 http/https 协议，已拦截: ${scheme ?: "空协议"}")
        }

        val host = uri.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)
        if (host.isNullOrEmpty()) {
            throw SSRFBlockedException("URL 缺少有效主机名")
        }

        if (isBlockedHostname(host, allowPrivateLan)) {
            throw SSRFBlockedException("已拦截本地或内网主机名: $host")
        }

        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            else -> 80
        }
        if (port !in 1..65535) {
            throw SSRFBlockedException("无效端口: $port")
        }

        val allowFakeIp = !isIpLiteral(host) && !isBlockedHostname(host, allowPrivateLan = false)

        val addresses = try {
            resolver.resolveAll(host)
        } catch (e: Exception) {
            throw SSRFBlockedException("DNS 解析失败 ($host): ${e.message}")
        }

        if (addresses.isEmpty()) {
            throw SSRFBlockedException("DNS 未返回任何地址: $host")
        }

        for (addr in addresses) {
            if (isBlockedAddress(addr, allowPrivateLan, allowFakeIp)) {
                throw SSRFBlockedException("已拦截内网或保留 IP 地址: ${addr.hostAddress} ($host)")
            }
        }

        val chosen = addresses.firstOrNull { it is Inet4Address } ?: addresses[0]
        return ResolvedTarget(
            uri = uri,
            host = host,
            port = port,
            resolvedAddress = chosen
        )
    }

    fun isBlockedHostname(host: String, allowPrivateLan: Boolean = false): Boolean {
        val clean = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (clean in ALWAYS_BLOCKED_HOSTNAMES || clean.endsWith(".internal")) return true
        if (!allowPrivateLan) {
            if (clean in LOCAL_HOSTNAMES) return true
            if (clean.endsWith(".localhost") || clean.endsWith(".local")) return true
        }
        return false
    }

    fun isBlockedAddress(
        address: InetAddress,
        allowPrivateLan: Boolean = false,
        allowFakeIp: Boolean = false
    ): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLinkLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        if (!allowPrivateLan && (address.isLoopbackAddress || address.isSiteLocalAddress)) {
            return true
        }
        return isBlockedIpBytes(address.address, allowPrivateLan, allowFakeIp)
    }

    fun isBlockedIpBytes(
        bytes: ByteArray,
        allowPrivateLan: Boolean = false,
        allowFakeIp: Boolean = false
    ): Boolean {
        return when (bytes.size) {
            4 -> isBlockedIpv4(bytes, allowPrivateLan, allowFakeIp)
            16 -> isBlockedIpv6(bytes, allowPrivateLan, allowFakeIp)
            else -> true
        }
    }

    private fun isBlockedIpv4(b: ByteArray, allowPrivateLan: Boolean, allowFakeIp: Boolean): Boolean {
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF

        // Always blocked (even in allowPrivateLan / Fake-IP mode):
        // 0.0.0.0/8 (wildcard)
        if (b0 == 0) return true
        // 169.254.0.0/16 (link-local & cloud metadata 169.254.169.254)
        if (b0 == 169 && b1 == 254) return true
        // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved/broadcast)
        if (b0 >= 224) return true

        if (allowPrivateLan) {
            // Permit 127/8, 10/8, 172.16/12, 192.168/16, 198.18/15 when user explicitly enables LAN AI
            return false
        }

        // Strict public-only rules (all real private/loopback/CGNAT ranges remain strictly blocked):
        if (b0 == 10) return true
        if (b0 == 100 && b1 in 64..127) return true
        if (b0 == 127) return true
        if (b0 == 172 && b1 in 16..31) return true
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return true
        if (b0 == 192 && b1 == 168) return true
        // RFC 2544 198.18.0.0/15: allow ONLY when resolved from a public domain (VPN/Proxy Fake-IP TUN)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return !allowFakeIp
        if (b0 == 198 && b1 == 51 && b2 == 100) return true
        if (b0 == 203 && b1 == 0 && b2 == 113) return true

        return false
    }

    private fun isBlockedIpv6(b: ByteArray, allowPrivateLan: Boolean, allowFakeIp: Boolean): Boolean {
        var allZeroFirst15 = true
        for (i in 0 until 15) {
            if (b[i].toInt() != 0) {
                allZeroFirst15 = false
                break
            }
        }
        // :: (unspecified) is always blocked; ::1 (loopback) allowed only when allowPrivateLan
        if (allZeroFirst15 && b[15].toInt() == 0) return true
        if (allZeroFirst15 && b[15].toInt() == 1) return !allowPrivateLan

        // IPv4-mapped IPv6 ::ffff:0:0/96 -> unwrap and re-check IPv4 rules
        var isV4Mapped = true
        for (i in 0 until 10) {
            if (b[i].toInt() != 0) {
                isV4Mapped = false
                break
            }
        }
        if (isV4Mapped && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()) {
            return isBlockedIpv4(byteArrayOf(b[12], b[13], b[14], b[15]), allowPrivateLan, allowFakeIp)
        }

        // IPv4-compatible ::/96
        var isV4Compat = true
        for (i in 0 until 12) {
            if (b[i].toInt() != 0) {
                isV4Compat = false
                break
            }
        }
        if (isV4Compat) {
            return isBlockedIpv4(byteArrayOf(b[12], b[13], b[14], b[15]), allowPrivateLan, allowFakeIp)
        }

        // NAT64 64:ff9b::/96
        if (b[0] == 0x00.toByte() && b[1] == 0x64.toByte() &&
            b[2] == 0xFF.toByte() && b[3] == 0x9B.toByte() &&
            (4..11).all { b[it].toInt() == 0 }
        ) {
            return isBlockedIpv4(byteArrayOf(b[12], b[13], b[14], b[15]), allowPrivateLan, allowFakeIp)
        }

        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF

        // Always blocked: fe80::/10 (link-local) and ff00::/8 (multicast)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        if (b0 == 0xFF) return true

        if (allowPrivateLan) return false

        // Proxy/VPN Fake-IPv6 fc00::/18 (fc00:0000:: - fc00:3fff::): allow ONLY for public domains
        if (allowFakeIp && b0 == 0xFC && b1 == 0x00 && (b[2].toInt() and 0xC0) == 0x00) return false

        // fc00::/7 (including fd00::/8 ULA) and 2001:db8::/32 (documentation) remain strictly blocked
        if ((b0 and 0xFE) == 0xFC) return true
        if (b0 == 0x20 && b1 == 0x01 && (b[2].toInt() and 0xFF) == 0x0D && (b[3].toInt() and 0xFF) == 0xB8) {
            return true
        }
        return false
    }

    fun formatHostHeader(host: String, port: Int, scheme: String): String {
        val isDefault = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
        val displayHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        return if (isDefault) displayHost else "$displayHost:$port"
    }

    fun formatIpForUrl(address: InetAddress): String {
        val raw = address.hostAddress ?: ""
        val noScope = raw.substringBefore('%')
        return if (address is Inet6Address) "[$noScope]" else noScope
    }
}
