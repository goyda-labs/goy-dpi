package com.freeroot.zapret.engine.tg

/**
 * Декодер зашифрованных доменов для Cloudflare WebSocket прокси Telegram.
 * Воспроизводит алгоритм из TgBridge.cs (Windows-версия ZapretWidget).
 */
object TgDomainCodec {

    private val ENCODED_DOMAINS = listOf(
        "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com", "awzwsldi.com",
        "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com", "dmohrsgmohcrwb.com", "vwbmtmoi.com", "khgrre.com",
        "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com", "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com",
        "efabnxaowuzs.com", "zaftuzsftqdq.com"
    )

    /**
     * Расшифровывает доменную строку.
     */
    fun decode(domain: String): String {
        if (!domain.endsWith(".com")) return domain
        val prefix = domain.substring(0, domain.length - 4)
        val letterCount = prefix.count { it.isLetter() }
        val sb = StringBuilder()

        for (c in prefix) {
            if (!c.isLetter()) {
                sb.append(c)
                continue
            }
            val base = if (c.code > 96) 97 else 65
            val shifted = (((c.code - base - letterCount) % 26 + 26) % 26 + base).toChar()
            sb.append(shifted)
        }
        return "$sb.co.uk"
    }

    /**
     * Возвращает полный список декодированных доменов-реле.
     */
    fun getDecodedDomains(): List<String> {
        return ENCODED_DOMAINS.map { decode(it) }
    }

    /**
     * Возвращает домены для выбора реле по умолчанию.
     */
    fun getRelayChoices(): List<String> {
        return ENCODED_DOMAINS.take(6).map { decode(it) }
    }
}
