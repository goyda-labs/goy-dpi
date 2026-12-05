package com.freeroot.zapret.engine.tg

import org.junit.Test
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName

class TgRelayAutoSelectorTest {

    @Test
    fun testPrintAllDecodedDomains() {
        val domains = TgDomainCodec.getDecodedDomains()
        println("=== DECODED RELAY DOMAINS ===")
        domains.forEachIndexed { index, domain ->
            println("${index + 1}: $domain")
        }
    }

    @Test
    fun testCloudflareRelay() {
        val host = TgDomainCodec.decode("mkuosckvso.com")
        println("Testing $host")
        // ...
    }
}
