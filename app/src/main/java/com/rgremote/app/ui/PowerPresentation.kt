package com.rgremote.app.ui

import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.roku.RokuPowerMode

/** What the power button should do right now, and how it should present. */
internal data class PowerPresentation(
    val command: RemoteCommand,
    /** True when the command wakes/keeps the TV on rather than cutting power. */
    val isWake: Boolean,
    /** True when Roku power mode is unknown and we are guessing. */
    val isUncertain: Boolean,
) {
    fun isEnabled(hasDevice: Boolean, controlsEnabled: Boolean, supportsPowerOff: Boolean): Boolean =
        hasDevice && (isWake || (controlsEnabled && (command != RemoteCommand.PowerOff || supportsPowerOff)))
}

/**
 * Resolves the power action for the selected device.
 *
 * Roku never receives [RemoteCommand.PowerToggle]: `RokuEcpClient` rejects it.
 * When the power mode is unknown the safe fallback is [RemoteCommand.PowerOn]
 * (Wake-over-WLAN + Home). The explicit Wake action in More Controls is
 * also available when Fast TV Start leaves the Roku service reachable.
 *
 * Both standby (`displayoff`/`standby`) AND deep off (`poweroff`) resolve to
 * wake: deep-off includes Fast TV Start TVs whose ECP still answers while the
 * panel is dark, and the previous logic dispatched PowerOff at exactly the TV
 * that most needed waking.
 */
internal fun resolvePowerPresentation(
    ecosystemType: DeviceType,
    rokuPowerMode: String?,
    connectionStatus: ConnectionStatus,
): PowerPresentation {
    val unreachable = connectionStatus == ConnectionStatus.OFFLINE ||
        connectionStatus == ConnectionStatus.CONNECTION_FAILED ||
        connectionStatus == ConnectionStatus.WAKE_UNAVAILABLE
    val shouldWake = RokuPowerMode.displayLabel(rokuPowerMode) == "Standby" ||
            !RokuPowerMode.isLikelyReachable(rokuPowerMode) ||
            unreachable
    return when {
        ecosystemType != DeviceType.ROKU_TV -> PowerPresentation(
            command = RemoteCommand.PowerToggle,
            isWake = false,
            isUncertain = false
        )
        // Unknown Roku power mode: dispatch wake, never PowerToggle.
        rokuPowerMode == null && !unreachable -> PowerPresentation(
            command = RemoteCommand.PowerOn,
            isWake = true,
            isUncertain = true
        )
        shouldWake -> PowerPresentation(
            command = RemoteCommand.PowerOn,
            isWake = true,
            isUncertain = false
        )
        else -> PowerPresentation(
            command = RemoteCommand.PowerOff,
            isWake = false,
            isUncertain = false
        )
    }
}
