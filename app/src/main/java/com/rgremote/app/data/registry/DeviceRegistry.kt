package com.rgremote.app.data.registry

import com.rgremote.app.data.db.DeviceDao
import com.rgremote.app.data.db.DeviceEntity
import com.rgremote.app.data.db.PairingCredentialEntity
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.HdmiPort
import com.rgremote.app.domain.RegisteredDevice
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

class DeviceRegistry(private val dao: DeviceDao) {
    private val removalSequence = AtomicLong()
    private val removalVersions = ConcurrentHashMap<String, Long>()
    private val replacements = MutableStateFlow<Map<String, String>>(emptyMap())
    val replacedDeviceIds = replacements.asStateFlow()
    val devices: Flow<List<RegisteredDevice>> =
        dao.observeDevices().map { rows -> rows.map { it.toDomain() } }

    val pairedDeviceIds: Flow<Set<String>> =
        dao.observePairedDeviceIds().map { ids -> ids.toSet() }

    suspend fun getDevice(id: String): RegisteredDevice? {
        dao.getDevice(id)?.let { return it.toDomain() }
        val resolved = resolveDeviceId(id)
        return if (resolved != id) dao.getDevice(resolved)?.toDomain() else null
    }

    fun resolveDeviceId(id: String): String = resolveReplacement(id, replacements.value)

    suspend fun hasConflictingRokuAtEndpoint(device: RegisteredDevice): Boolean =
        dao.hasConflictingRokuAtEndpoint(device.id, device.ipAddress, device.port, device.uniqueId)

    suspend fun upsertDiscoveredDevice(device: RegisteredDevice, verifiedRokuIdentity: Boolean = false) {
        recordReplacements(dao.upsertAtEndpointReplacingDuplicates(device.toEntity(), verifiedRokuIdentity))
        // dedupeStoredDevices() is intentionally NOT called here.
        // It is an O(n) full-table scan; calling it per upsert causes excessive DB churn
        // during SSDP floods. The ViewModel runs a single debounced dedupe after each
        // scan completes (see RGRemoteViewModel.scanRoku / startForegroundPolling).
    }

    /**
     * Atomically moves [staleDeviceId]'s row onto [replacement]: upserts the replacement
     * (merging into an existing row with the same id), migrates the pairing credential,
     * and deletes the stale row in a single transaction.
     */
    suspend fun rekeyDevice(staleDeviceId: String, replacement: RegisteredDevice): RegisteredDevice {
        if (dao.rekeyDeviceIdentity(staleDeviceId, replacement.toEntity())) {
            recordReplacements(mapOf(staleDeviceId to replacement.id))
        }
        return dao.getDevice(replacement.id)?.toDomain() ?: replacement
    }

    fun removalVersion(deviceId: String): Long = maxOf(
        removalVersions[deviceId] ?: 0,
        removalVersions[resolveDeviceId(deviceId)] ?: 0,
    )

    suspend fun removeDevice(deviceId: String) {
        val version = removalSequence.incrementAndGet()
        removalVersions.merge(deviceId, version, ::maxOf)
        recordReplacements(dao.removeDeviceAndDedupe(deviceId))
    }

    /** Removes duplicate rows (same physical TV, different ids after scan/reinstall); returns how many rows were removed. */
    suspend fun dedupeStoredDevices(): Int =
        dao.deduplicateStoredDevices().also(::recordReplacements).size

    private fun recordReplacements(ids: Map<String, String>) {
        if (ids.isNotEmpty()) replacements.update { it + ids }
    }

    suspend fun setHdmiMapping(deviceId: String, port: HdmiPort?) {
        dao.setHdmiMapping(deviceId, port?.name)
    }

    suspend fun markCommandSuccess(device: RegisteredDevice) {
        dao.updateHealth(device.id, isOnline = true, failures = 0)
    }

    /**
     * Stores wifi/ethernet MACs learned from device-info probes when the row
     * does not have them yet (manual-by-IP devices start without a MAC, which
     * silently disables Wake-on-LAN). Never overwrites known values.
     */
    suspend fun backfillNetworkIdentity(
        deviceId: String,
        wifiMac: String?,
        ethernetMac: String?,
    ) {
        if (wifiMac == null && ethernetMac == null) return
        val row = dao.getDevice(deviceId)?.toDomain() ?: return
        val newWifi = row.wifiMac ?: wifiMac
        val newEth = row.ethernetMac ?: ethernetMac
        if (newWifi != row.wifiMac || newEth != row.ethernetMac) {
            dao.updateNetworkIdentity(deviceId, newWifi, newEth)
        }
    }

    suspend fun markCommandFailure(device: RegisteredDevice) {
        dao.incrementConsecutiveFailures(device.id)
    }

    suspend fun getCredential(deviceId: String): PairingCredentialEntity? =
        dao.getPairingCredential(deviceId)

    suspend fun saveCredential(credential: PairingCredentialEntity, endpoint: RegisteredDevice): Boolean =
        dao.savePairingForSavedDevice(credential, endpoint.ipAddress, endpoint.port)

    suspend fun deleteCredential(deviceId: String) {
        dao.deletePairingCredential(deviceId)
    }
}

internal fun resolveReplacement(id: String, replacements: Map<String, String>): String {
    var current = id
    val visited = mutableSetOf<String>()
    while (visited.add(current)) {
        current = replacements[current] ?: return current
    }
    return id
}

private fun DeviceEntity.toDomain(): RegisteredDevice =
    RegisteredDevice(
        id = id,
        type = DeviceType.valueOf(type),
        ipAddress = ipAddress,
        port = port,
        uniqueId = uniqueId,
        friendlyName = friendlyName,
        lastSeenMillis = lastSeenMillis,
        hdmiPortMapping = HdmiPort.fromName(hdmiPortMapping),
        isOnline = isOnline,
        consecutiveFailures = consecutiveFailures,
        wifiMac = wifiMac,
        ethernetMac = ethernetMac
    )

private fun RegisteredDevice.toEntity(): DeviceEntity =
    DeviceEntity(
        id = id,
        type = type.name,
        ipAddress = ipAddress,
        port = port,
        uniqueId = uniqueId,
        serviceName = null,
        friendlyName = friendlyName,
        lastSeenMillis = lastSeenMillis,
        hdmiPortMapping = hdmiPortMapping?.name,
        isOnline = isOnline,
        consecutiveFailures = consecutiveFailures,
        wifiMac = wifiMac,
        ethernetMac = ethernetMac
    )
