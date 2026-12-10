package com.rgremote.app.discovery

import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.roku.RokuEcpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DiscoveryService(
    private val registry: DeviceRegistry,
    private val rokuSsdpDiscovery: RokuSsdpDiscovery,
    private val googleTvNsdDiscovery: GoogleTvNsdDiscovery,
    private val rokuClient: RokuEcpClient
) {
    private val rokuDiscovery = Mutex()
    private val networkGeneration = AtomicLong()

    fun invalidateNetwork() {
        networkGeneration.incrementAndGet()
    }

    suspend fun scanRoku(): Int = rokuDiscovery.withLock {
        val generation = networkGeneration.get()
        rokuSsdpDiscovery.scan().count { saveRoku(it, generation) }
    }

    suspend fun saveRokuAnnouncement(device: RegisteredDevice): Boolean {
        val generation = networkGeneration.get()
        return rokuDiscovery.withLock { saveRoku(device, generation) }
    }

    private suspend fun saveRoku(device: RegisteredDevice, generation: Long): Boolean {
        if (generation != networkGeneration.get()) return false
        val info = try {
            rokuClient.queryDeviceInfo(device)
        } catch (_: IOException) {
            return false
        }
        val serial = info.serialNumber?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (!device.uniqueId.startsWith("manual:") && !device.uniqueId.equals(serial, ignoreCase = true)) return false
        currentCoroutineContext().ensureActive()
        if (generation != networkGeneration.get()) return false
        val identity = canonicalRokuIdentity(serial, device.ipAddress, device.port)
        registry.upsertDiscoveredDevice(
            device.copy(
                id = identity.id,
                friendlyName = info.friendlyName ?: device.friendlyName,
                uniqueId = identity.uniqueId,
                wifiMac = info.wifiMac,
                ethernetMac = info.ethernetMac,
            ),
            verifiedRokuIdentity = true,
        )
        return true
    }

    fun startGoogleTvDiscovery(onError: (String) -> Unit, onWarning: (String) -> Unit) {
        googleTvNsdDiscovery.start(
            onDevice = { device ->
                registry.upsertDiscoveredDevice(device)
                onSaved()
            },
            onError = onError,
            onWarning = onWarning,
        )
    }

    fun stopGoogleTvDiscovery() = googleTvNsdDiscovery.stop()

    fun destroy() = googleTvNsdDiscovery.destroy()

    var onSaved: () -> Unit = {}
}
