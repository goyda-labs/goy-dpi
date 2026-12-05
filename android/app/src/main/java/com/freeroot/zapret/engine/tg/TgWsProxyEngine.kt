package com.freeroot.zapret.engine.tg

import android.util.Log
import com.freeroot.zapret.service.ZapretVpnService
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

/**
 * Локальный WebSocket / MTProto прокси для Telegram клиентов.
 * Принимает входящие TCP-соединения на локальных интерфейсах SOCKS5 (127.0.0.1:1080) и MTProto прокси (127.0.0.1:1088)
 * и перенаправляет трафик на Cloudflare WebSocket реле Telegram через защищенные WSS сокеты.
 * Поддерживает автоподбор реле с минимальным пингом и автоматический фоллбэк на резервные узлы.
 */
class TgWsProxyEngine(
    private val socketProtector: ((Socket) -> Boolean)? = null
) {
    private var socksServerSocket: ServerSocket? = null
    private var mtprotoServerSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)
    private var executor = Executors.newCachedThreadPool()
    private val random = SecureRandom()
    internal var relayConnector: (String, Int, ((Socket) -> Boolean)?) -> SSLSocket =
        { host, timeout, protector -> TgRelayAutoSelector.openRelay(host, timeout, protector) }

    val activeConnections = AtomicInteger(0)
    val totalConnections = AtomicInteger(0)
    val bytesSent = AtomicLong(0)
    val bytesReceived = AtomicLong(0)

    @Volatile
    var socksPort: Int = 1080
        private set

    @Volatile
    var mtprotoPort: Int = 1088
        private set

    @Volatile
    var listenIp: String = "127.0.0.1"
        private set

    @Volatile
    var isAutoSelectMode: Boolean = true
        private set

    @Volatile
    var secretHex: String = "dd00000000000000000000000000000000"
        private set

    @Volatile
    var lastRoute: String = ""
        private set

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    private var relayCandidates: List<String> = emptyList()
    @Volatile private var lastGoodRelay: String? = null
    private val failedRelays = ConcurrentHashMap<String, Long>()
    private val mtprotoRelays = ConcurrentHashMap<Int, String>()

    fun getSocks5Address(host: String = listenIp): String = "$host:$socksPort"

    fun getMtprotoAddress(host: String = listenIp): String = "$host:$mtprotoPort"

    fun getMtprotoLinkTg(host: String = listenIp): String =
        "tg://proxy?server=$host&port=$mtprotoPort&secret=$secretHex"

    fun getMtprotoLinkHttp(host: String = listenIp): String =
        "https://t.me/proxy?server=$host&port=$mtprotoPort&secret=$secretHex"

    fun start(
        port: Int = 1080,
        mtprotoPort: Int = 1088,
        listenIp: String = "127.0.0.1",
        isAutoSelect: Boolean = true,
        selectedRelay: String = "",
        targetServer: String = "",
        hostHeader: String = "",
        secret: String = "dd00000000000000000000000000000000"
    ): Boolean {
        if (isRunning.get()) stop()

        try {
            this.socksPort = port
            this.mtprotoPort = if (mtprotoPort > 0) mtprotoPort else if (port == 1080) 1088 else port + 8
            this.listenIp = if (listenIp.isNotBlank()) listenIp else "127.0.0.1"
            this.isAutoSelectMode = isAutoSelect

            if (secret.isNotBlank()) {
                secretHex = if (secret.startsWith("dd")) secret else "dd$secret"
            }

            // Формируем список кандидатов реле с приоритетом лучшего / выбранного реле
            val catalog = TgDomainCodec.getDecodedDomains()
            val candidates = mutableListOf<String>()

            val cleanSelected = extractCleanHost(selectedRelay)
            if (cleanSelected.isNotBlank()) {
                candidates.add(cleanSelected)
            }

            val cleanTarget = extractCleanHost(targetServer)
            if (cleanTarget.isNotBlank() && !candidates.contains(cleanTarget)) {
                candidates.add(cleanTarget)
            }

            catalog.forEach { domain ->
                if (!candidates.contains(domain)) {
                    candidates.add(domain)
                }
            }

            relayCandidates = candidates
            lastRoute = candidates.firstOrNull() ?: "virkgj.co.uk"

            val bindIp = InetAddress.getByName(this.listenIp)
            val ssSocks = ServerSocket()
            ssSocks.reuseAddress = true
            ssSocks.bind(InetSocketAddress(bindIp, socksPort), 50)
            socksServerSocket = ssSocks

            val ssMtproto = ServerSocket()
            mtprotoServerSocket = ssMtproto
            ssMtproto.reuseAddress = true
            ssMtproto.bind(InetSocketAddress(bindIp, this.mtprotoPort), 50)

            isRunning.set(true)
            if (executor.isShutdown) {
                executor = Executors.newCachedThreadPool()
            }

            Log.d(
                TAG,
                "TG WS Proxy запущен на SOCKS5 ${this.listenIp}:$socksPort и MTProto ${this.listenIp}:${this.mtprotoPort}. " +
                        "Автоподбор=$isAutoSelect. Первичное реле: $lastRoute (всего кандидатов: ${relayCandidates.size})"
            )

            executor.execute { acceptLoop(ssSocks, hostHeader, isSocksPort = true) }
            executor.execute { acceptLoop(ssMtproto, hostHeader, isSocksPort = false) }
            return true
        } catch (e: Exception) {
            lastError = e.message ?: "Ошибка при запуске прокси Telegram"
            Log.e(TAG, "TG WS Proxy: Не удалось запустить локальный прокси-сервер", e)
            stop()
            return false
        }
    }

    fun stop() {
        isRunning.set(false)
        try { socksServerSocket?.close() } catch (_: Exception) {}
        try { mtprotoServerSocket?.close() } catch (_: Exception) {}
        socksServerSocket = null
        mtprotoServerSocket = null
        try { executor.shutdownNow() } catch (_: Exception) {}
        Log.d(TAG, "TG WS Proxy остановлен")
    }

    fun isEngineRunning(): Boolean = isRunning.get() &&
            ((socksServerSocket != null && !socksServerSocket!!.isClosed) ||
             (mtprotoServerSocket != null && !mtprotoServerSocket!!.isClosed))

    private fun acceptLoop(serverSocket: ServerSocket, hostHeader: String, isSocksPort: Boolean) {
        while (isRunning.get() && !serverSocket.isClosed) {
            try {
                val clientSocket = serverSocket.accept()
                activeConnections.incrementAndGet()
                totalConnections.incrementAndGet()

                executor.execute {
                    handleClientConnection(clientSocket, hostHeader, isSocksPort)
                }
            } catch (_: Exception) {
                if (!isRunning.get()) break
            }
        }
    }

    private fun handleClientConnection(clientSocket: Socket, hostHeader: String, isSocksPort: Boolean) {
        try {
            clientSocket.soTimeout = 10000
            val bufferedIn = BufferedInputStream(clientSocket.getInputStream())

            if (isSocksPort) {
                bufferedIn.mark(4)
                val firstByte = bufferedIn.read()
                bufferedIn.reset()

                if (firstByte == 0x05) {
                    handleSocks5Protocol(clientSocket, bufferedIn, hostHeader)
                } else {
                    handleMtprotoProtocol(clientSocket, bufferedIn, hostHeader)
                }
            } else {
                handleMtprotoProtocol(clientSocket, bufferedIn, hostHeader)
            }
        } catch (e: Exception) {
            lastError = e.message ?: "Ошибка клиента Telegram"
            Log.e(TAG, "TG WS Proxy: Ошибка обработки клиента Telegram", e)
        } finally {
            activeConnections.decrementAndGet()
            try { clientSocket.close() } catch (_: Exception) {}
        }
    }

    private fun handleSocks5Protocol(
        clientSocket: Socket,
        inStream: InputStream,
        hostHeader: String
    ) {
        val outStream = clientSocket.getOutputStream()

        // 1. Рукопожатие SOCKS5 (NO AUTH = 0x05 0x00)
        val ver = inStream.read()
        if (ver != 0x05) return

        val nmethods = inStream.read()
        if (nmethods > 0) {
            val methods = ByteArray(nmethods)
            readExact(inStream, methods, nmethods)
        }
        outStream.write(byteArrayOf(0x05, 0x00))
        outStream.flush()

        // 2. Чтение SOCKS5 запроса CONNECT
        val reqVer = inStream.read()
        val cmd = inStream.read()
        inStream.read() // RSV (0x00)
        val atyp = inStream.read()

        if (reqVer != 0x05 || cmd != 0x01) return

        var targetHost = ""
        when (atyp) {
            0x01 -> { // IPv4
                val ip = ByteArray(4)
                readExact(inStream, ip, 4)
                targetHost = InetAddress.getByAddress(ip).hostAddress ?: ""
            }
            0x03 -> { // Domain Name
                val len = inStream.read()
                if (len > 0) {
                    val domBytes = ByteArray(len)
                    readExact(inStream, domBytes, len)
                    targetHost = String(domBytes, Charsets.UTF_8)
                }
            }
            0x04 -> { // IPv6
                val ip = ByteArray(16)
                readExact(inStream, ip, 16)
                targetHost = InetAddress.getByAddress(ip).hostAddress ?: ""
            }
        }
        val pHi = inStream.read()
        val pLo = inStream.read()
        val targetPort = ((pHi and 0xFF) shl 8) or (pLo and 0xFF)

        Log.d(TAG, "TG WS Proxy: SOCKS5 CONNECT $targetHost:$targetPort")

        clientSocket.soTimeout = 0
        relayToCloudflare(clientSocket, inStream, outStream) { connected ->
            outStream.write(byteArrayOf(0x05, if (connected) 0x00 else 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            outStream.flush()
        }
    }

    private fun handleMtprotoProtocol(
        clientSocket: Socket,
        inStream: InputStream,
        hostHeader: String
    ) {
        val header = ByteArray(64)
        if (!readExact(inStream, header, header.size)) return
        val session = TgMtprotoSession(header, secretHex)
        clientSocket.soTimeout = 0
        Log.d(TAG, "TG WS Proxy: MTProto заголовок принят · DC ${session.dc}")
        relayToCloudflare(clientSocket, inStream, clientSocket.getOutputStream(), mtproto = session)
    }

    private fun relayToCloudflare(
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        mtproto: TgMtprotoSession? = null,
        onConnect: ((Boolean) -> Unit)? = null
    ) {
        var remoteSocket: Socket? = null
        var selectedDomain: String? = null
        val startedAt = System.nanoTime()
        val known = relayCandidates.ifEmpty { TgDomainCodec.getDecodedDomains() }
        val dc = mtproto?.dc ?: 2
        val routeKey = if (mtproto?.media == true) -dc else dc
        fun failureKey(domain: String) = "$routeKey|$domain"
        val preferred = if (mtproto == null) lastGoodRelay else mtprotoRelays[routeKey]
        val official = if (mtproto?.media == true) listOf("kws$dc-1.web.telegram.org", "kws$dc.web.telegram.org")
            else listOf("kws$dc.web.telegram.org")
        val ordered = if (isAutoSelectMode) {
            val alternatives = if (mtproto == null) known else known.take(1) + official + known.drop(1)
            (listOfNotNull(preferred) + alternatives).distinct()
        } else known
        val candidates = ordered.filter { domain -> (failedRelays[failureKey(domain)] ?: Long.MIN_VALUE) <= startedAt }
            .ifEmpty { ordered.sortedBy { failedRelays[failureKey(it)] }.take(1) }

        for (relayDomain in candidates) {
            val cleanDomain = extractCleanHost(relayDomain)
            val baseDomain = cleanDomain.replaceFirst(Regex("^kws\\d+(?:-1)?\\."), "")
            val host = if (cleanDomain in official) cleanDomain else "kws$dc.$baseDomain"
            try {
                remoteSocket = relayConnector(host, 6500) { socket ->
                    socketProtector?.invoke(socket) ?: ZapretVpnService.protectSocket(socket)
                }
                selectedDomain = relayDomain
                if (mtproto == null) {
                    failedRelays.remove(failureKey(relayDomain))
                    lastGoodRelay = relayDomain
                }
                lastRoute = relayDomain
                lastError = ""
                Log.d(TAG, "TG WS Proxy: реле $host готово за ${(System.nanoTime() - startedAt) / 1_000_000} мс")
                break
            } catch (e: java.io.IOException) {
                failedRelays[failureKey(relayDomain)] = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45)
                Log.w(TAG, "TG WS Proxy: $host: ${e.message}")
            }
        }

        if (remoteSocket == null) {
            lastError = "Все доступные Cloudflare WSS реле недоступны"
            Log.e(TAG, "TG WS Proxy: Не удалось установить связь ни с одним реле")
            onConnect?.invoke(false)
            return
        }

        val ssl = remoteSocket as SSLSocket
        try {
            ssl.soTimeout = if (mtproto == null) 0 else 4500
            onConnect?.invoke(true)
        } catch (e: Exception) {
            runCatching { ssl.close() }
            throw e
        }
        val remoteOut = ssl.getOutputStream()
        val remoteIn = ssl.getInputStream()
        val sentFrame = AtomicBoolean(false)
        val receivedData = AtomicBoolean(false)
        if (mtproto != null) {
            try {
                sendWsBinaryFrame(remoteOut, mtproto.relayHeader, mtproto.relayHeader.size)
            } catch (e: java.io.IOException) {
                runCatching { ssl.close() }
                throw e
            }
        }
        val closeConnection = {
            runCatching { clientSocket.close() }
            runCatching { ssl.close() }
        }

        val t1 = Thread {
            val buffer = ByteArray(8192)
            try {
                var bytesRead: Int
                while (clientIn.read(buffer).also { bytesRead = it } != -1) {
                    if (bytesRead > 0) {
                        if (mtproto == null) sendWsBinaryFrame(remoteOut, buffer, bytesRead)
                        else for (frame in mtproto.upstream(buffer, bytesRead)) {
                            sendWsBinaryFrame(remoteOut, frame, frame.size)
                            if (sentFrame.compareAndSet(false, true))
                                Log.d(TAG, "TG WS Proxy: отправлен первый кадр MTProto · DC $dc · ${frame.size} байт")
                        }
                        bytesSent.addAndGet(bytesRead.toLong())
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "TG WS Proxy: ошибка исходящего потока: ${e.message}")
            } finally {
                closeConnection()
            }
        }

        val t2 = Thread {
            try {
                while (true) {
                    val frameData = receiveWsFrame(remoteIn, remoteOut) ?: break
                    if (frameData.isNotEmpty()) {
                        var transportError: Int? = null
                        clientOut.write(mtproto?.downstream(frameData) { transportError = it } ?: frameData)
                        clientOut.flush()
                        if (transportError != null) {
                            Log.w(TAG, "TG WS Proxy: MTProto transport error $transportError · DC $routeKey")
                            break
                        }
                        if (mtproto != null && receivedData.compareAndSet(false, true)) {
                            ssl.soTimeout = 0
                            if (frameData.size >= 16) selectedDomain?.let {
                                failedRelays.remove(failureKey(it))
                                mtprotoRelays[routeKey] = it
                            }
                            Log.d(TAG, "TG WS Proxy: получены данные MTProto · DC $dc · ${frameData.size} байт")
                        }
                        bytesReceived.addAndGet(frameData.size.toLong())
                    }
                }
            } catch (e: Exception) {
                if (!clientSocket.isClosed) {
                    val reason = if (e is java.net.SocketTimeoutException && !receivedData.get())
                        "таймаут первого ответа MTProto" else e.message
                    Log.w(TAG, "TG WS Proxy: входящий поток · DC $routeKey · $reason")
                }
            } finally {
                val domain = selectedDomain
                if (mtproto != null && domain != null && sentFrame.get() && !receivedData.get() && !clientSocket.isClosed) {
                    failedRelays[failureKey(domain)] = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45)
                    mtprotoRelays.remove(routeKey, domain)
                    Log.w(TAG, "TG WS Proxy: $domain не вернул данные после MTProto-запроса · DC $dc · следующее реле при переподключении")
                }
                closeConnection()
            }
        }

        t1.start()
        t2.start()

        try {
            t1.join()
            t2.join()
        } finally {
            closeConnection()
        }
    }

    internal fun sendWsBinaryFrame(out: OutputStream, payload: ByteArray, length: Int) {
        val mask = ByteArray(4)
        random.nextBytes(mask)

        val header = mutableListOf<Byte>()
        header.add(0x82.toByte()) // FIN + Binary

        if (length < 126) {
            header.add((0x80 or length).toByte())
        } else if (length <= 65535) {
            header.add((0x80 or 126).toByte())
            header.add(((length ushr 8) and 0xFF).toByte())
            header.add((length and 0xFF).toByte())
        } else {
            header.add((0x80 or 127).toByte())
            val lenLong = length.toLong()
            for (i in 7 downTo 0) {
                header.add(((lenLong shr (8 * i)) and 0xFF).toByte())
            }
        }
        header.addAll(mask.toList())

        val frame = ByteArray(header.size + length)
        header.toByteArray().copyInto(frame)
        for (i in 0 until length) {
            frame[header.size + i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }

        synchronized(out) {
            var offset = 0
            while (offset < frame.size) {
                val count = minOf(1024, frame.size - offset)
                out.write(frame, offset, count)
                offset += count
            }
            out.flush()
        }
    }

    private fun receiveWsFrame(inStream: InputStream, outStreamForPong: OutputStream?): ByteArray? {
        val b1 = inStream.read()
        if (b1 == -1) return null
        val b2 = inStream.read()
        if (b2 == -1) return null

        val opcode = b1 and 0x0F
        val isMasked = (b2 and 0x80) != 0
        var payloadLen = (b2 and 0x7F).toLong()

        if (payloadLen == 126L) {
            val b3 = inStream.read()
            val b4 = inStream.read()
            if (b3 == -1 || b4 == -1) return null
            payloadLen = (((b3 and 0xFF) shl 8) or (b4 and 0xFF)).toLong()
        } else if (payloadLen == 127L) {
            payloadLen = 0
            for (byteIndex in 0 until 8) {
                val b = inStream.read()
                if (b == -1) return null
                payloadLen = (payloadLen shl 8) or (b and 0xFF).toLong()
            }
        }

        if (payloadLen < 0 || payloadLen > 16 * 1024 * 1024) return null
        val maskKey = if (isMasked) {
            val mask = ByteArray(4)
            if (!readExact(inStream, mask, 4)) return null
            mask
        } else null

        val payload = ByteArray(payloadLen.toInt())
        if (payload.isNotEmpty() && !readExact(inStream, payload, payload.size)) return null

        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }

        return when (opcode) {
            0x00, 0x01, 0x02 -> payload
            0x08 -> {
                val code = if (payload.size >= 2)
                    ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff) else null
                val transportCode = if (payload.size in 3..32)
                    payload.copyOfRange(2, payload.size).toString(Charsets.UTF_8).trim().toIntOrNull()
                    else null
                throw java.io.IOException("WebSocket Close ${code ?: "без кода"}" +
                    (transportCode?.let { " · MTProto $it" } ?: ""))
            }
            0x09 -> {
                if (outStreamForPong != null) {
                    sendWsControlFrame(outStreamForPong, 0x0A, payload)
                }
                ByteArray(0)
            }
            else -> ByteArray(0)
        }
    }

    private fun sendWsControlFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4)
        random.nextBytes(mask)
        val header = mutableListOf<Byte>()
        header.add((0x80 or (opcode and 0x0F)).toByte())
        header.add((0x80 or (payload.size and 0x7F)).toByte())
        header.addAll(mask.toList())
        val masked = ByteArray(payload.size)
        for (i in payload.indices) {
            masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        synchronized(out) {
            out.write(header.toByteArray())
            out.write(masked)
            out.flush()
        }
    }

    private fun readExact(inStream: InputStream, buffer: ByteArray, count: Int): Boolean {
        var offset = 0
        while (offset < count) {
            val n = inStream.read(buffer, offset, count - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    private fun extractCleanHost(raw: String): String {
        val clean = raw.removePrefix("wss://")
            .removePrefix("ws://")
            .removePrefix("https://")
            .removePrefix("http://")
            .split("/")[0]
            .split(":")[0]
            .trim()
        return clean
    }

    companion object {
        private const val TAG = "ZapretVpn"
    }
}
