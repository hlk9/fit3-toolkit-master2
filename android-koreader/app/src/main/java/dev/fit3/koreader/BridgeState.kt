package dev.fit3.koreader

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UiBridgeState(
    val serviceRunning: Boolean = false,
    val bleStatus: String = "Chưa kết nối",
    val bleConnected: Boolean = false,
    val rxCount: Int = 0,
    val frameCount: Int = 0,
    val matchedCount: Int = 0,
    val lastRxHex: String = "—",
    val rawLogEnabled: Boolean = false,
    val lastCommand: String = "—",
    val lastHttpResult: String = "—",
    val okCount: Int = 0,
    val failCount: Int = 0,
    val discoveredHost: String? = null,
    val logs: List<String> = emptyList(),
)

object BridgeState {
    private const val MAX_LOGS = 80
    private val _state = MutableStateFlow(UiBridgeState())
    val state: StateFlow<UiBridgeState> = _state.asStateFlow()

    private val timeFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    private fun stamp(): String = (timeFormatter.get() ?: SimpleDateFormat("HH:mm:ss", Locale.getDefault())).format(Date())

    fun hasUiObservers(): Boolean = _state.subscriptionCount.value > 0

    fun log(msg: String) {
        val line = "${stamp()}  $msg"
        _state.update { s ->
            val next = (listOf(line) + s.logs).take(MAX_LOGS)
            s.copy(logs = next)
        }
    }

    fun setServiceRunning(running: Boolean) {
        _state.update { it.copy(serviceRunning = running) }
    }

    fun setBleStatus(status: String, connected: Boolean) {
        _state.update { it.copy(bleStatus = status, bleConnected = connected) }
    }

    fun setRawLogEnabled(enabled: Boolean) {
        _state.update { it.copy(rawLogEnabled = enabled) }
    }

    fun recordRx(hex: String) {
        _state.update { it.copy(rxCount = it.rxCount + 1, lastRxHex = hex) }
    }

    fun recordFrame() {
        _state.update { it.copy(frameCount = it.frameCount + 1) }
    }

    fun recordCommand(cmd: String) {
        _state.update { it.copy(lastCommand = cmd, matchedCount = it.matchedCount + 1) }
    }

    fun recordHttp(res: KoReaderClient.Response) {
        _state.update { s ->
            s.copy(
                lastHttpResult = res.message,
                okCount = if (res.ok) s.okCount + 1 else s.okCount,
                failCount = if (res.ok) s.failCount else s.failCount + 1,
            )
        }
    }

    fun setDiscoveredHost(host: String) {
        _state.update { it.copy(discoveredHost = host) }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }
}
