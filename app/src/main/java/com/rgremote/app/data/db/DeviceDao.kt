package com.rgremote.app.data.db

import com.rgremote.app.network.matchesSavedMac

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface DeviceDao {
    @Query("SELECT * FROM devices ORDER BY type, friendlyName")
    fun observeDevices(): Flow<List<DeviceEntity>>

    @Query("SELECT * FROM devices WHERE id = :id LIMIT 1")
    suspend fun getDevice(id: String): DeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDevice(device: DeviceEntity)

    @Query("UPDATE devices SET hdmiPortMapping = :hdmiPort WHERE id = :deviceId")
    suspend fun setHdmiMapping(deviceId: String, hdmiPort: String?)

    @Query(
        "UPDATE devices SET isOnline = :isOnline, consecutiveFailures = :failures " +
            "WHERE id = :deviceId"
    )
    suspend fun updateHealth(deviceId: String, isOnline: Boolean, failures: Int)

    @Query(
        "UPDATE devices SET wifiMac = :wifiMac, ethernetMac = :ethernetMac " +
            "WHERE id = :deviceId"
    )
    suspend fun updateNetworkIdentity(deviceId: String, wifiMac: String?, ethernetMac: String?)

    @Query(
        "UPDATE devices " +
            "SET isOnline = CASE WHEN consecutiveFailures + 1 < 3 THEN 1 ELSE 0 END, " +
            "    consecutiveFailures = consecutiveFailures + 1 " +
            "WHERE id = :deviceId"
    )
    suspend fun incrementConsecutiveFailures(deviceId: String)

    @Query("SELECT * FROM pairing_credentials WHERE deviceId = :deviceId LIMIT 1")
    suspend fun getPairingCredential(deviceId: String): PairingCredentialEntity?

    @Query("SELECT deviceId FROM pairing_credentials WHERE LENGTH(TRIM(serverCertificateSha256)) > 0")
    fun observePairedDeviceIds(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPairingCredential(credential: PairingCredentialEntity)

    @Transaction
    suspend fun savePairingForSavedDevice(
        credential: PairingCredentialEntity,
        ipAddress: String,
        port: Int,
    ): Boolean {
        val device = getDevice(credential.deviceId) ?: return false
        if (device.type != "GOOGLE_TV" || device.ipAddress != ipAddress || device.port != port) return false
        upsertPairingCredential(credential)
        return true
    }

    @Query("DELETE FROM pairing_credentials WHERE deviceId = :deviceId")
    suspend fun deletePairingCredential(deviceId: String)

    @Query("SELECT * FROM devices")
    suspend fun listDevices(): List<DeviceEntity>

    @Query(
        "SELECT * FROM devices WHERE id != :keepId AND type = :type " +
            "AND ipAddress = :ipAddress AND port = :port"
    )
    suspend fun devicesAtEndpointExcept(
        keepId: String,
        type: String,
        ipAddress: String,
        port: Int
    ): List<DeviceEntity>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM devices WHERE id != :id AND type = 'ROKU_TV' " +
            "AND ipAddress = :host AND port = :port AND uniqueId NOT LIKE 'manual:%' " +
            "AND uniqueId != :uniqueId COLLATE NOCASE)"
    )
    suspend fun hasConflictingRokuAtEndpoint(id: String, host: String, port: Int, uniqueId: String): Boolean

    @Query("DELETE FROM devices WHERE id = :deviceId")
    suspend fun deleteDevice(deviceId: String)

    @Transaction
    suspend fun upsertAtEndpointReplacingDuplicates(
        device: DeviceEntity,
        verifiedRokuIdentity: Boolean,
    ): Map<String, String> {
        val atEndpoint = devicesAtEndpointExcept(
            keepId = device.id,
            type = device.type,
            ipAddress = device.ipAddress,
            port = device.port
        )
        // An announcement without an identity must not replace a serial-keyed Roku.
        if (device.type == "ROKU_TV" && device.isManual &&
            atEndpoint.any { !it.isManual } && getDevice(device.id) == null
        ) return emptyMap()

        val previous = getDevice(device.id)
        if (previous != null && previous.lastSeenMillis > device.lastSeenMillis) return emptyMap()
        val promoted = if (verifiedRokuIdentity) {
            atEndpoint.filter { old -> canPromoteRokuAtEndpoint(old, device) }
        } else {
            emptyList()
        }
        val merged = (listOfNotNull(previous) + promoted).fold(device) { incoming, saved ->
            mergeDiscoveryRow(incoming, saved)
        }
        upsertDevice(merged)
        promoted.forEach { deleteDevice(it.id) }
        return promoted.associate { it.id to device.id }
    }

    @Transaction
    suspend fun removeDeviceAndDedupe(deviceId: String): Map<String, String> {
        deletePairingCredential(deviceId)
        deleteDevice(deviceId)
        return deduplicateStoredDevices()
    }

    @Transaction
    suspend fun rekeyDeviceIdentity(staleDeviceId: String, replacement: DeviceEntity): Boolean {
        val stale = getDevice(staleDeviceId) ?: return false
        if (!canPromoteRokuAtEndpoint(stale, replacement)) return false
        val updated = mergeDiscoveryRow(replacement, stale)
        val existing = getDevice(replacement.id)
        val merged = if (existing == null) {
            updated
        } else {
            val newestEndpoint = if (updated.lastSeenMillis >= existing.lastSeenMillis) updated else existing
            existing.copy(
                ipAddress = newestEndpoint.ipAddress,
                port = newestEndpoint.port,
                hdmiPortMapping = existing.hdmiPortMapping ?: updated.hdmiPortMapping,
                friendlyName = longest(existing.friendlyName, updated.friendlyName),
                lastSeenMillis = maxOf(existing.lastSeenMillis, updated.lastSeenMillis),
                wifiMac = existing.wifiMac ?: updated.wifiMac,
                ethernetMac = existing.ethernetMac ?: updated.ethernetMac
            )
        }
        upsertDevice(merged)
        deleteDevice(staleDeviceId)
        return true
    }

    /** Removes duplicate rows and reports the surviving identity for each removed row. */
    @Transaction
    suspend fun deduplicateStoredDevices(): Map<String, String> {
        val rows = listDevices()
        val replacements = mutableMapOf<String, String>()
        // Group by physical device identity: real serial number if available, otherwise fallback to IP
        val groups = rows.groupBy { row ->
            val identity = if (row.uniqueId.startsWith("manual:")) {
                "ip:${row.ipAddress}:${row.port}"
            } else {
                "serial:${row.uniqueId.lowercase()}"
            }
            "${row.type}:$identity"
        }

        groups.forEach { (_, groupRows) ->
            if (groupRows.isEmpty()) return@forEach

            // Pick the best representative to keep (prefer real serial over manual entry)
            val canonical = groupRows.maxWithOrNull(DEVICE_ROW_COMPARATOR) ?: return@forEach

            val duplicates = groupRows.filterNot { it.id == canonical.id }
            if (duplicates.isEmpty()) return@forEach

            val merged = duplicates.fold(canonical) { acc, duplicate ->
                acc.copy(
                    hdmiPortMapping = acc.hdmiPortMapping ?: duplicate.hdmiPortMapping,
                    friendlyName = longest(acc.friendlyName, duplicate.friendlyName),
                    lastSeenMillis = maxOf(acc.lastSeenMillis, duplicate.lastSeenMillis),
                    wifiMac = acc.wifiMac ?: duplicate.wifiMac,
                    ethernetMac = acc.ethernetMac ?: duplicate.ethernetMac
                )
            }
            upsertDevice(merged)

            duplicates.forEach { stale ->
                migratePairingCredential(stale.id, merged.id)
                deletePairingCredential(stale.id)
                deleteDevice(stale.id)
                replacements[stale.id] = merged.id
            }
        }
        return replacements
    }

    suspend fun migratePairingCredential(fromDeviceId: String, toDeviceId: String) {
        if (fromDeviceId == toDeviceId) return
        val credential = getPairingCredential(fromDeviceId) ?: return
        if (getPairingCredential(toDeviceId) != null) return
        upsertPairingCredential(credential.copy(deviceId = toDeviceId))
    }

    private fun longest(left: String, right: String): String =
        if (left.length >= right.length) left else right
}

private val DeviceEntity.isManual: Boolean get() = uniqueId.startsWith("manual:")

internal fun canPromoteRokuAtEndpoint(stale: DeviceEntity, replacement: DeviceEntity): Boolean {
    if (stale.id == replacement.id || stale.type != "ROKU_TV" || replacement.type != stale.type ||
        !stale.isManual || replacement.isManual ||
        stale.ipAddress != replacement.ipAddress || stale.port != replacement.port
    ) return false

    return matchesSavedMac(stale.wifiMac, stale.ethernetMac, replacement.wifiMac, replacement.ethernetMac)
}

internal fun mergeDiscoveryRow(incoming: DeviceEntity, saved: DeviceEntity): DeviceEntity =
    incoming.copy(
        friendlyName = if (incoming.friendlyName == "Roku TV ${incoming.ipAddress}" ||
            incoming.friendlyName == "Google TV ${incoming.ipAddress}"
        ) {
            saved.friendlyName
        } else {
            incoming.friendlyName
        },
        hdmiPortMapping = incoming.hdmiPortMapping ?: saved.hdmiPortMapping,
        wifiMac = incoming.wifiMac ?: saved.wifiMac,
        ethernetMac = incoming.ethernetMac ?: saved.ethernetMac,
    )

private val DEVICE_ROW_COMPARATOR: Comparator<DeviceEntity> =
    compareBy<DeviceEntity> { !it.uniqueId.startsWith("manual:") }
        .thenBy { it.isOnline }
        .thenBy { it.consecutiveFailures == 0 }
        .thenBy { it.lastSeenMillis }
        .thenBy { it.hdmiPortMapping != null }
