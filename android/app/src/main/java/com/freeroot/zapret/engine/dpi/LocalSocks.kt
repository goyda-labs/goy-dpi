package com.freeroot.zapret.engine.dpi

import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.SocketFactory

internal fun OkHttpClient.Builder.useLocalSocks(port: Int, resolveAtProxy: Boolean = false): OkHttpClient.Builder =
    if (resolveAtProxy) {
        proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            .socketFactory(SocketFactory.getDefault())
    } else proxy(Proxy.NO_PROXY).socketFactory(LocalSocksSocketFactory(port))

private class LocalSocksSocketFactory(port: Int) : SocketFactory() {
    private val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))

    override fun createSocket(): Socket = Socket(socks)
    override fun createSocket(host: String, port: Int): Socket =
        connected(InetSocketAddress(host, port))
    override fun createSocket(host: InetAddress, port: Int): Socket =
        connected(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(host, port), InetSocketAddress(local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    private fun connected(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        val socket = createSocket()
        try {
            if (local != null) socket.bind(local)
            socket.connect(remote)
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }
}
