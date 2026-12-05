package com.freeroot.zapret.ui.viewmodel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.TgProxyCheckStatus
import com.freeroot.zapret.data.model.TgPublicProxyItem
import com.freeroot.zapret.data.repository.TgPublicProxyRepository
import com.freeroot.zapret.data.repository.TgPublicProxyRepositoryImpl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class TgMtprotoProxiesViewModel(
    private val repository: TgPublicProxyRepository = TgPublicProxyRepositoryImpl()
) : ViewModel() {

    private val _proxiesState = MutableStateFlow<TestState<List<TgPublicProxyItem>>>(TestState.Idle)
    val proxiesState: StateFlow<TestState<List<TgPublicProxyItem>>> = _proxiesState.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _checkProgress = MutableStateFlow(Pair(0, 0))
    val checkProgress: StateFlow<Pair<Int, Int>> = _checkProgress.asStateFlow()

    private val _bestProxy = MutableStateFlow<TgPublicProxyItem?>(null)
    val bestProxy: StateFlow<TgPublicProxyItem?> = _bestProxy.asStateFlow()

    fun loadProxies() = updateCatalog(reload = true, check = false)

    fun refreshProxies() = updateCatalog(reload = true, check = true)

    fun autoPickBest() = updateCatalog(reload = false, check = true)

    private fun updateCatalog(reload: Boolean, check: Boolean) {
        if (_isChecking.value || _proxiesState.value is TestState.Loading) return
        val previous = (_proxiesState.value as? TestState.Success)?.data.orEmpty()
        _isChecking.value = check
        _checkProgress.value = 0 to 0
        if (reload || previous.isEmpty()) _proxiesState.value = TestState.Loading
        viewModelScope.launch {
            try {
                val catalog = if (reload || previous.isEmpty()) repository.fetchPublicProxies() else previous
                _bestProxy.value = null
                if (!check) {
                    _proxiesState.value = TestState.Success(catalog)
                    return@launch
                }
                val rows = catalog.associate { item ->
                    item.id to item.copy(status = TgProxyCheckStatus.CHECKING, pingMs = -1, isBest = false)
                }.toMutableMap()
                _proxiesState.value = TestState.Success(rows.values.toList())
                val checked = repository.checkAllProxies(catalog) { count, total, item ->
                    rows[item.id] = item
                    _checkProgress.value = count to total
                    if (count % 16 == 0 || count == total) {
                        _proxiesState.value = TestState.Success(rows.values.toList())
                    }
                }
                val best = checked.filter { it.status == TgProxyCheckStatus.ACTIVE }
                    .minByOrNull { it.pingMs }?.copy(isBest = true)
                _bestProxy.value = best
                _proxiesState.value = TestState.Success(checked.map { if (best != null && it.id == best.id) best else it }
                    .sortedWith(compareBy({ !it.isBest }, { it.status != TgProxyCheckStatus.ACTIVE }, { it.pingMs })))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _bestProxy.value = null
                _proxiesState.value = TestState.Error(e.message ?: "Не удалось обновить MTProto")
            } finally {
                _isChecking.value = false
            }
        }
    }

    fun openInTelegram(context: Context, proxy: TgPublicProxyItem) {
        val uriString = proxy.tgUri
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriString))
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            val fallbackWeb = "https://t.me/proxy?server=${proxy.server}&port=${proxy.port}&secret=${proxy.secret}"
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackWeb)))
            } catch (_: Exception) {
                Toast.makeText(context, "Приложение Telegram не найдено на устройстве", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun copyProxyLink(context: Context, proxy: TgPublicProxyItem) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Telegram Proxy", proxy.tgUri)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(context, "Ссылка на прокси скопирована", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(context, "Не удалось скопировать ссылку", Toast.LENGTH_SHORT).show()
        }
    }
}
