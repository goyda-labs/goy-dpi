package com.freeroot.zapret.data.repository

import com.freeroot.zapret.data.model.TgProxyCheckStatus
import com.freeroot.zapret.data.model.TgPublicProxyItem
import com.freeroot.zapret.engine.tg.PublicMtProxy
import com.freeroot.zapret.engine.tg.PublicMtProxyCatalog
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

interface TgPublicProxyRepository {
    suspend fun fetchPublicProxies(): List<TgPublicProxyItem>
    suspend fun checkAllProxies(
        proxies: List<TgPublicProxyItem>,
        onProgress: (current: Int, total: Int, updatedItem: TgPublicProxyItem) -> Unit
    ): List<TgPublicProxyItem>
}

class TgPublicProxyRepositoryImpl : TgPublicProxyRepository {
    override suspend fun fetchPublicProxies(): List<TgPublicProxyItem> =
        PublicMtProxyCatalog.download().mapIndexed { index, proxy ->
            TgPublicProxyItem(
                id = "solispirit-$index",
                server = proxy.server,
                port = proxy.port,
                secret = proxy.secret,
                description = "SoliSpirit / MTProto"
            )
        }

    override suspend fun checkAllProxies(
        proxies: List<TgPublicProxyItem>,
        onProgress: (Int, Int, TgPublicProxyItem) -> Unit
    ): List<TgPublicProxyItem> = coroutineScope {
        val checked = mutableListOf<TgPublicProxyItem>()
        for (batch in proxies.chunked(16)) {
            batch.map { item ->
                async {
                    val latency = PublicMtProxyCatalog.check(PublicMtProxy(item.server, item.port, item.secret))
                    item.copy(
                        pingMs = latency ?: -1,
                        status = if (latency != null) TgProxyCheckStatus.ACTIVE else TgProxyCheckStatus.ERROR,
                        isBest = false
                    )
                }
            }.awaitAll().forEach { item ->
                checked.add(item)
                onProgress(checked.size, proxies.size, item)
            }
        }
        checked
    }
}
