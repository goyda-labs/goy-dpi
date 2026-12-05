package com.freeroot.zapret.engine.vpn

import android.util.Log
import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.service.ZapretVpnService
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import kotlin.random.Random

/**
 * Менеджер управления профилями, параметрами шума AmneziaWG (WireGuard с обфускацией пакетов)
 * и динамической маршрутизацией трафика (WARP / ByeDPI / Direct).
 */
class AmneziaWgManager {

    private val secureRandom = SecureRandom()

    @Volatile
    private var activeProfile: AmneziaWgProfile? = null

    @Volatile
    var warpDomains: Set<String> = emptySet()
        private set

    @Volatile
    var warpIps: Set<String> = emptySet()
        private set

    @Volatile
    var byedpiDomains: Set<String> = emptySet()
        private set

    @Volatile
    var byedpiIps: Set<String> = emptySet()
        private set

    @Volatile
    var directDomains: Set<String> = emptySet()
        private set

    @Volatile
    var directIps: Set<String> = emptySet()
        private set

    /**
     * Валидирует и загружает профиль AmneziaWG.
     */
    fun configureProfile(profile: AmneziaWgProfile): Boolean {
        if (profile.privateKey.isBlank() || profile.publicKey.isBlank() || profile.endpoints.isEmpty()) {
            Log.w(TAG, "AmneziaWG: Невалидный профиль (отсутствуют ключи или эндпоинты)")
            return false
        }
        activeProfile = profile
        Log.d(TAG, "AmneziaWG: Профиль '${profile.name}' сконфигурирован успешно")
        return true
    }

    fun getActiveProfile(): AmneziaWgProfile? = activeProfile

    /**
     * Обновляет правила разделения трафика для WARP, ByeDPI и Direct маршрутов.
     */
    fun updateRoutingRules(
        warpDomains: Set<String>,
        warpIps: Set<String>,
        byedpiDomains: Set<String>,
        byedpiIps: Set<String>,
        directDomains: Set<String>,
        directIps: Set<String>
    ) {
        this.warpDomains = warpDomains
        this.warpIps = warpIps
        this.byedpiDomains = byedpiDomains
        this.byedpiIps = byedpiIps
        this.directDomains = directDomains
        this.directIps = directIps
    }

    /**
     * Проверяет, должен ли трафик направляться через WARP туннель.
     */
    fun shouldRouteThroughWarp(host: String?, ip: String): Boolean {
        if (host != null) {
            val lowerHost = host.lowercase()
            for (domain in warpDomains) {
                val lowerDomain = domain.lowercase()
                if (lowerHost == lowerDomain || lowerHost.endsWith(".$lowerDomain")) {
                    return true
                }
            }
        }
        if (ip.isNotBlank() && warpIps.contains(ip)) {
            return true
        }
        return false
    }

    /**
     * Проверяет, идет ли данный трафик напрямую без обхода и туннелирования.
     */
    fun isDirectRoute(host: String?, ip: String): Boolean {
        if (host != null) {
            val lowerHost = host.lowercase()
            for (domain in directDomains) {
                val lowerDomain = domain.lowercase()
                if (lowerHost == lowerDomain || lowerHost.endsWith(".$lowerDomain")) {
                    return true
                }
            }
        }
        if (ip.isNotBlank() && directIps.contains(ip)) {
            return true
        }
        return false
    }

    /**
     * Генерирует и отправляет мусорные пакеты (junk packets) через защищенный UDP сокет
     * для обфускации рукопожатия AmneziaWG (WireGuard).
     */
    fun sendHandshakeNoiseOverProtectedSocket(endpointStr: String, noiseParams: AmneziaWgNoiseParams): Boolean {
        return try {
            val parts = endpointStr.split(":")
            val host = parts[0]
            val port = parts.getOrNull(1)?.toIntOrNull() ?: 51820

            val socket = DatagramSocket()
            val protected = ZapretVpnService.protectSocket(socket)
            Log.d(TAG, "AmneziaWG: Защита UDP сокета для обфускации $host:$port -> ok=$protected")

            val packets = generateHandshakeNoisePackets(noiseParams)
            val address = InetAddress.getByName(host)

            for (pkt in packets) {
                val dPacket = DatagramPacket(pkt, pkt.size, address, port)
                socket.send(dPacket)
            }
            socket.close()
            true
        } catch (e: Exception) {
            Log.e(TAG, "AmneziaWG: Ошибка отправки пакетов обфускации на $endpointStr", e)
            false
        }
    }

    /**
     * Генерирует массив мусорных пакетов (junk packets) для обфускации рукопожатия AmneziaWG.
     * Параметры: Jc (количество пакетов), Jmin/Jmax (минимальный/максимальный размер).
     */
    fun generateHandshakeNoisePackets(noiseParams: AmneziaWgNoiseParams): List<ByteArray> {
        val count = noiseParams.jc.coerceIn(0, 128)
        if (count == 0) return emptyList()

        val packets = mutableListOf<ByteArray>()
        val minSize = noiseParams.jmin.coerceAtLeast(0)
        val maxSize = noiseParams.jmax.coerceAtLeast(minSize)

        repeat(count) {
            val packetSize = if (minSize == maxSize) minSize else Random.nextInt(minSize, maxSize + 1)
            val junkData = ByteArray(packetSize)
            secureRandom.nextBytes(junkData)
            packets.add(junkData)
        }
        return packets
    }

    /**
     * Формирует конфигурационную строку в формате wg-quick для WireGuard / AmneziaWG.
     */
    fun buildWgConfigText(profile: AmneziaWgProfile): String {
        return com.freeroot.zapret.data.parser.AmneziaWgConfigParser.exportConfig(profile)
    }

    companion object {
        private const val TAG = "ZapretVpn"
    }
}
