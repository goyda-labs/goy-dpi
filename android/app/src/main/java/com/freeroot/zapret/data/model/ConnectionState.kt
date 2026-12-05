package com.freeroot.zapret.data.model

/**
 * Enum representation of connection states.
 */
enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR
}

/**
 * Sealed class for connection state management.
 */
sealed class ConnectionState(val status: ConnectionStatus) {

    data object Disconnected : ConnectionState(ConnectionStatus.DISCONNECTED)

    data class Connecting(
        val profileName: String = "",
        val progress: Float = 0f
    ) : ConnectionState(ConnectionStatus.CONNECTING)

    data class Connected(
        val profileName: String = "",
        val connectedAtMs: Long = System.currentTimeMillis(),
        val bytesReceived: Long = 0L,
        val bytesSent: Long = 0L
    ) : ConnectionState(ConnectionStatus.CONNECTED)

    data class Disconnecting(
        val profileName: String = ""
    ) : ConnectionState(ConnectionStatus.DISCONNECTING)

    data class Error(
        val message: String,
        val cause: Throwable? = null
    ) : ConnectionState(ConnectionStatus.ERROR)
}
