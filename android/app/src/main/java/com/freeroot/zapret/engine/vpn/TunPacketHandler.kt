package com.freeroot.zapret.engine.vpn

import android.util.Log
import com.freeroot.zapret.engine.dpi.DpiBypassEngine
import com.freeroot.zapret.engine.dpi.DpiStrategy
import com.freeroot.zapret.service.ZapretVpnService
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Обработчик IP/TCP пакетов для TUN-интерфейса VpnService.
 * Перехватывает входящие TCP соединения из TUN дескриптора, открывает защищенные сокеты
 * через ZapretVpnService.protectSocket(), и применяет стратегии ByeDPI для обхода блокировок.
 */
class TunPacketHandler(
    private val dpiEngine: DpiBypassEngine = DpiBypassEngine()
) {
    private val executor = Executors.newCachedThreadPool()
    private val activeSessions = ConcurrentHashMap<String, TcpSession>()

    @Volatile
    var activeStrategy: DpiStrategy = DpiStrategy()

    fun reset() {
        activeSessions.values.forEach { it.close() }
        activeSessions.clear()
    }

    /**
     * Обрабатывает сырой IP-пакет, полученный из TUN-дескриптора.
     * Возвращает true, если пакет был перехвачен и обработан на уровне TCP.
     */
    fun processTunPacket(
        packet: ByteArray,
        length: Int,
        tunOutput: OutputStream
    ): Boolean {
        if (length < 20) return false

        // Проверка версии IP (0x4 = IPv4)
        val ipVer = (packet[0].toInt() and 0xFF) shr 4
        if (ipVer != 4) return false

        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (length < ihl + 20) return false

        val protocol = packet[9].toInt() and 0xFF
        if (protocol != 6) return false // Режимы работы только с TCP пакетами

        val srcIp = packet.copyOfRange(12, 16)
        val dstIp = packet.copyOfRange(16, 20)

        val srcIpStr = InetAddress.getByAddress(srcIp).hostAddress ?: "0.0.0.0"
        val dstIpStr = InetAddress.getByAddress(dstIp).hostAddress ?: "0.0.0.0"

        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)

        val tcpDataOffset = ((packet[ihl + 12].toInt() and 0xFF) shr 4) * 4
        val tcpFlags = packet[ihl + 13].toInt() and 0xFF

        val isSyn = (tcpFlags and 0x02) != 0
        val isAck = (tcpFlags and 0x10) != 0
        val isFin = (tcpFlags and 0x01) != 0
        val isRst = (tcpFlags and 0x04) != 0

        val seqNum = readInt(packet, ihl + 4)
        val ackNum = readInt(packet, ihl + 8)

        val payloadOffset = ihl + tcpDataOffset
        val payloadSize = (length - payloadOffset).coerceAtLeast(0)

        val sessionKey = "$srcIpStr:$srcPort->$dstIpStr:$dstPort"

        if (isSyn && !isAck) {
            // Новое TCP соединение (SYN)
            Log.d(TAG, "TUN TCP: Получен SYN для сессии $sessionKey")

            val session = TcpSession(
                srcIp = srcIp,
                dstIp = dstIp,
                srcIpStr = srcIpStr,
                dstIpStr = dstIpStr,
                srcPort = srcPort,
                dstPort = dstPort,
                clientSeq = seqNum,
                tunOutput = tunOutput
            )
            activeSessions[sessionKey] = session

            // Формируем и отправляем TCP SYN-ACK пакет в TUN интерфейс
            val synAckPacket = createIpTcpPacket(
                srcIp = dstIp,
                dstIp = srcIp,
                srcPort = dstPort,
                dstPort = srcPort,
                seqNum = session.serverSeq,
                ackNum = seqNum + 1,
                flags = 0x12, // SYN + ACK
                payload = ByteArray(0)
            )
            session.serverSeq++
            session.clientSeq++

            synchronized(tunOutput) {
                try {
                    tunOutput.write(synAckPacket)
                    tunOutput.flush()
                } catch (e: Exception) {
                    Log.e(TAG, "TUN TCP: Ошибка записи SYN-ACK пакета", e)
                }
            }

            // Инициализация целевого защищенного сокета в фоне
            executor.execute {
                session.connectTargetSocket()
            }
            return true
        }

        val session = activeSessions[sessionKey] ?: return false

        if (isRst || isFin) {
            Log.d(TAG, "TUN TCP: Завершение сессии $sessionKey (FIN/RST)")
            session.close()
            activeSessions.remove(sessionKey)

            if (isFin) {
                val finAckPacket = createIpTcpPacket(
                    srcIp = dstIp,
                    dstIp = srcIp,
                    srcPort = dstPort,
                    dstPort = srcPort,
                    seqNum = session.serverSeq,
                    ackNum = seqNum + (if (payloadSize > 0) payloadSize else 1),
                    flags = 0x11, // FIN + ACK
                    payload = ByteArray(0)
                )
                synchronized(tunOutput) {
                    try {
                        tunOutput.write(finAckPacket)
                        tunOutput.flush()
                    } catch (_: Exception) {}
                }
            }
            return true
        }

        if (payloadSize > 0) {
            val payload = packet.copyOfRange(payloadOffset, length)
            session.clientSeq += payloadSize

            executor.execute {
                session.handleClientPayload(payload, activeStrategy, dpiEngine)
            }
            return true
        }

        return true
    }

    private class TcpSession(
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcIpStr: String,
        val dstIpStr: String,
        val srcPort: Int,
        val dstPort: Int,
        var clientSeq: Int,
        val tunOutput: OutputStream
    ) {
        var serverSeq: Int = 1000
        var targetSocket: Socket? = null
        private var isClosed = false

        fun connectTargetSocket() {
            try {
                val socket = Socket()
                val protected = ZapretVpnService.protectSocket(socket)
                Log.d(TAG, "TUN TCP: Подключение к целевому серверу $dstIpStr:$dstPort (protected=$protected)...")
                socket.connect(InetSocketAddress(dstIpStr, dstPort), 8000)
                targetSocket = socket
                Log.d(TAG, "TUN TCP: Защищенный сокет успешно подключен к $dstIpStr:$dstPort")
            } catch (e: Exception) {
                Log.e(TAG, "TUN TCP: Не удалось подключить сокет к $dstIpStr:$dstPort", e)
                close()
            }
        }

        fun handleClientPayload(
            payload: ByteArray,
            strategy: DpiStrategy,
            dpiEngine: DpiBypassEngine
        ) {
            val socket = targetSocket ?: run {
                connectTargetSocket()
                targetSocket ?: return
            }

            try {
                val extractedHost = dpiEngine.extractSniFromTlsClientHello(payload)
                val targetHost = extractedHost ?: dstIpStr

                if (dpiEngine.shouldApplyBypass(extractedHost, dstIpStr, strategy, dstPort)) {
                    Log.d(
                        TAG,
                        "TUN ByeDPI: Применение стратегии обхода для $targetHost ($dstIpStr:$dstPort). SplitPos=${strategy.splitPosition}, Disorder=${strategy.disorder}"
                    )
                    val fakePackets = dpiEngine.buildFakePackets(strategy, extractedHost)
                    val out = socket.getOutputStream()

                    for (fake in fakePackets) {
                        out.write(fake)
                    }

                    val parts = dpiEngine.processPayload(payload, strategy)
                    for (part in parts) {
                        out.write(part)
                    }
                    out.flush()
                } else {
                    Log.d(TAG, "TUN TCP: Прямая передача данных на $dstIpStr:$dstPort без ByeDPI")
                    val out = socket.getOutputStream()
                    out.write(payload)
                    out.flush()
                }

                // Отправляем ACK клиенту в TUN
                sendAckToTun(payload.size)

                // Читаем ответ от целевого сервера и отправляем в TUN
                readTargetResponseAndSendToTun(socket.getInputStream())

            } catch (e: Exception) {
                Log.e(TAG, "TUN TCP: Ошибка при обработке данных для $dstIpStr:$dstPort", e)
                close()
            }
        }

        private fun sendAckToTun(payloadLength: Int) {
            val ackPacket = createIpTcpPacket(
                srcIp = dstIp,
                dstIp = srcIp,
                srcPort = dstPort,
                dstPort = srcPort,
                seqNum = serverSeq,
                ackNum = clientSeq,
                flags = 0x10, // ACK
                payload = ByteArray(0)
            )
            synchronized(tunOutput) {
                try {
                    tunOutput.write(ackPacket)
                    tunOutput.flush()
                } catch (_: Exception) {}
            }
        }

        private fun readTargetResponseAndSendToTun(inStream: InputStream) {
            val buffer = ByteArray(8192)
            try {
                val available = inStream.available()
                if (available > 0) {
                    val readBytes = inStream.read(buffer)
                    if (readBytes > 0) {
                        val responsePayload = buffer.copyOfRange(0, readBytes)
                        val dataPacket = createIpTcpPacket(
                            srcIp = dstIp,
                            dstIp = srcIp,
                            srcPort = dstPort,
                            dstPort = srcPort,
                            seqNum = serverSeq,
                            ackNum = clientSeq,
                            flags = 0x18, // PSH + ACK
                            payload = responsePayload
                        )
                        serverSeq += readBytes

                        synchronized(tunOutput) {
                            tunOutput.write(dataPacket)
                            tunOutput.flush()
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        fun close() {
            if (isClosed) return
            isClosed = true
            try { targetSocket?.close() } catch (_: Exception) {}
            targetSocket = null
        }
    }

    companion object {
        private const val TAG = "ZapretVpn"

        private fun readInt(data: ByteArray, offset: Int): Int {
            return ((data[offset].toInt() and 0xFF) shl 24) or
                    ((data[offset + 1].toInt() and 0xFF) shl 16) or
                    ((data[offset + 2].toInt() and 0xFF) shl 8) or
                    (data[offset + 3].toInt() and 0xFF)
        }

        private fun createIpTcpPacket(
            srcIp: ByteArray,
            dstIp: ByteArray,
            srcPort: Int,
            dstPort: Int,
            seqNum: Int,
            ackNum: Int,
            flags: Int,
            payload: ByteArray
        ): ByteArray {
            val totalLength = 20 + 20 + payload.size
            val packet = ByteArray(totalLength)

            // IP Header (20 bytes)
            packet[0] = 0x45.toByte() // Version 4, IHL 5
            packet[1] = 0x00.toByte()
            packet[2] = ((totalLength shr 8) and 0xFF).toByte()
            packet[3] = (totalLength and 0xFF).toByte()
            packet[4] = 0x12.toByte()
            packet[5] = 0x34.toByte()
            packet[6] = 0x40.toByte() // Don't fragment
            packet[7] = 0x00.toByte()
            packet[8] = 64.toByte()  // TTL
            packet[9] = 6.toByte()   // Protocol TCP

            System.arraycopy(srcIp, 0, packet, 12, 4)
            System.arraycopy(dstIp, 0, packet, 16, 4)

            val ipChecksum = calculateChecksum(packet, 0, 20)
            packet[10] = ((ipChecksum shr 8) and 0xFF).toByte()
            packet[11] = (ipChecksum and 0xFF).toByte()

            // TCP Header (20 bytes)
            val tcpOffset = 20
            packet[tcpOffset] = ((srcPort shr 8) and 0xFF).toByte()
            packet[tcpOffset + 1] = (srcPort and 0xFF).toByte()
            packet[tcpOffset + 2] = ((dstPort shr 8) and 0xFF).toByte()
            packet[tcpOffset + 3] = (dstPort and 0xFF).toByte()

            packet[tcpOffset + 4] = ((seqNum shr 24) and 0xFF).toByte()
            packet[tcpOffset + 5] = ((seqNum shr 16) and 0xFF).toByte()
            packet[tcpOffset + 6] = ((seqNum shr 8) and 0xFF).toByte()
            packet[tcpOffset + 7] = (seqNum and 0xFF).toByte()

            packet[tcpOffset + 8] = ((ackNum shr 24) and 0xFF).toByte()
            packet[tcpOffset + 9] = ((ackNum shr 16) and 0xFF).toByte()
            packet[tcpOffset + 10] = ((ackNum shr 8) and 0xFF).toByte()
            packet[tcpOffset + 11] = (ackNum and 0xFF).toByte()

            packet[tcpOffset + 12] = 0x50.toByte() // Data offset 5 (20 bytes)
            packet[tcpOffset + 13] = flags.toByte()
            packet[tcpOffset + 14] = 0xFF.toByte() // Window size 65535
            packet[tcpOffset + 15] = 0xFF.toByte()

            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, packet, 40, payload.size)
            }

            val tcpChecksum = calculateTcpChecksum(srcIp, dstIp, packet, tcpOffset, 20 + payload.size)
            packet[tcpOffset + 16] = ((tcpChecksum shr 8) and 0xFF).toByte()
            packet[tcpOffset + 17] = (tcpChecksum and 0xFF).toByte()

            return packet
        }

        private fun calculateChecksum(data: ByteArray, offset: Int, length: Int): Int {
            var sum = 0L
            var i = offset
            while (i < offset + length - 1) {
                val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
                sum += word
                i += 2
            }
            if (i < offset + length) {
                sum += (data[i].toInt() and 0xFF) shl 8
            }
            while (sum shr 16 > 0) {
                sum = (sum and 0xFFFF) + (sum shr 16)
            }
            return (sum.inv() and 0xFFFF).toInt()
        }

        private fun calculateTcpChecksum(
            srcIp: ByteArray,
            dstIp: ByteArray,
            packet: ByteArray,
            tcpOffset: Int,
            tcpLength: Int
        ): Int {
            var sum = 0L
            sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
            sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
            sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
            sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
            sum += 6 // Protocol TCP
            sum += tcpLength

            var i = tcpOffset
            while (i < tcpOffset + tcpLength - 1) {
                val word = ((packet[i].toInt() and 0xFF) shl 8) or (packet[i + 1].toInt() and 0xFF)
                sum += word
                i += 2
            }
            if (i < tcpOffset + tcpLength) {
                sum += (packet[i].toInt() and 0xFF) shl 8
            }
            while (sum shr 16 > 0) {
                sum = (sum and 0xFFFF) + (sum shr 16)
            }
            return (sum.inv() and 0xFFFF).toInt()
        }
    }
}
