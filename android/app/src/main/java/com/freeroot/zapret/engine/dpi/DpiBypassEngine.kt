package com.freeroot.zapret.engine.dpi

import android.util.Log
import com.freeroot.zapret.service.ZapretVpnService
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Движок обхода систем глубокого анализа пакетов (DPI) для Android.
 * Реализует методы расщепления TCP-сегментов (split-position), отправки фейковых пакетов с заниженным TTL,
 * изменением порядка фрагментов (disorder) и фильтрации по спискам хостов (hostlists).
 * Также запускает локальный SOCKS5 прокси-сервер на 127.0.0.1:10808 для прямого проксирования через защищенные сокеты.
 */
class DpiBypassEngine {

    private val packetsProcessedCounter = AtomicLong(0)
    private val packetsBypassedCounter = AtomicLong(0)
    private val bytesProcessedCounter = AtomicLong(0)

    val packetsProcessed: Long get() = packetsProcessedCounter.get()
    val packetsBypassed: Long get() = packetsBypassedCounter.get()
    val bytesProcessed: Long get() = bytesProcessedCounter.get()

    private var serverSocket: ServerSocket? = null
    private val isProxyRunning = AtomicBoolean(false)
    private var executor = Executors.newCachedThreadPool()

    @Volatile
    private var activeStrategy: DpiStrategy = DpiStrategy()

    fun resetStats() {
        packetsProcessedCounter.set(0)
        packetsBypassedCounter.set(0)
        bytesProcessedCounter.set(0)
    }

    /**
     * Запускает локальный ByeDPI SOCKS5 прокси-сервер на указанном порту.
     */
    fun startProxy(port: Int = 10808, strategy: DpiStrategy): Boolean {
        if (isProxyRunning.get()) stopProxy()

        activeStrategy = strategy
        try {
            val bindAddr = InetAddress.getByName("127.0.0.1")
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(bindAddr, port), 50)
            serverSocket = ss
            isProxyRunning.set(true)
            if (executor.isShutdown) {
                executor = Executors.newCachedThreadPool()
            }
            Log.d(TAG, "ByeDPI SOCKS5 прокси-сервер запущен на 127.0.0.1:$port")

            executor.execute { acceptProxyLoop(ss) }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка при запуске локального SOCKS5 прокси ByeDPI на порту $port", e)
            return false
        }
    }

    /**
     * Останавливает локальный SOCKS5 прокси-сервер.
     */
    fun stopProxy() {
        isProxyRunning.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { executor.shutdownNow() } catch (_: Exception) {}
        Log.d(TAG, "ByeDPI SOCKS5 прокси-сервер остановлен")
    }

    fun isProxyEngineRunning(): Boolean = isProxyRunning.get() && serverSocket != null && !serverSocket!!.isClosed

    private fun acceptProxyLoop(ss: ServerSocket) {
        while (isProxyRunning.get() && !ss.isClosed) {
            try {
                val clientSocket = ss.accept()
                executor.execute { handleSocksClient(clientSocket) }
            } catch (e: Exception) {
                if (!isProxyRunning.get()) break
            }
        }
    }

    private fun handleSocksClient(clientSocket: Socket) {
        try {
            clientSocket.soTimeout = 10000
            val inStream = clientSocket.getInputStream()
            val outStream = clientSocket.getOutputStream()

            // 1. Рукопожатие SOCKS5
            val ver = inStream.read()
            if (ver != 0x05) {
                clientSocket.close()
                return
            }
            val nmethods = inStream.read()
            if (nmethods > 0) {
                val methods = ByteArray(nmethods)
                inStream.read(methods)
            }
            outStream.write(byteArrayOf(0x05, 0x00)) // NO AUTH
            outStream.flush()

            // 2. Чтение SOCKS5 запроса
            val reqVer = inStream.read()
            val cmd = inStream.read()
            inStream.read() // RSV
            val atyp = inStream.read()

            if (reqVer != 0x05 || cmd != 0x01) { // 0x01 = CONNECT
                clientSocket.close()
                return
            }

            var targetHost = ""
            when (atyp) {
                0x01 -> { // IPv4
                    val ip = ByteArray(4)
                    inStream.read(ip)
                    targetHost = InetAddress.getByAddress(ip).hostAddress ?: ""
                }
                0x03 -> { // Domain Name
                    val len = inStream.read()
                    val domBytes = ByteArray(len)
                    inStream.read(domBytes)
                    targetHost = String(domBytes, Charsets.UTF_8)
                }
                0x04 -> { // IPv6
                    val ip = ByteArray(16)
                    inStream.read(ip)
                    targetHost = InetAddress.getByAddress(ip).hostAddress ?: ""
                }
            }

            val pHi = inStream.read()
            val pLo = inStream.read()
            val targetPort = ((pHi and 0xFF) shl 8) or (pLo and 0xFF)

            clientSocket.soTimeout = 0

            // 3. Создаем целевой защищенный сокет через VpnService.protect()
            val targetSocket = Socket()
            val protected = ZapretVpnService.protectSocket(targetSocket)
            Log.d(TAG, "ByeDPI SOCKS5: Защита исходящего сокета для $targetHost:$targetPort (protected=$protected)")

            try {
                targetSocket.tcpNoDelay = true
                targetSocket.connect(InetSocketAddress(targetHost, targetPort), 5000)
            } catch (e: java.io.IOException) {
                runCatching { targetSocket.close() }
                outStream.write(byteArrayOf(0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                outStream.flush()
                return
            }
            outStream.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            outStream.flush()

            // 4. Первичный чтение данных клиента и применение ByeDPI
            val targetIn = targetSocket.getInputStream()
            val targetOut = targetSocket.getOutputStream()

            val initBuffer = ByteArray(4096)
            val readBytes = inStream.read(initBuffer)

            if (readBytes > 0) {
                val initialData = initBuffer.copyOfRange(0, readBytes)
                val extractedSni = extractSniFromTlsClientHello(initialData)
                val effectiveHost = extractedSni ?: targetHost

                if (shouldApplyBypass(effectiveHost, targetHost, activeStrategy, targetPort)) {
                    Log.d(
                        TAG,
                        "ByeDPI SOCKS5: Применение обхода для $effectiveHost ($targetHost:$targetPort). SplitPos=${activeStrategy.splitPosition}, Disorder=${activeStrategy.disorder}"
                    )
                    // SOCKS forwards a TCP stream. Injecting or reordering bytes corrupts TLS.
                    val tlsRecords = splitInitialTlsRecord(initialData, activeStrategy.splitPosition)
                    val parts = tlsRecords ?: processPayload(initialData, activeStrategy.copy(disorder = false, fakeSize = 0))
                    if (tlsRecords != null) {
                        packetsProcessedCounter.incrementAndGet()
                        packetsBypassedCounter.incrementAndGet()
                        bytesProcessedCounter.addAndGet(initialData.size.toLong())
                        Log.d(TAG, "ByeDPI SOCKS5: ClientHello разбит на две TLS-записи для $effectiveHost")
                    }
                    for (part in parts) {
                        targetOut.write(part)
                    }
                    targetOut.flush()
                } else {
                    Log.d(TAG, "ByeDPI SOCKS5: Прямая передача для $targetHost:$targetPort")
                    targetOut.write(initialData)
                    targetOut.flush()
                }
            }

            // 5. Двунаправленное проксирование данных
            val t1 = Thread { pipeStream(inStream, targetOut, bytesProcessedCounter) }
            val t2 = Thread { pipeStream(targetIn, outStream, bytesProcessedCounter) }
            t1.start()
            t2.start()

            t1.join()
            t2.join()

            try { targetSocket.close() } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.e(TAG, "ByeDPI SOCKS5: Ошибка соединения с клиентом", e)
        } finally {
            try { clientSocket.close() } catch (_: Exception) {}
        }
    }

    private fun pipeStream(inStream: InputStream, outStream: OutputStream, counter: AtomicLong) {
        val buffer = ByteArray(8192)
        try {
            var len: Int
            while (inStream.read(buffer).also { len = it } != -1) {
                outStream.write(buffer, 0, len)
                outStream.flush()
                counter.addAndGet(len.toLong())
            }
        } catch (_: Exception) {}
    }

    /**
     * Проверяет, принадлежит ли IP адрес к подсетям Telegram (149.154.0.0/16, 91.108.0.0/16).
     */
    fun isTelegramSubnet(ip: String): Boolean {
        val trimmed = ip.trim()
        return trimmed.startsWith("149.154.") || trimmed.startsWith("91.108.")
    }

    /**
     * Проверяет, следует ли применять стратегию обхода DPI для данного домена или IP.
     */
    fun shouldApplyBypass(host: String?, ip: String, strategy: DpiStrategy, dstPort: Int = 443): Boolean {
        // 1. Прямые маршруты (Direct): не применять ByeDPI
        if (host != null) {
            val lowerHost = host.lowercase()
            for (domain in strategy.directHostList) {
                val lowerDomain = domain.lowercase()
                if (lowerHost == lowerDomain || lowerHost.endsWith(".$lowerDomain")) {
                    return false
                }
            }
        }
        if (ip.isNotBlank() && strategy.directIpSet.contains(ip)) {
            return false
        }

        // 2. WARP маршруты: не применять ByeDPI (направляется в WARP туннель)
        if (host != null) {
            val lowerHost = host.lowercase()
            for (domain in strategy.warpHostList) {
                val lowerDomain = domain.lowercase()
                if (lowerHost == lowerDomain || lowerHost.endsWith(".$lowerDomain")) {
                    return false
                }
            }
        }
        if (ip.isNotBlank() && strategy.warpIpSet.contains(ip)) {
            return false
        }

        // 3. Подсети Telegram (149.154.0.0/16, 91.108.0.0/16) и стандартные веб-порты 443 / 80
        if (isTelegramSubnet(ip) || dstPort == 443 || dstPort == 80) {
            return true
        }

        // 4. Если списки ByeDPI явным образом не заданы (пустые), применять ко всем не-direct и не-warp хостам
        if (strategy.hostList.isEmpty() && strategy.ipSet.isEmpty()) {
            return true
        }

        // 5. Проверка хостов и IP адресов для ByeDPI
        if (host != null) {
            val lowerHost = host.lowercase()
            for (domain in strategy.hostList) {
                val lowerDomain = domain.lowercase()
                if (lowerHost == lowerDomain || lowerHost.endsWith(".$lowerDomain")) {
                    return true
                }
            }
        }
        if (ip.isNotBlank() && strategy.ipSet.contains(ip)) {
            return true
        }
        return false
    }

    /**
     * Формирует список фейковых пакетов в соответствии с выбранной стратегией.
     */
    fun buildFakePackets(strategy: DpiStrategy, targetHost: String? = null): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        val repeats = strategy.repeats.coerceAtLeast(1)

        val payload = strategy.fakePayload ?: createDefaultFakePayload(targetHost, strategy.fakeSize)

        repeat(repeats) {
            result.add(payload)
        }
        return result
    }

    /**
     * Обрабатывает полезную нагрузку TCP пакета (например, HTTP GET или TLS ClientHello)
     * и разделяет её на сегменты в соответствии с позицией splitPosition и флагом disorder.
     */
    internal fun splitInitialTlsRecord(payload: ByteArray, requestedSplit: Int): List<ByteArray>? {
        if (payload.size < 10 || payload[0] != 0x16.toByte() || payload[1] != 0x03.toByte() ||
            payload[5] != 0x01.toByte()) return null
        val length = ((payload[3].toInt() and 0xff) shl 8) or (payload[4].toInt() and 0xff)
        if (length !in 5..16384 || length + 5 > payload.size) return null
        val split = requestedSplit.coerceIn(4, length - 1)
        fun record(offset: Int, size: Int): ByteArray =
            byteArrayOf(payload[0], payload[1], payload[2], (size shr 8).toByte(), size.toByte()) +
                payload.copyOfRange(offset, offset + size)
        return listOf(record(5, split), record(5 + split, length - split) + payload.copyOfRange(5 + length, payload.size))
    }

    fun processPayload(payload: ByteArray, strategy: DpiStrategy): List<ByteArray> {
        packetsProcessedCounter.incrementAndGet()
        bytesProcessedCounter.addAndGet(payload.size.toLong())

        if (payload.isEmpty()) return listOf(payload)

        val splitPos = strategy.splitPosition.coerceIn(1, payload.size)
        if (splitPos >= payload.size) {
            return listOf(payload)
        }

        packetsBypassedCounter.incrementAndGet()

        val part1 = payload.copyOfRange(0, splitPos)
        val part2 = payload.copyOfRange(splitPos, payload.size)

        return if (strategy.disorder) {
            // При поддержке disorder сегменты отправляются в обратном порядке (part2, затем part1)
            listOf(part2, part1)
        } else {
            listOf(part1, part2)
        }
    }

    /**
     * Извлекает SNI (Server Name Indication) из TLS ClientHello пакета, если это возможно.
     */
    fun extractSniFromTlsClientHello(payload: ByteArray): String? {
        if (payload.size < 43) return null
        // Проверка заголовка TLS Handshake: 0x16 (Handshake), 0x03 (SSL 3.0 / TLS 1.x)
        if (payload[0] != 0x16.toByte()) return null
        if (payload[5] != 0x01.toByte()) return null // ClientHello

        try {
            var pos = 43
            if (pos >= payload.size) return null
            val sessionIDLength = payload[pos].toInt() and 0xFF
            pos += 1 + sessionIDLength
            if (pos + 2 > payload.size) return null

            val cipherSuitesLength = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
            pos += 2 + cipherSuitesLength
            if (pos >= payload.size) return null

            val compressionMethodsLength = payload[pos].toInt() and 0xFF
            pos += 1 + compressionMethodsLength
            if (pos + 2 > payload.size) return null

            val extensionsLength = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
            pos += 2

            val extensionsEnd = min(pos + extensionsLength, payload.size)
            while (pos + 4 <= extensionsEnd) {
                val extType = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
                val extLen = ((payload[pos + 2].toInt() and 0xFF) shl 8) or (payload[pos + 3].toInt() and 0xFF)
                pos += 4

                if (extType == 0) { // server_name extension
                    if (pos + 5 <= extensionsEnd) {
                        var namePos = pos + 2
                        if (namePos + 3 <= extensionsEnd) {
                            val nameType = payload[namePos].toInt() and 0xFF
                            val nameLen = ((payload[namePos + 1].toInt() and 0xFF) shl 8) or (payload[namePos + 2].toInt() and 0xFF)
                            namePos += 3
                            if (nameType == 0 && namePos + nameLen <= extensionsEnd) {
                                return String(payload, namePos, nameLen, Charsets.UTF_8)
                            }
                        }
                    }
                }
                pos += extLen
            }
        } catch (_: Exception) {
            return null
        }
        return null
    }

    /**
     * Создает базовую фейковую полезную нагрузку.
     */
    private fun createDefaultFakePayload(targetHost: String?, size: Int): ByteArray {
        val host = targetHost ?: "example.com"
        val httpGet = "GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\n\r\n"
        val bytes = httpGet.toByteArray(Charsets.UTF_8)
        if (bytes.size >= size) return bytes

        val padded = ByteArray(size)
        System.arraycopy(bytes, 0, padded, 0, bytes.size)
        for (i in bytes.size until size) {
            padded[i] = 0x00.toByte()
        }
        return padded
    }

    companion object {
        private const val TAG = "ZapretVpn"
    }
}
