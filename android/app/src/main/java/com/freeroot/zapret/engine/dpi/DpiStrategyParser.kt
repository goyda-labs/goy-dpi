package com.freeroot.zapret.engine.dpi

import com.freeroot.zapret.data.model.StrategyMode
import com.freeroot.zapret.data.model.ZapretProfile

/**
 * Парсер параметров стратегии обхода DPI из профиля ZapretProfile и флагов командной строки.
 */
object DpiStrategyParser {

    /**
     * Преобразует объект ZapretProfile в DpiStrategy.
     */
    fun parse(profile: ZapretProfile): DpiStrategy {
        var splitPos = profile.splitPosition
        var ttl = profile.ttl
        var fakePayloadBytes: ByteArray? = parseHex(profile.fakePacketParams.fakePayloadHex)
        var fakeSize = profile.fakePacketParams.fakeSize
        var repeats = profile.fakePacketParams.repeats
        var disorder = false
        val hostList = profile.hostList.toMutableSet()
        val ipSet = mutableSetOf<String>()

        if (profile.customCommandFlags.isNotBlank()) {
            val flags = profile.customCommandFlags.split("\\s+".toRegex())
            for (flag in flags) {
                val clean = flag.trim()
                if (clean.isBlank()) continue
                val parts = clean.split("=", limit = 2)
                val key = parts[0]
                val valStr = if (parts.size > 1) parts[1].trim('"') else ""

                when (key) {
                    "--split-pos" -> {
                        valStr.toIntOrNull()?.let { splitPos = it }
                    }
                    "--ttl", "--fake-ttl" -> {
                        valStr.toIntOrNull()?.let { ttl = it }
                    }
                    "--fake-payload" -> {
                        parseHex(valStr)?.let { fakePayloadBytes = it }
                    }
                    "--fake-size" -> {
                        valStr.toIntOrNull()?.let { fakeSize = it }
                    }
                    "--repeats" -> {
                        valStr.toIntOrNull()?.let { repeats = it }
                    }
                    "--disorder" -> {
                        disorder = true
                    }
                    "--hostlist" -> {
                        if (valStr.isNotBlank()) hostList.add(valStr)
                    }
                    "--ipset" -> {
                        if (valStr.isNotBlank()) ipSet.add(valStr)
                    }
                    else -> {
                        if (clean.startsWith("--dpi-desync=disorder")) {
                            disorder = true
                        }
                    }
                }
            }
        }

        return DpiStrategy(
            splitPosition = splitPos,
            fakeTtl = ttl,
            fakePayload = fakePayloadBytes,
            fakeSize = fakeSize,
            repeats = repeats,
            disorder = disorder,
            hostList = hostList,
            ipSet = ipSet,
            mode = profile.strategyMode,
            customFlags = profile.customCommandFlags
        )
    }

    fun parseFlags(flagsStr: String): DpiStrategy {
        val dummyProfile = ZapretProfile(
            id = "dummy",
            name = "Dummy",
            strategyMode = StrategyMode.BYE_DPI,
            customCommandFlags = flagsStr
        )
        return parse(dummyProfile)
    }

    /**
     * Вспомогательный метод для парсинга hex-строки в массив байт.
     */
    fun parseHex(hex: String?): ByteArray? {
        if (hex.isNullOrBlank()) return null
        val cleanHex = hex.replace(" ", "").replace("0x", "")
        if (cleanHex.length % 2 != 0) return null
        return try {
            ByteArray(cleanHex.length / 2) { i ->
                cleanHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }
}
