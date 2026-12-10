package com.rgremote.app.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rgremote.app.R
import com.rgremote.app.data.apps.AppPinStore
import com.rgremote.app.data.preferences.RemoteUiPreferences
import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.data.registry.resolveReplacement
import com.rgremote.app.domain.canonicalDevicesPerType
import com.rgremote.app.discovery.DiscoveryService
import com.rgremote.app.domain.ActiveApp
import com.rgremote.app.domain.AppLaunchTarget
import com.rgremote.app.domain.AppTargetSource
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.DpadDirection
import com.rgremote.app.domain.HdmiPort
import com.rgremote.app.google.googleTvKeyCode
import com.rgremote.app.domain.ManualDeviceEndpoint
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteAdapter
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.RokuApp
import com.rgremote.app.domain.VolumeCommand
import com.rgremote.app.google.GoogleTvPairingManager
import com.rgremote.app.roku.RokuEcpClient
import com.rgremote.app.roku.RokuConnectionCoordinator
import com.rgremote.app.roku.displayMessage
import com.rgremote.app.roku.rokuLitKey
import com.rgremote.app.ui.controller.DeviceCommandExecutor
import com.rgremote.app.ui.controller.DeviceStatusWriter
import com.rgremote.app.ui.controller.DiscoveryCoordinator
import com.rgremote.app.ui.controller.PairingOrchestrator
import com.rgremote.app.ui.controller.RokuStatusPoller
import com.rgremote.app.ui.theme.ThemeMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class RemoteTab {
    REMOTE,
    APPS,
    SETTINGS
}

enum class ConnectionStatus(val label: String) {
    ONLINE("Online"),
    OFFLINE("Offline"),
    CHECKING("Checking"),
    PAIRED("Paired"),
    NOT_PAIRED("Not paired"),
    CONNECTION_FAILED("Connection failed"),
    WAKE_UNAVAILABLE("Wake unavailable")
}

data class RokuControlAvailability(
    val supportsPowerOff: Boolean? = null,
    val supportsVolume: Boolean? = null,
    val supportsInputSwitching: Boolean? = null,
) {
    fun supports(command: RemoteCommand): Boolean =
        when (command) {
            RemoteCommand.PowerOff -> supportsPowerOff != false
            is RemoteCommand.Volume -> supportsVolume != false
            is RemoteCommand.SetInput -> supportsInputSwitching != false
            else -> true
        }
}

data class RGRemoteUiState(
    val devices: List<RegisteredDevice> = emptyList(),
    val pairedDeviceIds: Set<String> = emptySet(),
    val rokuDevices: List<RegisteredDevice> = emptyList(),
    val googleDevices: List<RegisteredDevice> = emptyList(),
    val pinnedApps: List<AppLaunchTarget> = emptyList(),
    val selectedDeviceId: String? = null,
    val activeApp: ActiveApp? = null,
    val selectedTab: RemoteTab = RemoteTab.REMOTE,
    val rokuApps: List<RokuApp> = emptyList(),
    val isScanning: Boolean = false,
    val isLoadingApps: Boolean = false,
    val isProbingManualDevice: Boolean = false,
    val manualProbeMessage: String? = null,
    val isPairing: Boolean = false,
    val pairingSessionDeviceId: String? = null,
    val pairingPin: String = "",
    val pairingStatusDeviceId: String? = null,
    val pairingMessage: String? = null,
    val launchTarget: String = "",
    val connectionStatus: ConnectionStatus = ConnectionStatus.CHECKING,
    val diagnosticMessage: String? = null,
    val userFeedback: String? = null,
    val showFeedback: Boolean = false,
    val googleDiscoveryRunning: Boolean = false,
    val rokuControlsByDeviceId: Map<String, RokuControlAvailability> = emptyMap(),
    val rokuPowerModeByDeviceId: Map<String, String> = emptyMap(),
    val showConnectionGuide: Boolean = true,
    val showUtilitiesDock: Boolean = true,
    val startupScreen: RemoteTab? = null,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val setupIncomplete: Boolean = true,
) {
    val inferredHdmiPort: HdmiPort?
        get() = activeApp?.inferredHdmiPort

    val inputHintText: String?
        get() = inferredHdmiPort?.let { port -> "Likely input: ${port.displayName} (hint)" }
    val selectedDevice: RegisteredDevice? =
        devices.firstOrNull { it.id == selectedDeviceId }

    val rokuDevice: RegisteredDevice? =
        devices.firstOrNull { it.type == DeviceType.ROKU_TV }

    val googleTvDevice: RegisteredDevice? =
        devices.firstOrNull { it.type == DeviceType.GOOGLE_TV }

    val isGoogleTvPaired: Boolean =
        googleTvDevice?.id?.let { pairedDeviceIds.contains(it) } == true

    val selectedRokuControls: RokuControlAvailability
        get() {
            val device = if (selectedDevice?.type == DeviceType.ROKU_TV) selectedDevice else rokuDevice
            return device?.id?.let { rokuControlsByDeviceId[it] } ?: RokuControlAvailability()
        }

    val selectedRokuPowerMode: String?
        get() {
            val device = if (selectedDevice?.type == DeviceType.ROKU_TV) selectedDevice else rokuDevice
            return device?.id?.let { rokuPowerModeByDeviceId[it] }
        }
}

class RGRemoteViewModel(
    private val context: Context,
    private val registry: DeviceRegistry,
    private val discoveryService: DiscoveryService,
    private val rokuAdapter: RokuEcpClient,
    private val googleTvAdapter: RemoteAdapter,
    private val pairingManager: GoogleTvPairingManager,
    private val appPinStore: AppPinStore,
    private val uiPreferences: RemoteUiPreferences,
) : ViewModel() {
    private val localState = MutableStateFlow(RGRemoteUiState())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var selectedTabRestored = false
    private var rokuChannelsJob: Job? = null
    private var rokuChannelsRequest = 0

    private val rokuConnection = RokuConnectionCoordinator(discoveryService, registry, rokuAdapter)

    private val feedback = CommandFeedbackController(
        scope = viewModelScope,
        updateState = { action -> localState.update(action) }
    )

    // Extracted Domain Controllers
    private val statusWriter = DeviceStatusWriter(
        getState = { uiState.value },
        resolveDeviceId = registry::resolveDeviceId,
        updateState = { action -> localState.update(action) }
    )

    private val commandExecutor = DeviceCommandExecutor(
        scope = viewModelScope,
        registry = registry,
        rokuConnection = rokuConnection,
        googleTvAdapter = googleTvAdapter,
        statusWriter = statusWriter,
        getState = { uiState.value },
        onCommandSuccess = { device, command -> handleCommandSuccess(device, command) },
        feedback = feedback,
    )

    private val pairingOrchestrator = PairingOrchestrator(
        scope = viewModelScope,
        pairingManager = pairingManager,
        statusWriter = statusWriter,
        getState = { uiState.value },
        updateState = { action -> localState.update(action) }
    )

    private val discoveryCoordinator = DiscoveryCoordinator(
        context = context,
        scope = viewModelScope,
        discoveryService = discoveryService,
        registry = registry,
        getState = { uiState.value },
        updateState = { action -> localState.update(action) },
        showFeedback = { message -> feedback.show(message) },
        onRokuDiscovered = { rokuStatusPoller.refreshRokuStatus(it) }
    )

    private val rokuStatusPoller = RokuStatusPoller(
        scope = viewModelScope,
        registry = registry,
        rokuConnection = rokuConnection,
        statusWriter = statusWriter,
        getState = { uiState.value },
        updateState = { action -> localState.update(action) }
    )

    val uiState: StateFlow<RGRemoteUiState> =
        combine(
            combine(
                registry.devices,
                registry.pairedDeviceIds,
                appPinStore.pinnedApps,
                registry.replacedDeviceIds,
                ::DeviceSnapshot,
            ),
            combine(
                uiPreferences.showConnectionGuide,
                uiPreferences.showUtilitiesDock,
                uiPreferences.startupTab,
                uiPreferences.themeMode,
                localState,
            ) { showGuide, showUtilities, startupTab, themeMode, state ->
                UiSnapshot(showGuide, showUtilities, startupTab, themeMode, state)
            },
        ) { deviceSnapshot, uiSnapshot ->
            val (devices, pairedIds, pins, replacements) = deviceSnapshot
            val (showGuide, showUtilities, startupTab, themeMode, state) = uiSnapshot
            val canonical = devices.canonicalDevicesPerType()
            val requestedId = state.selectedDeviceId ?: uiPreferences.selectedDeviceId
            val selected = resolveSelectedDeviceId(requestedId, canonical, replacements)
            val selectedGoogle = canonical.any { it.id == selected && it.type == DeviceType.GOOGLE_TV }
            val selectedStatus = if (selectedGoogle && state.connectionStatus == ConnectionStatus.CHECKING) {
                if (selected in pairedIds) ConnectionStatus.PAIRED else ConnectionStatus.NOT_PAIRED
            } else {
                state.connectionStatus
            }
            val restoredTab = if (selectedTabRestored) state.selectedTab else {
                selectedTabRestored = true
                uiPreferences.selectedTab ?: RemoteTab.REMOTE
            }
            state.copy(
                devices = canonical,
                pairedDeviceIds = pairedIds,
                rokuDevices = canonical.filter { it.type == DeviceType.ROKU_TV },
                googleDevices = canonical.filter { it.type == DeviceType.GOOGLE_TV },
                pinnedApps = pins,
                selectedDeviceId = selected,
                connectionStatus = selectedStatus,
                selectedTab = restoredTab,
                setupIncomplete = canonical.isEmpty() ||
                    canonical.any { it.type == DeviceType.GOOGLE_TV && it.id !in pairedIds },
                showConnectionGuide = showGuide,
                showUtilitiesDock = showUtilities,
                startupScreen = startupTab,
                themeMode = themeMode,
            )
        }
        .onEach { state ->
            if (localState.value.selectedDeviceId == null && uiPreferences.selectedDeviceId == null) {
                state.selectedDeviceId?.let(uiPreferences::setSelectedDeviceId)
            }
        }
        .onStart {
            startForegroundPolling()
        }
        .onCompletion {
            stopForegroundPolling()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RGRemoteUiState())

    init {
        viewModelScope.launch { registry.dedupeStoredDevices() }
        viewModelScope.launch {
            registry.replacedDeviceIds.collect { replacements ->
                val requested = localState.value.selectedDeviceId ?: uiPreferences.selectedDeviceId
                    ?: return@collect
                val resolved = resolveReplacement(requested, replacements)
                if (resolved != requested) {
                    uiPreferences.setSelectedDeviceId(resolved)
                    localState.update { it.copy(selectedDeviceId = resolved) }
                }
            }
        }
        discoveryService.onSaved = discoveryCoordinator::requestDedupe

        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                googleTvAdapter.invalidateSession()
                rokuConnection.invalidateEndpointEvidence()
                discoveryService.invalidateNetwork()
                viewModelScope.launch { discoveryCoordinator.restartNetworkDiscovery() }
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                googleTvAdapter.invalidateSession()
                rokuConnection.invalidateEndpointEvidence()
                discoveryService.invalidateNetwork()
                viewModelScope.launch { discoveryCoordinator.restartNetworkDiscovery() }
            }
        }
        connectivityManager.registerDefaultNetworkCallback(callback)
        networkCallback = callback
    }

    private fun handleCommandSuccess(device: RegisteredDevice, command: RemoteCommand) {
        if (!command.changesDeviceState()) return
        if (device.type == DeviceType.ROKU_TV) {
            viewModelScope.launch { rokuStatusPoller.refreshRokuStatus(device) }
        } else {
            refreshStatus()
        }
    }

    private fun RemoteCommand.changesDeviceState(): Boolean =
        when (this) {
            is RemoteCommand.Dpad,
            RemoteCommand.Select,
            RemoteCommand.Home,
            RemoteCommand.Back,
            RemoteCommand.PlayPause,
            RemoteCommand.Rewind,
            RemoteCommand.FastForward,
            is RemoteCommand.Character,
            RemoteCommand.KeyboardEnter,
            RemoteCommand.KeyboardBackspace,
            is RemoteCommand.Volume -> false
            RemoteCommand.PowerOn,
            RemoteCommand.PowerOff,
            RemoteCommand.PowerToggle,
            is RemoteCommand.LaunchApp,
            is RemoteCommand.SetInput -> true
        }

    fun setShowConnectionGuide(show: Boolean) {
        uiPreferences.setShowConnectionGuide(show)
        if (!show) {
            feedback.show("Connection guide hidden. Re-enable in Settings.")
        }
    }

    fun setShowUtilitiesDock(show: Boolean) {
        uiPreferences.setShowUtilitiesDock(show)
        feedback.show(if (show) "Show utilities on Remote" else "Hide utilities on Remote")
    }

    fun setThemeMode(mode: ThemeMode) {
        uiPreferences.setThemeMode(mode)
    }

    fun setStartupScreen(tab: RemoteTab?) {
        uiPreferences.setStartupTab(tab)
        feedback.show(
            if (tab == null) {
                "App will open on the last screen you used"
            } else {
                "App will always open on the ${tab.name.lowercase()} screen"
            }
        )
    }

    fun removeSavedDevice(deviceId: String) {
        viewModelScope.launch {
            registry.removeDevice(deviceId)
            googleTvAdapter.invalidateSession(deviceId)
            pairingManager.cancelPairing(deviceId)
            val selectedId = localState.value.selectedDeviceId ?: uiPreferences.selectedDeviceId
            if (selectedId != deviceId) return@launch feedback.show("Removed saved device")
            uiPreferences.setSelectedDeviceId(null)
            localState.update { state ->
                state.copy(selectedDeviceId = null, connectionStatus = ConnectionStatus.CHECKING, diagnosticMessage = null)
            }
            feedback.show("Removed saved device")
        }
    }

    fun dedupeSavedDevices() {
        viewModelScope.launch {
            val merged = registry.dedupeStoredDevices()
            feedback.show(context.resources.getQuantityString(R.plurals.dedupe_merged, merged, merged))
        }
    }

    fun stopDiscovery() {
        discoveryCoordinator.stopDiscovery()
    }

    private fun startForegroundPolling() {
        discoveryCoordinator.startSsdpListener()
        discoveryCoordinator.resumeGoogleDiscovery()
        rokuStatusPoller.startPolling()
    }

    private fun stopForegroundPolling() {
        discoveryCoordinator.stopSsdpListener()
        discoveryCoordinator.cancelScan()
        discoveryCoordinator.pauseGoogleDiscovery()
        rokuStatusPoller.stopPolling()
    }

    override fun onCleared() {
        super.onCleared()
        rokuAdapter.shutdown()
        googleTvAdapter.shutdown()
        pairingManager.shutdown()
        stopDiscovery()
        stopForegroundPolling()
        discoveryService.destroy()
        networkCallback?.let { callback ->
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager.unregisterNetworkCallback(callback)
        }
    }

    fun selectDevice(deviceId: String) {
        localState.update { it.copy(
            selectedDeviceId = deviceId,
            connectionStatus = ConnectionStatus.CHECKING,
            rokuApps = emptyList(),
            activeApp = null,
            diagnosticMessage = null,
            userFeedback = null,
            showFeedback = false,
            launchTarget = "",
        ) }
        feedback.cancel()
        uiPreferences.setSelectedDeviceId(deviceId)
        refreshStatusForDevice(deviceId)
        refreshCurrentTabIfNeeded(deviceId)
    }

    fun clearUserFeedback() {
        feedback.show(null)
    }

    fun selectGoogleDevice(deviceId: String) {
        val exists = uiState.value.devices.any { it.id == deviceId && it.type == DeviceType.GOOGLE_TV }
        if (!exists) {
            feedback.show("Google TV device not found")
            return
        }
        localState.update { it.copy(
            selectedDeviceId = deviceId,
            rokuApps = emptyList(),
            activeApp = null,
            diagnosticMessage = null,
            userFeedback = null,
            showFeedback = false,
            launchTarget = "",
            connectionStatus = ConnectionStatus.CHECKING,
        ) }
        feedback.cancel()
        uiPreferences.setSelectedDeviceId(deviceId)
        refreshStatus()
    }

    fun selectTab(tab: RemoteTab) {
        uiPreferences.setSelectedTab(tab)
        localState.update { it.copy(selectedTab = tab) }
        if ((tab == RemoteTab.APPS) && (uiState.value.selectedDevice?.type == DeviceType.ROKU_TV) && uiState.value.rokuApps.isEmpty()) {
            refreshRokuChannels()
        }
    }

    fun scan() {
        discoveryCoordinator.scan()
    }

    fun startGoogleDiscovery() {
        discoveryCoordinator.startGoogleDiscovery()
    }

    fun onNearbyWifiPermissionResult(granted: Boolean) {
        discoveryCoordinator.onNearbyWifiPermissionResult(granted)
    }

    fun updatePairingPin(pin: String) {
        pairingOrchestrator.updatePairingPin(pin)
    }

    fun updateLaunchTarget(target: String) {
        localState.update { it.copy(launchTarget = target) }
    }

    fun refreshRokuChannels() {
        val roku = uiState.value.selectedDevice?.takeIf { it.type == DeviceType.ROKU_TV }
            ?: return feedback.show("Select a Roku TV first")
        refreshRokuChannelsFor(roku)
    }

    private fun refreshRokuChannelsFor(roku: RegisteredDevice) {
        val request = ++rokuChannelsRequest
        rokuChannelsJob?.cancel()
        rokuChannelsJob = viewModelScope.launch {
            localState.update { it.copy(isLoadingApps = true) }
            try {
                rokuConnection.queryApps(roku).onSuccess { apps ->
                    registry.markCommandSuccess(roku)
                    if (request != rokuChannelsRequest) return@onSuccess
                    statusWriter.writeForDevice(roku.id) {
                        it.copy(
                            rokuApps = apps.sortedBy { app -> app.name.lowercase() },
                            connectionStatus = ConnectionStatus.ONLINE,
                            diagnosticMessage = "Found ${apps.size} Roku channel(s)",
                        )
                    }
                }.onFailure { error ->
                    registry.markCommandFailure(roku)
                    if (request != rokuChannelsRequest) return@onFailure
                    statusWriter.writeForDevice(roku.id) {
                        it.copy(
                            connectionStatus = ConnectionStatus.CONNECTION_FAILED,
                            diagnosticMessage = "Roku channel refresh failed: ${error.displayMessage()}",
                        )
                    }
                }
            } finally {
                if (request == rokuChannelsRequest) localState.update { it.copy(isLoadingApps = false) }
            }
        }
    }

    fun pinRokuChannel(app: RokuApp) {
        appPinStore.upsert(
            AppLaunchTarget(
                id = AppPinStore.targetId(DeviceType.ROKU_TV, app.id),
                deviceType = DeviceType.ROKU_TV,
                displayName = app.name,
                launchValue = app.id,
                source = AppTargetSource.DISCOVERED,
            ),
        )
        feedback.show("Pinned ${app.name}")
    }

    fun saveGoogleTvApp(displayName: String, launchValue: String) {
        val name = displayName.trim()
        val value = launchValue.trim()
        if (name.isBlank() || value.isBlank()) {
            feedback.show("Enter an app name and package or deep link")
            return
        }
        appPinStore.upsert(
            AppLaunchTarget(
                id = AppPinStore.targetId(DeviceType.GOOGLE_TV, value),
                deviceType = DeviceType.GOOGLE_TV,
                displayName = name,
                launchValue = value,
                source = AppTargetSource.CUSTOM,
            ),
        )
        feedback.show("Saved $name")
    }

    fun removePinnedApp(target: AppLaunchTarget) {
        appPinStore.remove(target.id)
        feedback.show("Removed ${target.displayName}")
    }

    fun resetAppPins() {
        appPinStore.resetDefaults()
        feedback.show("Reset app buttons")
    }

    fun launchPinnedApp(target: AppLaunchTarget) {
        val device = uiState.value.selectedDevice
        if (device?.type != target.deviceType) {
            feedback.show("Select ${target.deviceType.displayName()} first")
            return
        }
        send(RemoteCommand.LaunchApp(target.launchValue))
    }

    fun startPairing(device: RegisteredDevice) {
        pairingOrchestrator.startPairing(device)
    }

    fun finishPairing(device: RegisteredDevice) {
        pairingOrchestrator.finishPairing(device)
    }

    fun setHdmiMapping(device: RegisteredDevice, port: HdmiPort?) {
        viewModelScope.launch {
            registry.setHdmiMapping(device.id, port)
            feedback.show("Saved ${device.friendlyName} mapping")
        }
    }

    fun switchTvInput(port: HdmiPort) {
        commandExecutor.switchTvInput(port)
    }

    fun send(command: RemoteCommand) {
        commandExecutor.send(command)
    }

    fun sendDpad(direction: DpadDirection) {
        send(RemoteCommand.Dpad(direction))
    }

    /** Opens a halo hold-repeat sequence; returns the token for [sendDpad] repeats. */
    fun beginDpadSequence(): Long = commandExecutor.beginDpadSequence()

    /** Ends a halo hold-repeat sequence, dropping queued but unexecuted repeats. */
    fun cancelDpadSequence() {
        commandExecutor.cancelQueuedDpads()
    }

    /** Generation-gated repeat dispatch from the halo ring. */
    fun sendDpad(direction: DpadDirection, generation: Long) {
        commandExecutor.sendDpad(direction, generation)
    }

    fun sendVolume(command: VolumeCommand) {
        send(RemoteCommand.Volume(command))
    }

    /** Types [text] into the TV as one ordered batch, skipping characters the ecosystem's protocol can't express. */
    fun sendText(text: String) {
        if (text.isEmpty()) return
        val device = uiState.value.selectedDevice ?: return
        val typable = text.filter { char ->
            when (device.type) {
                DeviceType.GOOGLE_TV -> char.googleTvKeyCode() != null
                DeviceType.ROKU_TV -> rokuLitKey(char) != null
            }
        }
        if (typable.length < text.length) {
            feedback.show(context.getString(R.string.text_skipped))
        }
        commandExecutor.sendSequence(typable.map { RemoteCommand.Character(it) })
    }

    fun sendKeyboardEnter() {
        send(RemoteCommand.KeyboardEnter)
    }

    fun sendKeyboardBackspace() {
        send(RemoteCommand.KeyboardBackspace)
    }

    fun launchTypedTarget() {
        val target = uiState.value.launchTarget.trim()
        if (target.isBlank()) return feedback.show("Enter an app id, package, or deep link")
        send(RemoteCommand.LaunchApp(target))
    }

    fun refreshStatus() {
        refreshStatusForDevice(uiState.value.selectedDeviceId)
    }

    private fun refreshStatusForDevice(deviceId: String?) {
        val selected = uiState.value.devices.firstOrNull { it.id == deviceId } ?: return
        if (selected.type == DeviceType.ROKU_TV) {
            viewModelScope.launch { rokuStatusPoller.refreshRokuStatus(selected) }
        } else {
            refreshGoogleTvStatus(selected)
        }
    }

    /**
     * Resolves by registry instead of probing: RemoteAdapter has no read-only probe
     * (its only network call, send(), drives the TV), so CHECKING must never be left
     * pending here. A credential without its server certificate pin can never open a
     * session and counts as unpaired. Real command outcomes (CONNECTION_FAILED via
     * DeviceCommandExecutor.sendTo) correct this afterwards.
     */
    private fun refreshGoogleTvStatus(device: RegisteredDevice) {
        viewModelScope.launch {
            val paired = registry.getCredential(device.id)?.serverCertificateSha256?.isNotBlank() == true
            statusWriter.writeForDevice(device.id) { state ->
                state.copy(
                    connectionStatus = if (paired) ConnectionStatus.PAIRED else ConnectionStatus.NOT_PAIRED,
                    diagnosticMessage = if (paired) null else GOOGLE_TV_NOT_PAIRED_MESSAGE,
                )
            }
        }
    }

    /**
     * If the user is viewing a tab whose content depends on the selected device
     * (e.g., APPS tab showing Roku channels), kick off a refresh so stale data
     * from the previous device isn't displayed.
     */
    private fun refreshCurrentTabIfNeeded(deviceId: String) {
        val state = uiState.value
        val device = state.devices.firstOrNull { it.id == deviceId } ?: return
        when (state.selectedTab) {
            RemoteTab.APPS -> {
                if (device.type == DeviceType.ROKU_TV && state.rokuApps.isEmpty()) {
                    refreshRokuChannelsFor(device)
                }
            }
            else -> { /* REMOTE and SETTINGS tabs don't need per-device refresh on switch */ }
        }
    }

    fun watchGoogleTv() {
        val state = uiState.value
        val roku = state.rokuDevice ?: return feedback.show("Add a Roku TV first")
        val google = state.googleTvDevice ?: return feedback.show("Add a Google TV first")
        val port = google.hdmiPortMapping ?: return feedback.show("Map the Google TV HDMI port first")
        val rokuTarget = commandExecutor.targetGuard(roku)
        val googleTarget = commandExecutor.targetGuard(google)
        commandExecutor.enqueueCommand {
            if (commandExecutor.sendTo(roku, RemoteCommand.SetInput(port), beforeWrite = rokuTarget).isFailure) return@enqueueCommand
            delay(800)
            if (commandExecutor.sendTo(google, RemoteCommand.Home, beforeWrite = googleTarget).isFailure) return@enqueueCommand
            localState.update { it.copy(selectedDeviceId = google.id) }
            feedback.show("Sent input and Home commands. Google TV remote selected.")
        }
    }

    fun watchRoku() {
        val roku = uiState.value.rokuDevice ?: return feedback.show("Add a Roku TV first")
        val rokuTarget = commandExecutor.targetGuard(roku)
        commandExecutor.enqueueCommand {
            if (commandExecutor.sendTo(roku, RemoteCommand.Home, beforeWrite = rokuTarget).isFailure) return@enqueueCommand
            localState.update { it.copy(selectedDeviceId = roku.id) }
            feedback.show("Sent Home. Roku remote selected.")
        }
    }

    fun addManualDevice(type: DeviceType, rawAddress: String, displayName: String) {
        val defaultPort = if (type == DeviceType.ROKU_TV) ROKU_ECP_PORT else GOOGLE_TV_REMOTE_PORT
        val endpoint = runCatching { ManualDeviceEndpoint.parse(rawAddress, defaultPort) }
            .getOrElse { error ->
                localState.update(withStatus(ConnectionStatus.CONNECTION_FAILED))
                feedback.show(error.message ?: "Invalid address")
                return
            }
        viewModelScope.launch {
            when (type) {
                DeviceType.ROKU_TV -> addManualRoku(endpoint, displayName)
                DeviceType.GOOGLE_TV -> addManualGoogleTv(endpoint, displayName)
            }
        }
    }

    private suspend fun addManualRoku(endpoint: ManualDeviceEndpoint, displayName: String) {
        val probeDevice = manualDevice(DeviceType.ROKU_TV, endpoint, displayName, uniqueId = "manual:${endpoint.host}:${endpoint.port}")
        localState.update {
            it.copy(isProbingManualDevice = true, manualProbeMessage = "Checking ${endpoint.host}...")
        }
        try {
            rokuConnection.probeDeviceInfo(probeDevice, saved = false)
                .onSuccess { info ->
                    val uniqueId = info.serialNumber?.takeIf { it.isNotBlank() } ?: run {
                        localState.update(withStatus(ConnectionStatus.CONNECTION_FAILED))
                        localState.update(withDiagnostic("The Roku did not provide a serial number. Scan to find the TV."))
                        return@onSuccess
                    }
                    val device = probeDevice.copy(
                        id = "roku:${uniqueId.lowercase()}",
                        uniqueId = uniqueId,
                        friendlyName = displayName.trim().ifBlank {
                            info.friendlyName ?: "Roku TV ${endpoint.host}"
                        },
                        isOnline = true,
                        consecutiveFailures = 0,
                        wifiMac = info.wifiMac,
                        ethernetMac = info.ethernetMac
                    )
                    registry.upsertDiscoveredDevice(device, verifiedRokuIdentity = true)
                    if (registry.getDevice(device.id)?.id != device.id) {
                        feedback.show("This address is already saved. Select that Roku from Saved TVs.")
                        return@onSuccess
                    }
                    discoveryCoordinator.requestDedupe()
                    uiPreferences.setSelectedDeviceId(device.id)
                    localState.update {
                        it.copy(
                            selectedDeviceId = device.id,
                            connectionStatus = ConnectionStatus.ONLINE,
                            diagnosticMessage = "Roku ECP connected",
                        )
                    }
                    viewModelScope.launch { rokuStatusPoller.refreshRokuStatus(device) }
                }
                .onFailure { error ->
                    localState.update(withStatus(ConnectionStatus.CONNECTION_FAILED))
                    localState.update(withDiagnostic("Manual Roku check failed: ${error.displayMessage()}"))
                }
        } finally {
            localState.update { it.copy(isProbingManualDevice = false, manualProbeMessage = null) }
        }
    }

    private suspend fun addManualGoogleTv(endpoint: ManualDeviceEndpoint, displayName: String) {
        val device = manualDevice(
            type = DeviceType.GOOGLE_TV,
            endpoint = endpoint,
            displayName = displayName,
            uniqueId = "manual:${endpoint.host}:${endpoint.port}"
        ).copy(
            id = "googletv:manual:${endpoint.host}:${endpoint.port}".lowercase(),
            friendlyName = displayName.trim().ifBlank { "Google TV ${endpoint.host}" }
        )
        registry.upsertDiscoveredDevice(device)
        discoveryCoordinator.requestDedupe()
        uiPreferences.setSelectedDeviceId(device.id)
        localState.update {
            it.copy(
                selectedDeviceId = device.id,
                connectionStatus = ConnectionStatus.NOT_PAIRED,
                diagnosticMessage = "Added Google TV manually; pairing will verify the remote service",
            )
        }
    }

    private fun manualDevice(
        type: DeviceType,
        endpoint: ManualDeviceEndpoint,
        displayName: String,
        uniqueId: String
    ): RegisteredDevice =
        RegisteredDevice(
            id = "${type.name.lowercase()}:$uniqueId",
            type = type,
            ipAddress = endpoint.host,
            port = endpoint.port,
            uniqueId = uniqueId,
            friendlyName = displayName.trim().ifBlank {
                if (type == DeviceType.ROKU_TV) "Roku TV ${endpoint.host}" else "Google TV ${endpoint.host}"
            },
            lastSeenMillis = System.currentTimeMillis(),
            hdmiPortMapping = null,
            isOnline = true,
            consecutiveFailures = 0
        )


    private fun DeviceType.displayName(): String =
        when (this) {
            DeviceType.ROKU_TV -> "Roku"
            DeviceType.GOOGLE_TV -> "Google TV"
        }

    companion object {
        private const val ROKU_ECP_PORT = 8060
        private const val GOOGLE_TV_REMOTE_PORT = 6466
        private const val GOOGLE_TV_NOT_PAIRED_MESSAGE = "Google TV is not paired. Start pairing to connect."
    }
}

internal fun resolveSelectedDeviceId(
    requestedId: String?,
    devices: List<RegisteredDevice>,
    replacements: Map<String, String>,
): String? {
    if (requestedId == null) return devices.firstOrNull()?.id
    if (devices.any { it.id == requestedId }) return requestedId
    val replacement = resolveReplacement(requestedId, replacements)
    return replacement.takeIf { id -> devices.any { it.id == id } }
}

private data class DeviceSnapshot(
    val devices: List<RegisteredDevice>,
    val pairedIds: Set<String>,
    val pins: List<AppLaunchTarget>,
    val replacements: Map<String, String>,
)

/** Snapshot of the UI-preference flows combined with the local UI state. */
private data class UiSnapshot(
    val showGuide: Boolean,
    val showUtilities: Boolean,
    val startupTab: RemoteTab?,
    val themeMode: ThemeMode,
    val state: RGRemoteUiState,
)
