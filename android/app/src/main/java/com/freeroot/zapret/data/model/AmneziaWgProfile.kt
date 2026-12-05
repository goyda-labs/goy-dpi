package com.freeroot.zapret.data.model

/**
 * Data model for AmneziaWG noise parameters across versions 1.0, 2.0, 3.0, and 3.1.
 */
data class AmneziaWgNoiseParams(
    val jc: Int = 4,
    val jmin: Int = 40,
    val jmax: Int = 70,
    val s1: Int = 15,
    val s2: Int = 30,
    val s3: Int = 0,
    val s4: Int = 0,
    val h1: Long = 1L,
    val h2: Long = 2L,
    val h3: Long = 3L,
    val h4: Long = 4L,
    val i1: String? = null,
    val i2: String? = null,
    val i3: String? = null,
    val i4: String? = null,
    val f1: Long? = null,
    val f2: Long? = null,
    val f3: Long? = null,
    val p1: Long? = null,
    val p2: Long? = null,
    val p3: Long? = null,
    val p4: Long? = null,
    val headerRanges: List<String> = emptyList(),
    val i5: String? = null
)

/**
 * Data model for AmneziaWG VPN Profile.
 */
data class AmneziaWgProfile(
    val id: String,
    val name: String,
    val endpoints: List<String>,
    val addresses: List<String>,
    val privateKey: String,
    val publicKey: String,
    val presharedKey: String? = null,
    val dnsServers: List<String> = listOf("1.1.1.1", "8.8.8.8"),
    val mtu: Int = 1420,
    val noiseParams: AmneziaWgNoiseParams = AmneziaWgNoiseParams(),
    val allowedIPs: List<String> = listOf("0.0.0.0/0", "::/0"),
    val persistentKeepalive: Int? = null
)
