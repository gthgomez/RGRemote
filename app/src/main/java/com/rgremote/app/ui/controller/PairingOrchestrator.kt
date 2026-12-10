package com.rgremote.app.ui.controller

import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.google.GoogleTvPairingManager
import com.rgremote.app.ui.ConnectionStatus
import com.rgremote.app.ui.RGRemoteUiState
import com.rgremote.app.ui.withStatus
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class PairingOrchestrator(
    private val scope: CoroutineScope,
    private val pairingManager: GoogleTvPairingManager,
    private val statusWriter: DeviceStatusWriter,
    private val getState: () -> RGRemoteUiState,
    private val updateState: ((RGRemoteUiState) -> RGRemoteUiState) -> Unit
) {
    fun updatePairingPin(pin: String) {
        updateState { it.copy(pairingPin = pin.take(6).uppercase()) }
    }

    fun startPairing(device: RegisteredDevice) {
        if (getState().isPairing) return
        val isRepairing = getState().pairedDeviceIds.contains(device.id)
        updateState {
            it.copy(
                isPairing = true,
                pairingSessionDeviceId = null,
                pairingPin = "",
                pairingStatusDeviceId = device.id,
                pairingMessage = if (isRepairing) "Re-pairing Google TV" else "Starting Google TV pairing",
            )
        }
        scope.launch {
            try {
                pairingManager.cancelPairing(device.id)
                pairingManager.startPairing(device)
                    .onSuccess {
                        updateState { state ->
                            state.copy(
                                pairingSessionDeviceId = device.id,
                                pairingMessage = PAIRING_WINDOW_OPEN_MESSAGE,
                            )
                        }
                    }
                    .onFailure { error ->
                        updateState { state ->
                            state.copy(
                                pairingSessionDeviceId = null,
                                pairingMessage = "Pairing start failed: ${error.message}"
                            )
                        }
                    }
            } catch (error: CancellationException) {
                updateState { it.copy(pairingSessionDeviceId = null, pairingMessage = null) }
                throw error
            } catch (e: Exception) {
                updateState { state ->
                    state.copy(
                        pairingSessionDeviceId = null,
                        pairingMessage = "Pairing start failed: ${e.message}"
                    )
                }
            } finally {
                updateState { it.copy(isPairing = false) }
            }
        }
    }

    fun finishPairing(device: RegisteredDevice) {
        if (getState().isPairing) return
        if (getState().pairingSessionDeviceId != device.id) return
        scope.launch {
            try {
                val pin = getState().pairingPin
                updateState {
                    it.copy(
                        isPairing = true,
                        pairingMessage = "Completing Google TV pairing",
                    )
                }
                pairingManager.finishPairing(device, pin)
                    .onSuccess {
                        updateState { state ->
                            state.copy(
                                pairingPin = "",
                                pairingSessionDeviceId = null,
                                pairingMessage = "Google TV paired"
                            )
                        }
                        statusWriter.writeForDevice(device.id, withStatus(ConnectionStatus.PAIRED))
                    }
                    .onFailure { error ->
                        val expiredWindow = error.isPairingWindowExpired()
                        updateState { state ->
                            state.copy(
                                pairingSessionDeviceId = null,
                                pairingMessage = if (expiredWindow) PAIRING_WINDOW_EXPIRED_MESSAGE
                                    else "Pairing failed: ${error.message}. Start pairing again for a new code.",
                            )
                        }
                    }
            } catch (error: CancellationException) {
                updateState { it.copy(pairingSessionDeviceId = null, pairingMessage = null) }
                throw error
            } finally {
                updateState { it.copy(isPairing = false) }
            }
        }
    }

    /** Server-side sessions die after ~60s; these shapes mean the window is gone. */
    private fun Throwable.isPairingWindowExpired(): Boolean {
        if (this is SocketTimeoutException) return true
        val description = message?.lowercase().orEmpty()
        return PAIRING_WINDOW_EXPIRED_SHAPES.any { it in description }
    }

    companion object {
        private const val PAIRING_WINDOW_OPEN_MESSAGE =
            "Pairing window open — enter the code on your TV within a minute."
        private const val PAIRING_WINDOW_EXPIRED_MESSAGE =
            "The pairing window expired. Tap Start Pairing and enter the code promptly."
        private val PAIRING_WINDOW_EXPIRED_SHAPES = listOf(
            "start pairing before entering",
            "timed out",
            "timeout",
            "connection reset",
            "socket closed",
            "connection aborted",
            "connection closed",
            "broken pipe",
        )
    }
}
