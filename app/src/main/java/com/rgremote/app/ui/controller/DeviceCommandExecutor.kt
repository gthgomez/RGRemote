package com.rgremote.app.ui.controller

import android.util.Log
import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.domain.CommandDeliveryUncertainException
import com.rgremote.app.domain.TvAccessRejectedException
import com.rgremote.app.domain.UnsupportedTvCommandException
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.DpadDirection
import com.rgremote.app.domain.HdmiPort
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteAdapter
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.roku.RokuConnectionCoordinator
import com.rgremote.app.roku.RokuHttpRejectionException
import com.rgremote.app.roku.RokuNetworkAccessException
import com.rgremote.app.roku.RokuTargetChangedException
import java.util.concurrent.TimeUnit
import com.rgremote.app.roku.displayMessage
import com.rgremote.app.ui.ConnectionStatus
import com.rgremote.app.ui.RokuControlAvailability
import com.rgremote.app.ui.RGRemoteUiState
import com.rgremote.app.ui.withStatus
import com.rgremote.app.ui.CommandFeedbackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DeviceCommandExecutor(
    private val scope: CoroutineScope,
    private val registry: DeviceRegistry,
    private val rokuConnection: RokuConnectionCoordinator,
    private val googleTvAdapter: RemoteAdapter,
    private val statusWriter: DeviceStatusWriter,
    private val getState: () -> RGRemoteUiState,
    private val onCommandSuccess: suspend (RegisteredDevice, RemoteCommand) -> Unit,
    private val feedback: CommandFeedbackController,
) {
    private val commandQueue = Channel<suspend () -> Unit>(8)
    private val dpadGate = DpadSequenceGate()

    init {
        scope.launch {
            for (action in commandQueue) {
                try {
                    action()
                } catch (e: CancellationException) {
                    throw e // Re-throw to respect coroutine cancellation contract
                } catch (e: Exception) {
                    Log.e("DeviceCmdExecutor", "Unhandled exception in command queue consumer", e)
                }
            }
        }
    }

    internal fun enqueueCommand(
        maxAgeMillis: Long = 2_000,
        showWhenExpired: Boolean = true,
        action: suspend () -> Unit,
    ) {
        val queued = System.nanoTime()
        val result = commandQueue.trySend {
            if (System.nanoTime() - queued >= TimeUnit.MILLISECONDS.toNanos(maxAgeMillis)) {
                if (showWhenExpired) feedback.show("The remote was busy and skipped a command. Try again.")
            } else {
                action()
            }
        }
        if (result.isFailure && showWhenExpired) {
            feedback.show("The remote is busy. Try again in a moment.")
        }
    }

    fun send(command: RemoteCommand) {
        val device = getState().selectedDevice ?: return feedback.show("No selected device")
        val targetIsCurrent = targetGuard(device, requireSelection = true)
        val expiresAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        enqueueCommand {
            if (sendTo(device, command, beforeWrite = {
                    targetIsCurrent()
                    if ((command is RemoteCommand.Dpad || command == RemoteCommand.Select) &&
                        System.nanoTime() - expiresAt >= 0
                    ) throw SkippedCommandException()
                }).isSuccess
            ) {
                onCommandSuccess(device, command)
            }
        }
    }

    /** Opens a hold-repeat sequence; returns the token every repeat must carry. */
    fun beginDpadSequence(): Long = dpadGate.beginSequence()

    /**
     * Ends the active hold-repeat sequence: bumps the generation so dpad
     * commands already queued but not yet executed are dropped on dequeue.
     */
    fun cancelQueuedDpads(): Long = dpadGate.cancelActiveSequence()

    /** Gated repeat dispatch for the halo ring; stale repeats are skipped. */
    fun sendDpad(direction: DpadDirection, generation: Long) {
        val device = getState().selectedDevice ?: return feedback.show("No selected device")
        val targetIsCurrent = targetGuard(device, requireSelection = true, reportSkip = false)
        val expiresAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(350)
        enqueueCommand(maxAgeMillis = 350, showWhenExpired = false) {
            if (!dpadGate.isValid(generation)) return@enqueueCommand
            val command = RemoteCommand.Dpad(direction)
            if (sendTo(device, command, beforeWrite = {
                    targetIsCurrent()
                    if (!dpadGate.isValid(generation) || System.nanoTime() - expiresAt >= 0) {
                        throw SkippedCommandException(showFeedback = false)
                    }
                }).isSuccess
            ) {
                onCommandSuccess(device, command)
            }
        }
    }

    internal fun targetGuard(
        device: RegisteredDevice,
        requireSelection: Boolean = false,
        reportSkip: Boolean = true,
    ): () -> Unit {
        val version = registry.removalVersion(device.id)
        return {
            if (registry.removalVersion(device.id) != version) throw SkippedCommandException(reportSkip)
            if (requireSelection) {
                val selected = getState().selectedDeviceId
                if (selected == null || registry.resolveDeviceId(selected) != registry.resolveDeviceId(device.id)) {
                    throw SkippedCommandException(reportSkip)
                }
            }
        }
    }

    /**
     * Sends a batch (e.g. typed characters) as ONE queued action so long text
     * never overflows the fixed-capacity command queue and keeps its ordering.
     */
    fun sendSequence(commands: List<RemoteCommand>) {
        if (commands.isEmpty()) return
        val device = getState().selectedDevice ?: return feedback.show("No selected device")
        val targetIsCurrent = targetGuard(device, requireSelection = true)
        enqueueCommand {
            for (command in commands) {
                if (sendTo(device, command, beforeWrite = targetIsCurrent).isFailure) break
                onCommandSuccess(device, command)
            }
        }
    }

    fun switchTvInput(port: HdmiPort) {
        val state = getState()
        val selected = state.selectedDevice ?: return feedback.show("No selected device")
        val roku = selected.takeIf { it.type == DeviceType.ROKU_TV }
            ?: state.rokuDevice ?: return feedback.show("Add a Roku TV first")
        val targetIsCurrent = targetGuard(roku)
        enqueueCommand {
            if (sendTo(roku, RemoteCommand.SetInput(port), beforeWrite = targetIsCurrent).isSuccess) {
                delay(500)
                onCommandSuccess(roku, RemoteCommand.SetInput(port))
            }
        }
    }

    suspend fun sendTo(
        requestedDevice: RegisteredDevice,
        command: RemoteCommand,
        showFeedback: Boolean = true,
        beforeWrite: suspend () -> Unit = {},
    ): Result<Unit> {
        val device = registry.getDevice(requestedDevice.id) ?: run {
            if (showFeedback) feedback.show("${requestedDevice.friendlyName} is no longer saved")
            return Result.failure(IllegalStateException("The target TV is no longer saved"))
        }
        val controls = getState().rokuControlsByDeviceId[device.id] ?: RokuControlAvailability()
        if (device.type == DeviceType.ROKU_TV && !controls.supports(command)) {
            if (showFeedback) {
                feedback.show("${command.label()} is not supported by ${device.friendlyName}")
            }
            return Result.failure(UnsupportedOperationException("Roku device does not support ${command.label()}"))
        }
        val result = when (device.type) {
            DeviceType.ROKU_TV -> rokuConnection.sendWithRecovery(device, command, beforeWrite)
            DeviceType.GOOGLE_TV -> googleTvAdapter.sendChecked(device, command, beforeWrite)
        }
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        return result
            .onSuccess {
                registry.markCommandSuccess(device)
                statusWriter.writeForDevice(device.id, withStatus(ConnectionStatus.ONLINE))
                if (showFeedback && !command.isHighFrequency()) {
                    feedback.show("Sent ${command.label()} to ${device.friendlyName}")
                }
            }
            .onFailure { error ->
                if (error is SkippedCommandException) {
                    if (showFeedback && error.showFeedback) feedback.show("The command was skipped because the TV changed or the remote was busy. Try again.")
                    return@onFailure
                }
                val message = error.displayMessage()
                val affectsReachability = when (error) {
                    is CommandDeliveryUncertainException, is RokuNetworkAccessException, is RokuHttpRejectionException,
                    is TvAccessRejectedException, is UnsupportedTvCommandException,
                    is RokuTargetChangedException -> false
                    else -> true
                }
                if (affectsReachability) registry.markCommandFailure(device)
                statusWriter.writeForDevice(device.id) { state ->
                    state.copy(
                        connectionStatus = if (affectsReachability) ConnectionStatus.CONNECTION_FAILED else state.connectionStatus,
                        diagnosticMessage = message,
                    )
                }
                if (showFeedback) feedback.show(device.friendlyName + ": " + message)
            }
    }

    /** Commands fired repeatedly during normal use; per-press success feedback would spam. */
    private fun RemoteCommand.isHighFrequency(): Boolean =
        when (this) {
            is RemoteCommand.Dpad, is RemoteCommand.Volume -> true
            RemoteCommand.Select, RemoteCommand.Home, RemoteCommand.Back, RemoteCommand.PlayPause -> true
            is RemoteCommand.Character, RemoteCommand.KeyboardEnter, RemoteCommand.KeyboardBackspace -> true
            RemoteCommand.Rewind, RemoteCommand.FastForward -> true
            else -> false
        }

    private fun RemoteCommand.label(): String =
        when (this) {
            is RemoteCommand.Dpad -> direction.name.lowercase()
            RemoteCommand.Select -> "select"
            RemoteCommand.Home -> "home"
            RemoteCommand.Back -> "back"
            RemoteCommand.PlayPause -> "play"
            RemoteCommand.Rewind -> "rewind"
            RemoteCommand.FastForward -> "fast forward"
            is RemoteCommand.Character -> "character"
            RemoteCommand.KeyboardEnter -> "enter"
            RemoteCommand.KeyboardBackspace -> "backspace"
            is RemoteCommand.Volume -> command.name.lowercase()
            RemoteCommand.PowerOn -> "wake"
            RemoteCommand.PowerOff -> "power off"
            RemoteCommand.PowerToggle -> "power"
            is RemoteCommand.LaunchApp -> "launch"
            is RemoteCommand.SetInput -> port.displayName
        }

}

private class SkippedCommandException(val showFeedback: Boolean = true) : IllegalStateException()
