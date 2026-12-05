package com.freeroot.zapret.data.repository

import com.freeroot.zapret.data.local.dao.TachyonListDao
import com.freeroot.zapret.data.local.entity.TachyonListEntity
import com.freeroot.zapret.data.model.TachyonList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

interface TachyonRepository {
    fun getAllLists(): Flow<List<TachyonList>>
    suspend fun saveList(list: TachyonList)
    suspend fun toggleListEnabled(id: String)
    suspend fun deleteList(id: String)
    suspend fun importCustomList(name: String, category: String, textContent: String)
    suspend fun fetchAndUpdateTachyonCatalogFromServer(): Result<Int>
    suspend fun initDefaultListsIfEmpty()
}

class TachyonRepositoryImpl(
    private val dao: TachyonListDao
) : TachyonRepository {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    override fun getAllLists(): Flow<List<TachyonList>> {
        return dao.getAllLists().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override suspend fun saveList(list: TachyonList) {
        dao.insertOrUpdate(TachyonListEntity.fromDomain(list))
    }

    override suspend fun toggleListEnabled(id: String) {
        val existing = dao.getListById(id) ?: return
        val updated = existing.copy(isEnabled = !existing.isEnabled)
        dao.insertOrUpdate(updated)
    }

    override suspend fun deleteList(id: String) {
        dao.deleteById(id)
    }

    override suspend fun importCustomList(name: String, category: String, textContent: String) {
        val lines = textContent.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }
        val domains = mutableListOf<String>()
        val ips = mutableListOf<String>()

        for (line in lines) {
            if (line.matches(Regex("^[0-9./]+$"))) {
                ips.add(line)
            } else {
                domains.add(line)
            }
        }

        val newList = TachyonList(
            id = "tachyon_custom_${UUID.randomUUID().toString().take(8)}",
            name = name.ifBlank { "Пользовательский список" },
            category = category.ifBlank { "Пользовательские" },
            itemCount = domains.size + ips.size,
            isEnabled = true,
            domains = domains,
            ips = ips,
            isCustomImport = true,
            lastUpdated = System.currentTimeMillis()
        )
        dao.insertOrUpdate(TachyonListEntity.fromDomain(newList))
    }

    override suspend fun fetchAndUpdateTachyonCatalogFromServer(): Result<Int> = withContext(Dispatchers.IO) {
        val urls = listOf(
            "https://raw.githubusercontent.com/Dushnilin/tachyon-lists/main/release/catalog.json",
            "https://cdn.jsdelivr.net/gh/Dushnilin/tachyon-lists@main/release/catalog.json"
        )

        var jsonStr: String? = null
        for (url in urls) {
            try {
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        jsonStr = resp.body?.string()
                        if (!jsonStr.isNullReplaceBlank()) break
                    }
                }
            } catch (_: Exception) {}
        }

        if (jsonStr.isNullOrBlank()) {
            return@withContext Result.failure(Exception("Не удалось загрузить каталог Tachyon с сервера"))
        }

        try {
            val rootObj = JSONObject(jsonStr!!)
            val listsArr = rootObj.optJSONArray("lists") ?: return@withContext Result.failure(Exception("Некорректный формат JSON"))
            
            val newLists = mutableListOf<TachyonListEntity>()
            for (i in 0 until listsArr.length()) {
                val item = listsArr.getJSONObject(i)
                val id = item.optString("id")
                if (id.isBlank()) continue

                val title = item.optString("title", id)
                val rawGroup = item.optString("group", "other")
                val category = mapGroupToCategory(rawGroup)
                
                val counts = item.optJSONObject("counts")
                val totalItems = (counts?.optInt("domain_suffix", 0) ?: 0) + (counts?.optInt("domain_keyword", 0) ?: 0) + (counts?.optInt("ipv4_cidr", 0) ?: 0)

                val entity = TachyonListEntity(
                    id = "tachyon_$id",
                    name = title,
                    category = category,
                    itemCount = if (totalItems > 0) totalItems else 50,
                    isEnabled = false,
                    domains = emptyList(),
                    ips = emptyList(),
                    isCustomImport = false,
                    lastUpdated = System.currentTimeMillis()
                )
                newLists.add(entity)
            }

            if (newLists.isNotEmpty()) {
                dao.insertAll(newLists)
            }
            Result.success(newLists.size)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun String?.isNullReplaceBlank(): Boolean = this.isNullOrBlank()

    private fun mapGroupToCategory(group: String): String {
        return when (group.lowercase()) {
            "regional" -> "Региональные & Обход"
            "direct" -> "Прямой доступ (Direct)"
            "ai" -> "AI-сервисы"
            "media", "social" -> "Соцсети & Медиа"
            "gaming" -> "Игровые сервисы"
            "tech" -> "Технологии & Софт"
            "infra" -> "Инфраструктура & DNS"
            "block" -> "Блокировка / Защита"
            else -> "Пользовательские"
        }
    }

    override suspend fun initDefaultListsIfEmpty() {
        val defaults = listOf(
            TachyonList(
                id = "tachyon_russia_inside",
                name = "Россия (внутри) — сводный набор ресурсов",
                category = "Региональные & Обход",
                itemCount = 74000,
                isEnabled = true,
                domains = listOf("instagram.com", "facebook.com", "twitter.com", "x.com", "youtube.com", "googlevideo.com", "ytimg.com", "notion.so"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_geoblock",
                name = "Геоблок — зарубежные сервисы (США/Европа)",
                category = "Региональные & Обход",
                itemCount = 12500,
                isEnabled = true,
                domains = listOf("openai.com", "chatgpt.com", "anthropic.com", "claude.ai", "spotify.com", "canva.com"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_antifilter",
                name = "Antifilter Community — сводный список сообщества",
                category = "Региональные & Обход",
                itemCount = 45000,
                isEnabled = true,
                domains = listOf("rutracker.org", "nntp.org", "medium.com", "patreon.com"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_ru_whitelist",
                name = "Белый список РФ (Direct) — Госуслуги, банки",
                category = "Прямой доступ (Direct)",
                itemCount = 3400,
                isEnabled = true,
                domains = listOf("gosuslugi.ru", "sberbank.ru", "tbank.ru", "vtb.ru", "yandex.ru"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_ai_all",
                name = "Нейросети и ИИ (OpenAI, Claude, Gemini, DeepSeek)",
                category = "AI-сервисы",
                itemCount = 920,
                isEnabled = true,
                domains = listOf("openai.com", "chatgpt.com", "oaistatic.com", "anthropic.com", "claude.ai", "gemini.google.com", "deepseek.com", "midjourney.com", "huggingface.co"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_social_media",
                name = "Соцсети & Медиа (YouTube, Discord, Telegram, Meta)",
                category = "Соцсети & Медиа",
                itemCount = 3500,
                isEnabled = true,
                domains = listOf("instagram.com", "facebook.com", "cdninstagram.com", "fbcdn.net", "twitter.com", "x.com", "twimg.com", "youtube.com", "googlevideo.com", "ytimg.com", "discord.com", "discord.gg", "telegram.org", "tiktok.com", "twitch.tv"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_gaming_all",
                name = "Игровые платформы (Steam, Epic, PSN, Xbox, CoD)",
                category = "Игровые сервисы",
                itemCount = 1850,
                isEnabled = true,
                domains = listOf("steampowered.com", "steamcommunity.com", "epicgames.com", "playstation.com", "xboxlive.com", "battle.net", "ea.com", "ubisoft.com", "roblox.com"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_tech_dev",
                name = "Разработка & Технологии (GitHub, Docker, JetBrains)",
                category = "Технологии & Софт",
                itemCount = 890,
                isEnabled = true,
                domains = listOf("github.com", "githubusercontent.com", "docker.com", "jetbrains.com", "microsoft.com", "apple.com", "figma.com"),
                ips = emptyList(),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_infra_dns",
                name = "Инфраструктура & Публичные DNS",
                category = "Инфраструктура & DNS",
                itemCount = 120,
                isEnabled = true,
                domains = listOf("one.one.one.one", "dns.google", "dns.quad9.net", "cloudflare.com"),
                ips = listOf("1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9"),
                isCustomImport = false
            ),
            TachyonList(
                id = "tachyon_ads_block",
                name = "Реклама & Трекеры (Hagezi Pro / Telemetry Block)",
                category = "Блокировка / Защита",
                itemCount = 58000,
                isEnabled = false,
                domains = listOf("doubleclick.net", "googleadservices.com", "applovin.com", "telemetry.microsoft.com"),
                ips = emptyList(),
                isCustomImport = false
            )
        )
        dao.insertAll(defaults.map { TachyonListEntity.fromDomain(it) })
    }
}

