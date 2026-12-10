package com.rgremote.app.ui.controller

import android.content.Context
import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.discovery.DiscoveryService
import com.rgremote.app.discovery.RokuSsdpListener
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.roku.diagnosticDetail
import com.rgremote.app.ui.RGRemoteUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DiscoveryCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val discoveryService: DiscoveryService,
    private val registry: DeviceRegistry,
    private val getState: () -> RGRemoteUiState,
    private val updateState: ((RGRemoteUiState) -> RGRemoteUiState) -> Unit,
    private val showFeedback: (String) -> Unit,
    private val onRokuDiscovered: suspend (RegisteredDevice) -> Unit
) {
    private var googleSearchRequested = false
    private var startupDiscoveryStarted = false
    private var ssdpDedupeJob: Job? = null
    private var scanJob: Job? = null
    private var networkRestart: Job? = null

    private val ssdpListener = RokuSsdpListener(context) { device ->
        if (discoveryService.saveRokuAnnouncement(device)) scheduleDedupe()
    }

    fun startSsdpListener() {
        ssdpListener.start(scope)
    }

    fun stopSsdpListener() {
        ssdpListener.stop()
        ssdpDedupeJob?.cancel()
        ssdpDedupeJob = null
    }

    fun requestDedupe() {
        scheduleDedupe()
    }

    fun cancelScan() {
        networkRestart?.cancel()
        networkRestart = null
        scanJob?.cancel()
    }

    fun stopDiscovery() {
        googleSearchRequested = false
        pauseGoogleDiscovery()
    }

    fun pauseGoogleDiscovery() {
        discoveryService.stopGoogleTvDiscovery()
        updateState { it.copy(googleDiscoveryRunning = false) }
    }

    fun scan() {
        if (scanJob?.isActive == true) return
        scanJob = scope.launch {
            updateState { it.copy(isScanning = true) }
            try {
                val count = discoveryService.scanRoku()
                registry.dedupeStoredDevices()
                showFeedback(if (count == 0) {
                    "No Roku TVs answered the scan. Check that your phone and TV are on the same Wi-Fi."
                } else {
                    "Found $count Roku device(s)"
                })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showFeedback("Roku scan failed: ${error.diagnosticDetail()}")
            } finally {
                updateState { it.copy(isScanning = false) }
            }
            getState().selectedDevice?.takeIf { it.type == DeviceType.ROKU_TV }?.let {
                onRokuDiscovered(it)
            }
        }
    }

    fun resumeGoogleDiscovery() {
        if (googleSearchRequested) startGoogleDiscovery()
    }

    fun startGoogleDiscovery() {
        googleSearchRequested = true
        updateState { it.copy(googleDiscoveryRunning = true) }
        runCatching {
            discoveryService.startGoogleTvDiscovery(
                onError = { error ->
                    googleSearchRequested = false
                    updateState { it.copy(googleDiscoveryRunning = false) }
                    showFeedback(error)
                },
                onWarning = showFeedback,
            )
        }
            .onFailure {
                updateState { state -> state.copy(googleDiscoveryRunning = false) }
                showFeedback("Google TV search failed: ${it.message}")
            }
    }

    fun restartNetworkDiscovery() {
        val interruptedScan = scanJob?.takeUnless { it.isCompleted }
        val resumeScan = interruptedScan != null || networkRestart?.isActive == true
        networkRestart?.cancel()
        interruptedScan?.cancel()
        if (ssdpListener.isRunning) {
            stopSsdpListener()
            startSsdpListener()
        }
        if (getState().googleDiscoveryRunning) startGoogleDiscovery()
        if (resumeScan) {
            networkRestart = scope.launch {
                interruptedScan?.join()
                scan()
            }
        }
    }

    fun onNearbyWifiPermissionResult(granted: Boolean) {
        if (startupDiscoveryStarted) return
        startupDiscoveryStarted = true
        if (!granted) showFeedback("Nearby Wi-Fi permission denied — finding TVs may not work")
        startGoogleDiscovery()
        scan()
    }

    /**
     * Debounced dedupe: cancel any in-flight dedupe and restart a 2-second
     * window.  Used by both SSDP and Google TV NSD discovery paths.
     */
    private fun scheduleDedupe() {
        ssdpDedupeJob?.cancel()
        ssdpDedupeJob = scope.launch {
            delay(SSDP_DEDUPE_DEBOUNCE_MILLIS)
            registry.dedupeStoredDevices()
        }
    }

    companion object {
        private const val SSDP_DEDUPE_DEBOUNCE_MILLIS = 2_000L
    }
}
