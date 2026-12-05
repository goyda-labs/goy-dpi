package com.freeroot.zapret.data.parser

import org.junit.Assert.assertEquals
import org.junit.Test

class AmneziaWgConfigParserTest {
    @Test
    fun preservesMagicHeaderRangesAndI5AfterStorageAndExport() {
        val profile = AmneziaWgConfigParser.parseConfig("""
            [Interface]
            PrivateKey = private
            Address = 10.0.0.2/32
            H1 = 100-200
            H2 = 550
            H3 = 300-400
            I5 = <b 0xaabb>
            [Peer]
            PublicKey = public
            Endpoint = 192.0.2.1:2408
            AllowedIPs = 0.0.0.0/0
        """.trimIndent())
        val stored = com.freeroot.zapret.data.local.entity.AmneziaWgProfileEntity.fromDomain(profile).toDomain()
        val roundTrip = AmneziaWgConfigParser.parseConfig(AmneziaWgConfigParser.exportConfig(stored))
        assertEquals(listOf("100-200", "", "300-400", ""), roundTrip.noiseParams.headerRanges)
        assertEquals(550L, roundTrip.noiseParams.h2)
        assertEquals("<b 0xaabb>", roundTrip.noiseParams.i5)
    }

    @Test
    fun testParseAwg10ConfigWithDecimalAndHex() {
        val conf = """
            # AWG 1.0 Profile comment
            [Interface]
            privateKey = PRIV_KEY_10 # interface private key
            address = 10.0.0.2/32, fd00::2/128
            dns = 1.1.1.1, 8.8.8.8
            mtu = 1420
            jc = 8
            jmin = 30
            jmax = 90
            s1 = 20
            s2 = 40
            h1 = 0x1A2B3C4D ; Hexadecimal H1
            h2 = 0x20
            h3 = 30
            h4 = 0xFFFFFFFF

            [Peer]
            publicKey = PUB_KEY_10
            endpoint = 192.168.1.1:51820
            allowedIPs = 0.0.0.0/0
            persistentKeepalive = 25
        """.trimIndent()

        val profile = AmneziaWgConfigParser.parseConfConfig(conf, "AWG 1.0 Profile")

        assertEquals("AWG 1.0 Profile", profile.name)
        assertEquals("PRIV_KEY_10", profile.privateKey)
        assertEquals("PUB_KEY_10", profile.publicKey)
        assertEquals(listOf("192.168.1.1:51820"), profile.endpoints)
        assertEquals(listOf("10.0.0.2/32", "fd00::2/128"), profile.addresses)
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), profile.dnsServers)
        assertEquals(1420, profile.mtu)
        assertEquals(8, profile.noiseParams.jc)
        assertEquals(30, profile.noiseParams.jmin)
        assertEquals(90, profile.noiseParams.jmax)
        assertEquals(20, profile.noiseParams.s1)
        assertEquals(40, profile.noiseParams.s2)
        assertEquals(0x1A2B3C4DL, profile.noiseParams.h1)
        assertEquals(0x20L, profile.noiseParams.h2)
        assertEquals(30L, profile.noiseParams.h3)
        assertEquals(4294967295L, profile.noiseParams.h4)
        assertEquals(listOf("0.0.0.0/0"), profile.allowedIPs)
        assertEquals(Integer.valueOf(25), profile.persistentKeepalive)
    }

    @Test
    fun testParseAwg20ConfigWithIParametersAndS3S4() {
        val conf = """
            [interface]
            PrivateKey = PRIV_KEY_20
            Address = 10.2.0.2/32
            DNS = 1.0.0.1
            Jc = 4
            Jmin = 40
            Jmax = 70
            S1 = 0
            S2 = 0
            S3 = 10
            S4 = 20
            H1 = 1
            H2 = 2
            H3 = 3
            H4 = 4
            I1 = <b 0xc5000000010826d86f66ad7ce163000044d0281711d7>
            I2 = 0x12345678
            I3 = plain_text_init_payload
            I4 = 100

            [peer]
            PublicKey = PUB_KEY_20
            Endpoint = 162.159.192.1:2408
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()

        val profile = AmneziaWgConfigParser.parseConfConfig(conf, "AWG 2.0 Profile")

        assertEquals("PRIV_KEY_20", profile.privateKey)
        assertEquals("PUB_KEY_20", profile.publicKey)
        assertEquals(10, profile.noiseParams.s3)
        assertEquals(20, profile.noiseParams.s4)
        assertEquals("<b 0xc5000000010826d86f66ad7ce163000044d0281711d7>", profile.noiseParams.i1)
        assertEquals("0x12345678", profile.noiseParams.i2)
        assertEquals("plain_text_init_payload", profile.noiseParams.i3)
        assertEquals("100", profile.noiseParams.i4)
    }

    @Test
    fun testParseAwg30And31ConfigWithFlagsAndPadding() {
        val conf = """
            [Interface]
            PrivateKey = PRIV_KEY_30
            Address = 172.16.0.2/32
            MTU = 1360
            JC = 5
            JMIN = 50
            JMAX = 100
            S1 = 15
            S2 = 30
            H1 = 0x100
            H2 = 0x200
            H3 = 0x300
            H4 = 0x400
            F1 = 0x01
            F2 = 2
            F3 = 0x03
            P1 = 100
            P2 = 0x200
            P3 = 300
            P4 = 0x400

            [Peer]
            PublicKey = PUB_KEY_30
            Endpoint = 10.0.0.1:51820
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()

        val profile = AmneziaWgConfigParser.parseConfig(conf, "AWG 3.1 Profile")

        assertEquals("PRIV_KEY_30", profile.privateKey)
        assertEquals(0x1L, profile.noiseParams.f1)
        assertEquals(2L, profile.noiseParams.f2)
        assertEquals(0x3L, profile.noiseParams.f3)
        assertEquals(100L, profile.noiseParams.p1)
        assertEquals(0x200L, profile.noiseParams.p2)
        assertEquals(300L, profile.noiseParams.p3)
        assertEquals(0x400L, profile.noiseParams.p4)
    }

    @Test
    fun testParseMultiplePeers() {
        val conf = """
            [Interface]
            PrivateKey = PRIV_MULTI
            Address = 10.1.0.2/32

            [Peer]
            PublicKey = PEER1_PUB
            Endpoint = 1.1.1.1:51820
            AllowedIPs = 10.0.0.0/8
            PersistentKeepalive = 25

            [Peer]
            PublicKey = PEER2_PUB
            Endpoint = 2.2.2.2:51820
            AllowedIPs = 172.16.0.0/12
        """.trimIndent()

        val profile = AmneziaWgConfigParser.parseConfConfig(conf, "Multi-Peer Profile")

        assertEquals("PRIV_MULTI", profile.privateKey)
        assertEquals("PEER1_PUB", profile.publicKey) // primary peer
        assertEquals(listOf("1.1.1.1:51820", "2.2.2.2:51820"), profile.endpoints)
        assertEquals(listOf("10.0.0.0/8", "172.16.0.0/12"), profile.allowedIPs)
        assertEquals(Integer.valueOf(25), profile.persistentKeepalive)
    }

    @Test
    fun testExportAndReParseConfigRoundtrip() {
        val original = AmneziaWgConfigParser.parseConfConfig("""
            [Interface]
            PrivateKey = PRIV_ROUNDTRIP
            Address = 10.99.0.2/32
            DNS = 1.1.1.1
            MTU = 1280
            Jc = 6
            Jmin = 45
            Jmax = 85
            S1 = 10
            S2 = 25
            S3 = 5
            S4 = 15
            H1 = 12345
            H2 = 67890
            H3 = 11223
            H4 = 44556
            I1 = <b 0xaabbccdd>
            F1 = 1
            P1 = 50

            [Peer]
            PublicKey = PUB_ROUNDTRIP
            PresharedKey = PSK_ROUNDTRIP
            Endpoint = 203.0.113.5:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 30
        """.trimIndent(), "Roundtrip Profile")

        val exported = AmneziaWgConfigParser.exportConfig(original)
        val reParsed = AmneziaWgConfigParser.parseConfConfig(exported, "ReParsed Profile")

        assertEquals(original.privateKey, reParsed.privateKey)
        assertEquals(original.publicKey, reParsed.publicKey)
        assertEquals(original.presharedKey, reParsed.presharedKey)
        assertEquals(original.endpoints, reParsed.endpoints)
        assertEquals(original.addresses, reParsed.addresses)
        assertEquals(original.mtu, reParsed.mtu)
        assertEquals(original.allowedIPs, reParsed.allowedIPs)
        assertEquals(original.persistentKeepalive, reParsed.persistentKeepalive)

        val oNoise = original.noiseParams
        val rNoise = reParsed.noiseParams
        assertEquals(oNoise.jc, rNoise.jc)
        assertEquals(oNoise.jmin, rNoise.jmin)
        assertEquals(oNoise.jmax, rNoise.jmax)
        assertEquals(oNoise.s1, rNoise.s1)
        assertEquals(oNoise.s2, rNoise.s2)
        assertEquals(oNoise.s3, rNoise.s3)
        assertEquals(oNoise.s4, rNoise.s4)
        assertEquals(oNoise.h1, rNoise.h1)
        assertEquals(oNoise.h2, rNoise.h2)
        assertEquals(oNoise.h3, rNoise.h3)
        assertEquals(oNoise.h4, rNoise.h4)
        assertEquals(oNoise.i1, rNoise.i1)
        assertEquals(oNoise.f1, rNoise.f1)
        assertEquals(oNoise.p1, rNoise.p1)
    }

    @Test
    fun testParseJsonConfigFullAwg() {
        val json = """
            {
                "name": "JSON AWG Profile",
                "privateKey": "PRIV_JSON",
                "publicKey": "PUB_JSON",
                "presharedKey": "PSK_JSON",
                "endpoints": ["1.1.1.1:51820"],
                "addresses": ["10.8.0.2/24"],
                "mtu": 1400,
                "persistentKeepalive": 20,
                "jc": 7,
                "jmin": 15,
                "jmax": 65,
                "s1": 12,
                "s2": 24,
                "s3": 3,
                "s4": 6,
                "h1": "0x1234",
                "h2": "0x5678",
                "h3": 3344,
                "h4": 5566,
                "i1": "custom_payload",
                "f1": "0x01",
                "p1": 80
            }
        """.trimIndent()

        val profile = AmneziaWgConfigParser.parseJsonConfig(json, "Default JSON")

        assertEquals("JSON AWG Profile", profile.name)
        assertEquals("PRIV_JSON", profile.privateKey)
        assertEquals("PUB_JSON", profile.publicKey)
        assertEquals("PSK_JSON", profile.presharedKey)
        assertEquals(listOf("1.1.1.1:51820"), profile.endpoints)
        assertEquals(1400, profile.mtu)
        assertEquals(Integer.valueOf(20), profile.persistentKeepalive)
        assertEquals(7, profile.noiseParams.jc)
        assertEquals(15, profile.noiseParams.jmin)
        assertEquals(65, profile.noiseParams.jmax)
        assertEquals(12, profile.noiseParams.s1)
        assertEquals(24, profile.noiseParams.s2)
        assertEquals(3, profile.noiseParams.s3)
        assertEquals(6, profile.noiseParams.s4)
        assertEquals(0x1234L, profile.noiseParams.h1)
        assertEquals(0x5678L, profile.noiseParams.h2)
        assertEquals(3344L, profile.noiseParams.h3)
        assertEquals(5566L, profile.noiseParams.h4)
        assertEquals("custom_payload", profile.noiseParams.i1)
        assertEquals(1L, profile.noiseParams.f1)
        assertEquals(80L, profile.noiseParams.p1)
    }
}
