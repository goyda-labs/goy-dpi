package com.freeroot.zapret.data.parser

import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import java.util.UUID

object AmneziaWgConfigParser {

    /**
     * Парсит конфигурацию AmneziaWG / WireGuard из текста (.conf, JSON или QR).
     */
    fun parseConfig(text: String, defaultName: String = "Импортированный профиль"): AmneziaWgProfile {
        val trimmed = text.trim()
        return when {
            trimmed.startsWith("{") -> parseJsonConfig(trimmed, defaultName)
            trimmed.contains("[Interface]", ignoreCase = true) || trimmed.contains("[Peer]", ignoreCase = true) -> parseConfConfig(trimmed, defaultName)
            else -> parseConfConfig(trimmed, defaultName) // Fallback parser
        }
    }

    private class PeerData {
        var publicKey: String = ""
        var presharedKey: String? = null
        var endpoint: String? = null
        val allowedIPs = mutableListOf<String>()
        var persistentKeepalive: Int? = null
    }

    /**
     * Парсит формат wg-quick / amnezia.conf с поддержкой версий AWG 1.0, 2.0, 3.0, 3.1.
     */
    fun parseConfConfig(confText: String, defaultName: String): AmneziaWgProfile {
        var privateKey = ""
        val addresses = mutableListOf<String>()
        val dnsServers = mutableListOf<String>()
        var mtu = 1420

        // AWG Noise & Protocol Parameters
        var jc = 4
        var jmin = 40
        var jmax = 70
        var s1 = 15
        var s2 = 30
        var s3 = 0
        var s4 = 0
        val headerRanges = MutableList(4) { "" }
        var i5: String? = null
        var h1 = 1L
        var h2 = 2L
        var h3 = 3L
        var h4 = 4L
        var i1: String? = null
        var i2: String? = null
        var i3: String? = null
        var i4: String? = null
        var f1: Long? = null
        var f2: Long? = null
        var f3: Long? = null
        var p1: Long? = null
        var p2: Long? = null
        var p3: Long? = null
        var p4: Long? = null

        val peers = mutableListOf<PeerData>()
        var currentPeer: PeerData? = null
        var currentSection = ""

        confText.lines().forEach { rawLine ->
            // Очищаем комментарии (# и ;) и внешние пробелы
            val commentIdx = rawLine.indexOfAny(charArrayOf('#', ';'))
            val line = (if (commentIdx != -1) rawLine.substring(0, commentIdx) else rawLine).trim()
            if (line.isEmpty()) return@forEach

            if (line.startsWith("[") && line.endsWith("]")) {
                currentSection = line.substring(1, line.length - 1).trim().lowercase()
                if (currentSection == "peer") {
                    val newPeer = PeerData()
                    peers.add(newPeer)
                    currentPeer = newPeer
                }
                return@forEach
            }

            val parts = line.split("=", limit = 2)
            if (parts.size != 2) return@forEach

            val key = parts[0].trim().lowercase()
            val value = parts[1].trim()

            when (currentSection) {
                "interface" -> {
                    when (key) {
                        "privatekey" -> privateKey = value
                        "address", "addresses" -> addresses.addAll(value.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                        "dns" -> dnsServers.addAll(value.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                        "mtu" -> mtu = parseIntValue(value) ?: 1420
                        "jc" -> jc = parseIntValue(value) ?: 4
                        "jmin" -> jmin = parseIntValue(value) ?: 40
                        "jmax" -> jmax = parseIntValue(value) ?: 70
                        "s1" -> s1 = parseIntValue(value) ?: 15
                        "s2" -> s2 = parseIntValue(value) ?: 30
                        "s3" -> s3 = parseIntValue(value) ?: 0
                        "s4" -> s4 = parseIntValue(value) ?: 0
                        "h1" -> {
                            headerRanges[0] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h1 = parseLongValue(value) ?: 1L
                        }
                        "h2" -> {
                            headerRanges[1] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h2 = parseLongValue(value) ?: 2L
                        }
                        "h3" -> {
                            headerRanges[2] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h3 = parseLongValue(value) ?: 3L
                        }
                        "h4" -> {
                            headerRanges[3] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h4 = parseLongValue(value) ?: 4L
                        }
                        "i1" -> i1 = value.ifBlank { null }
                        "i2" -> i2 = value.ifBlank { null }
                        "i3" -> i3 = value.ifBlank { null }
                        "i4" -> i4 = value
                        "i5" -> i5 = value.ifBlank { null }
                        "f1" -> f1 = parseLongValue(value)
                        "f2" -> f2 = parseLongValue(value)
                        "f3" -> f3 = parseLongValue(value)
                        "p1" -> p1 = parseLongValue(value)
                        "p2" -> p2 = parseLongValue(value)
                        "p3" -> p3 = parseLongValue(value)
                        "p4" -> p4 = parseLongValue(value)
                    }
                }
                "peer" -> {
                    val peer = currentPeer ?: PeerData().also { peers.add(it); currentPeer = it }
                    when (key) {
                        "publickey" -> peer.publicKey = value
                        "presharedkey" -> peer.presharedKey = value.ifBlank { null }
                        "endpoint" -> if (value.isNotEmpty()) peer.endpoint = value
                        "allowedips" -> peer.allowedIPs.addAll(value.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                        "persistentkeepalive" -> peer.persistentKeepalive = parseIntValue(value)
                    }
                }
                else -> {
                    // Глобальные или несекционированные ключи
                    when (key) {
                        "privatekey" -> privateKey = value
                        "address", "addresses" -> addresses.addAll(value.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                        "dns" -> dnsServers.addAll(value.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                        "mtu" -> mtu = parseIntValue(value) ?: 1420
                        "jc" -> jc = parseIntValue(value) ?: 4
                        "jmin" -> jmin = parseIntValue(value) ?: 40
                        "jmax" -> jmax = parseIntValue(value) ?: 70
                        "s1" -> s1 = parseIntValue(value) ?: 15
                        "s2" -> s2 = parseIntValue(value) ?: 30
                        "s3" -> s3 = parseIntValue(value) ?: 0
                        "s4" -> s4 = parseIntValue(value) ?: 0
                        "h1" -> {
                            headerRanges[0] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h1 = parseLongValue(value) ?: 1L
                        }
                        "h2" -> {
                            headerRanges[1] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h2 = parseLongValue(value) ?: 2L
                        }
                        "h3" -> {
                            headerRanges[2] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h3 = parseLongValue(value) ?: 3L
                        }
                        "h4" -> {
                            headerRanges[3] = value.takeIf(::isMagicHeaderRange).orEmpty()
                            h4 = parseLongValue(value) ?: 4L
                        }
                        "i1" -> i1 = value.ifBlank { null }
                        "i2" -> i2 = value.ifBlank { null }
                        "i3" -> i3 = value.ifBlank { null }
                        "i4" -> i4 = value
                        "i5" -> i5 = value.ifBlank { null }
                        "f1" -> f1 = parseLongValue(value)
                        "f2" -> f2 = parseLongValue(value)
                        "f3" -> f3 = parseLongValue(value)
                        "p1" -> p1 = parseLongValue(value)
                        "p2" -> p2 = parseLongValue(value)
                        "p3" -> p3 = parseLongValue(value)
                        "p4" -> p4 = parseLongValue(value)
                    }
                }
            }
        }

        val endpoints = peers.mapNotNull { it.endpoint }.filter { it.isNotEmpty() }
        val primaryPeer = peers.firstOrNull()
        val publicKey = primaryPeer?.publicKey ?: ""
        val presharedKey = primaryPeer?.presharedKey
        val allowedIPs = peers.flatMap { it.allowedIPs }.distinct().ifEmpty { listOf("0.0.0.0/0", "::/0") }
        val persistentKeepalive = primaryPeer?.persistentKeepalive

        return AmneziaWgProfile(
            id = UUID.randomUUID().toString(),
            name = defaultName,
            endpoints = endpoints.ifEmpty { listOf("127.0.0.1:51820") },
            addresses = addresses.ifEmpty { listOf("10.0.0.2/32") },
            privateKey = privateKey,
            publicKey = publicKey,
            presharedKey = presharedKey,
            dnsServers = dnsServers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") },
            mtu = mtu,
            allowedIPs = allowedIPs,
            persistentKeepalive = persistentKeepalive,
            noiseParams = AmneziaWgNoiseParams(
                jc = jc, jmin = jmin, jmax = jmax,
                s1 = s1, s2 = s2, s3 = s3, s4 = s4,
                h1 = h1, h2 = h2, h3 = h3, h4 = h4,
                headerRanges = headerRanges.takeIf { it.any(String::isNotEmpty) }.orEmpty(), i5 = i5,
                i1 = i1, i2 = i2, i3 = i3, i4 = i4,
                f1 = f1, f2 = f2, f3 = f3,
                p1 = p1, p2 = p2, p3 = p3, p4 = p4
            )
        )
    }

    /**
     * Парсит JSON формат конфигурации AmneziaWG.
     */
    fun parseJsonConfig(jsonText: String, defaultName: String): AmneziaWgProfile {
        return try {
            val name = extractJsonString("name", jsonText) ?: defaultName
            val privateKey = extractJsonString("privateKey", jsonText) ?: ""
            val publicKey = extractJsonString("publicKey", jsonText) ?: ""
            val presharedKey = extractJsonString("presharedKey", jsonText)

            val endpoints = extractJsonStringList("endpoints", jsonText).ifEmpty {
                extractJsonString("endpoint", jsonText)?.let { listOf(it) } ?: emptyList()
            }
            val addresses = extractJsonStringList("addresses", jsonText).ifEmpty {
                extractJsonString("address", jsonText)?.let { listOf(it) } ?: emptyList()
            }
            val dnsServers = extractJsonStringList("dnsServers", jsonText)
            val allowedIPs = extractJsonStringList("allowedIPs", jsonText).ifEmpty {
                listOf("0.0.0.0/0", "::/0")
            }

            val mtu = extractJsonInt("mtu", jsonText, 1420)
            val persistentKeepalive = extractJsonIntOrNull("persistentKeepalive", jsonText)

            val noise = AmneziaWgNoiseParams(
                jc = extractJsonInt("jc", jsonText, 4),
                jmin = extractJsonInt("jmin", jsonText, 40),
                jmax = extractJsonInt("jmax", jsonText, 70),
                s1 = extractJsonInt("s1", jsonText, 15),
                s2 = extractJsonInt("s2", jsonText, 30),
                s3 = extractJsonInt("s3", jsonText, 0),
                s4 = extractJsonInt("s4", jsonText, 0),
                h1 = extractJsonLong("h1", jsonText, 1L),
                h2 = extractJsonLong("h2", jsonText, 2L),
                h3 = extractJsonLong("h3", jsonText, 3L),
                h4 = extractJsonLong("h4", jsonText, 4L),
                i1 = extractJsonString("i1", jsonText),
                i2 = extractJsonString("i2", jsonText),
                i3 = extractJsonString("i3", jsonText),
                i4 = extractJsonString("i4", jsonText),
                f1 = extractJsonLongOrNull("f1", jsonText),
                f2 = extractJsonLongOrNull("f2", jsonText),
                f3 = extractJsonLongOrNull("f3", jsonText),
                p1 = extractJsonLongOrNull("p1", jsonText),
                p2 = extractJsonLongOrNull("p2", jsonText),
                p3 = extractJsonLongOrNull("p3", jsonText),
                p4 = extractJsonLongOrNull("p4", jsonText)
            )

            AmneziaWgProfile(
                id = UUID.randomUUID().toString(),
                name = name,
                endpoints = endpoints.ifEmpty { listOf("127.0.0.1:51820") },
                addresses = addresses.ifEmpty { listOf("10.0.0.2/32") },
                privateKey = privateKey,
                publicKey = publicKey,
                presharedKey = presharedKey,
                dnsServers = dnsServers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") },
                mtu = mtu,
                allowedIPs = allowedIPs,
                persistentKeepalive = persistentKeepalive,
                noiseParams = noise
            )
        } catch (_: Exception) {
            parseConfConfig(jsonText, defaultName)
        }
    }

    /**
     * Экспортирует модель AmneziaWgProfile обратно в текстовый формат конфигурации WireGuard / AWG.
     */
    fun exportConfig(profile: AmneziaWgProfile): String {
        val sb = StringBuilder()
        sb.append("[Interface]\n")
        sb.append("PrivateKey = ").append(profile.privateKey).append("\n")
        if (profile.addresses.isNotEmpty()) {
            sb.append("Address = ").append(profile.addresses.joinToString(", ")).append("\n")
        }
        if (profile.dnsServers.isNotEmpty()) {
            sb.append("DNS = ").append(profile.dnsServers.joinToString(", ")).append("\n")
        }
        sb.append("MTU = ").append(profile.mtu).append("\n")

        val noise = profile.noiseParams
        sb.append("Jc = ").append(noise.jc).append("\n")
        sb.append("Jmin = ").append(noise.jmin).append("\n")
        sb.append("Jmax = ").append(noise.jmax).append("\n")
        sb.append("S1 = ").append(noise.s1).append("\n")
        sb.append("S2 = ").append(noise.s2).append("\n")
        if (noise.s3 != 0) sb.append("S3 = ").append(noise.s3).append("\n")
        if (noise.s4 != 0) sb.append("S4 = ").append(noise.s4).append("\n")
        sb.append("H1 = ").append(noise.headerRanges.getOrNull(0)?.takeIf(::isMagicHeaderRange) ?: noise.h1).append("\n")
        sb.append("H2 = ").append(noise.headerRanges.getOrNull(1)?.takeIf(::isMagicHeaderRange) ?: noise.h2).append("\n")
        sb.append("H3 = ").append(noise.headerRanges.getOrNull(2)?.takeIf(::isMagicHeaderRange) ?: noise.h3).append("\n")
        sb.append("H4 = ").append(noise.headerRanges.getOrNull(3)?.takeIf(::isMagicHeaderRange) ?: noise.h4).append("\n")

        if (!noise.i1.isNullOrBlank()) sb.append("I1 = ").append(noise.i1).append("\n")
        if (!noise.i2.isNullOrBlank()) sb.append("I2 = ").append(noise.i2).append("\n")
        if (!noise.i3.isNullOrBlank()) sb.append("I3 = ").append(noise.i3).append("\n")
        if (!noise.i4.isNullOrBlank()) sb.append("I4 = ").append(noise.i4).append("\n")
        if (!noise.i5.isNullOrBlank()) sb.append("I5 = ").append(noise.i5).append("\n")
        if (noise.f1 != null) sb.append("F1 = ").append(noise.f1).append("\n")
        if (noise.f2 != null) sb.append("F2 = ").append(noise.f2).append("\n")
        if (noise.f3 != null) sb.append("F3 = ").append(noise.f3).append("\n")
        if (noise.p1 != null) sb.append("P1 = ").append(noise.p1).append("\n")
        if (noise.p2 != null) sb.append("P2 = ").append(noise.p2).append("\n")
        if (noise.p3 != null) sb.append("P3 = ").append(noise.p3).append("\n")
        if (noise.p4 != null) sb.append("P4 = ").append(noise.p4).append("\n")

        sb.append("\n[Peer]\n")
        sb.append("PublicKey = ").append(profile.publicKey).append("\n")
        if (!profile.presharedKey.isNullOrBlank()) {
            sb.append("PresharedKey = ").append(profile.presharedKey).append("\n")
        }
        if (profile.endpoints.isNotEmpty()) {
            sb.append("Endpoint = ").append(profile.endpoints.first()).append("\n")
        }
        val allowed = if (profile.allowedIPs.isNotEmpty()) profile.allowedIPs.joinToString(", ") else "0.0.0.0/0, ::/0"
        sb.append("AllowedIPs = ").append(allowed).append("\n")
        if (profile.persistentKeepalive != null) {
            sb.append("PersistentKeepalive = ").append(profile.persistentKeepalive).append("\n")
        }

        return sb.toString()
    }

    internal fun isMagicHeaderRange(value: String): Boolean = value.matches(Regex("[0-9]+-[0-9]+"))

    private fun parseLongValue(str: String): Long? {
        val clean = str.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("0x", ignoreCase = true)) {
            val hexPart = clean.substring(2).trim()
            return hexPart.toLongOrNull(16) ?: hexPart.toULongOrNull(16)?.toLong()
        }
        return clean.toLongOrNull(10) ?: clean.toLongOrNull(16) ?: clean.toULongOrNull(16)?.toLong()
    }

    private fun parseIntValue(str: String): Int? {
        val longVal = parseLongValue(str) ?: return null
        return longVal.toInt()
    }

    private fun extractJsonString(key: String, json: String): String? {
        val match = Regex("\"$key\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(json)
        return match?.groupValues?.get(1)?.ifBlank { null }
    }

    private fun extractJsonInt(key: String, json: String, default: Int): Int {
        val match = Regex("\"$key\"\\s*:\\s*(?:\"([^\"]+)\"|(\\d+|0x[0-9a-fA-F]+))", RegexOption.IGNORE_CASE).find(json)
        val valStr = match?.groupValues?.get(1)?.ifBlank { null } ?: match?.groupValues?.get(2)
        return valStr?.let { parseIntValue(it) } ?: default
    }

    private fun extractJsonIntOrNull(key: String, json: String): Int? {
        val match = Regex("\"$key\"\\s*:\\s*(?:\"([^\"]+)\"|(\\d+|0x[0-9a-fA-F]+))", RegexOption.IGNORE_CASE).find(json)
        val valStr = match?.groupValues?.get(1)?.ifBlank { null } ?: match?.groupValues?.get(2)
        return valStr?.let { parseIntValue(it) }
    }

    private fun extractJsonLong(key: String, json: String, default: Long): Long {
        val match = Regex("\"$key\"\\s*:\\s*(?:\"([^\"]+)\"|(\\d+|0x[0-9a-fA-F]+))", RegexOption.IGNORE_CASE).find(json)
        val valStr = match?.groupValues?.get(1)?.ifBlank { null } ?: match?.groupValues?.get(2)
        return valStr?.let { parseLongValue(it) } ?: default
    }

    private fun extractJsonLongOrNull(key: String, json: String): Long? {
        val match = Regex("\"$key\"\\s*:\\s*(?:\"([^\"]+)\"|(\\d+|0x[0-9a-fA-F]+))", RegexOption.IGNORE_CASE).find(json)
        val valStr = match?.groupValues?.get(1)?.ifBlank { null } ?: match?.groupValues?.get(2)
        return valStr?.let { parseLongValue(it) }
    }

    private fun extractJsonStringList(key: String, json: String): List<String> {
        val arrayMatch = Regex("\"$key\"\\s*:\\s*\\[([^]]*)]", RegexOption.IGNORE_CASE).find(json) ?: return emptyList()
        val content = arrayMatch.groupValues[1]
        return Regex("\"([^\"]+)\"").findAll(content).map { it.groupValues[1] }.toList()
    }
}
