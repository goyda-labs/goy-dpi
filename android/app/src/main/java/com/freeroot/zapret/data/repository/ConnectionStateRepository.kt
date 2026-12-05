package com.freeroot.zapret.data.repository

import com.freeroot.zapret.data.model.ConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface ConnectionStateRepository {
    val state: StateFlow<ConnectionState>
    fun updateState(newState: ConnectionState)
}

class ConnectionStateRepositoryImpl : ConnectionStateRepository {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    override fun updateState(newState: ConnectionState) {
        _state.value = newState
    }

    companion object {
        @Volatile
        private var instance: ConnectionStateRepositoryImpl? = null

        fun getInstance(): ConnectionStateRepositoryImpl {
            return instance ?: synchronized(this) {
                instance ?: ConnectionStateRepositoryImpl().also { instance = it }
            }
        }
    }
}
