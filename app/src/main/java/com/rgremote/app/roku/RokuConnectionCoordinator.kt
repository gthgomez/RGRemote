package com.rgremote.app.roku

import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.discovery.DiscoveryService
import com.rgremote.app.discovery.canonicalRokuIdentity
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.RokuApp
import com.rgremote.app.domain.RokuDeviceInfo
import com.rgremote.app.network.matchesSavedMac
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay

class RokuConnectionCoordinator(
    private val rokuAdapter: RokuEcpGateway,
    private val rescan: suspend () -> Int,
    private val lookup: suspend (String) -> RegisteredDevice?,
    private val rekey: suspend (staleDeviceId: String, replacement: RegisteredDevice) -> Unit =
        { _, _ -> },
    private val retryDelaysMillis: List<Long> = DEFAULT_RETRY_DELAYS,
    private val hasConflictingEndpoint: suspend (RegisteredDevice) -> Boolean = { false },
    private val removalVersion: (String) -> Long = { 0 },
) {
    constructor(
        discoveryService: DiscoveryService,
        registry: DeviceRegistry,
        rokuAdapter: RokuEcpClient,
    ) : this(
        rokuAdapter = rokuAdapter,
        rescan = { discoveryService.scanRoku() },
        lookup = { id -> registry.getDevice(id) },
        rekey = { staleDeviceId, replacement ->
            registry.rekeyDevice(staleDeviceId, replacement)
        },
        hasConflictingEndpoint = registry::hasConflictingRokuAtEndpoint,
        removalVersion = registry::removalVersion,
    )

    private val networkGeneration = AtomicLong()
    private val identities = ConcurrentHashMap<String, IdentityObservation>()

    fun invalidateEndpointEvidence() {
        networkGeneration.incrementAndGet()
        identities.clear()
    }

    suspend fun resolveDevice(device: RegisteredDevice): RegisteredDevice =
        lookup(device.id) ?: device

    suspend fun probeDeviceInfo(device: RegisteredDevice, saved: Boolean = true): Result<RokuDeviceInfo> {
        if (!saved) return retryEcp(DEFAULT_PROBE_ATTEMPTS) { rokuAdapter.queryDeviceInfo(device) }
        return queryWithRecovery(device.id) { target ->
            val observedAt = System.currentTimeMillis()
            val info = observeIdentity(target)
            promoteToSerialIdentity(target.copy(lastSeenMillis = observedAt), info)
            info
        }
    }

    suspend fun queryActiveApp(device: RegisteredDevice) =
        retryEcp(DEFAULT_PROBE_ATTEMPTS) {
            val target = requireSaved(device.id)
            verifyEndpoint(target)
            rokuAdapter.queryActiveApp(target)
        }

    suspend fun queryApps(device: RegisteredDevice): Result<List<RokuApp>> =
        queryWithRecovery(device.id) { target ->
            verifyEndpoint(target)
            rokuAdapter.queryApps(target)
        }

    suspend fun sendWithRecovery(
        device: RegisteredDevice,
        command: RemoteCommand,
        beforeWrite: suspend () -> Unit = {},
    ): Result<Unit> =
        capture {
            val admittedVersion = removalVersion(device.id)
            val guard: suspend () -> Unit = {
                if (removalVersion(device.id) != admittedVersion) {
                    throw RokuTargetChangedException("The target TV was removed. Send a new command if it was added again.")
                }
                beforeWrite()
            }
            guard()
            val generation = networkGeneration.get()
            if (command == RemoteCommand.PowerOn) {
                val target = requireSaved(device.id)
                try {
                    rokuAdapter.wake(target) {
                        guard()
                        checkNetwork(generation)
                        requireCurrent(device.id, target)
                    }
                } catch (error: SocketException) {
                    // A TV in Fast TV Start may still accept a verified Home request.
                }
            }
            val first = retryEcp(DEFAULT_SEND_ATTEMPTS) { sendOnce(device.id, command, generation, guard) }
            val error = first.exceptionOrNull() ?: return@capture
            if (error !is RokuIdentityMismatchException && !error.isTransportFailure()) throw error

            guard()
            scanWhileSaved(device.id, generation)
            retryEcp(RECOVERY_SEND_ATTEMPTS) { sendOnce(device.id, command, generation, guard) }.getOrThrow()
        }

    private suspend fun sendOnce(
        id: String, command: RemoteCommand, generation: Long, beforeWrite: suspend () -> Unit,
    ) {
        beforeWrite()
        checkNetwork(generation)
        val target = requireSaved(id)
        verifyEndpoint(target)
        try {
            rokuAdapter.sendChecked(target, command) {
                requireCurrent(id, target)
                checkNetwork(generation)
                beforeWrite()
                currentCoroutineContext().ensureActive()
            }.getOrThrow()
        } catch (error: Exception) {
            identities.remove(target.id)
            throw error
        }
    }

    private suspend fun <T> queryWithRecovery(
        id: String,
        query: suspend (RegisteredDevice) -> T,
    ): Result<T> = capture {
        val generation = networkGeneration.get()
        val initial = retryEcp(DEFAULT_PROBE_ATTEMPTS) { query(requireSaved(id)) }
        val error = initial.exceptionOrNull() ?: return@capture initial.getOrThrow()
        if (error !is RokuIdentityMismatchException && !error.isTransportFailure()) throw error
        scanWhileSaved(id, generation)
        retryEcp(RECOVERY_PROBE_ATTEMPTS) { query(requireSaved(id)) }.getOrThrow()
    }

    private suspend fun scanWhileSaved(id: String, generation: Long) {
        requireSaved(id)
        checkNetwork(generation)
        try {
            rescan()
        } catch (error: IOException) {
            if (!error.isTransportFailure()) throw error
        }
        requireSaved(id)
        checkNetwork(generation)
    }

    private suspend fun requireSaved(id: String): RegisteredDevice =
        lookup(id) ?: throw RokuTargetChangedException("The target TV is no longer saved.")

    private suspend fun requireCurrent(id: String, expected: RegisteredDevice) {
        if (!requireSaved(id).sameEndpointAndIdentity(expected)) {
            throw RokuTargetChangedException("The Roku address changed. Try the command again.")
        }
    }

    private fun checkNetwork(generation: Long) {
        if (generation != networkGeneration.get()) throw RokuTargetChangedException("The network changed. Try again.")
    }

    private suspend fun verifyEndpoint(target: RegisteredDevice) {
        val cached = identities[target.id]
        val contested = hasConflictingEndpoint(target)
        if (!contested && cached != null && cached.device.sameEndpointAndIdentity(target) &&
            cached.generation == networkGeneration.get() &&
            System.nanoTime() - cached.verifiedAt < IDENTITY_MAX_AGE_NANOS
        ) return
        observeIdentity(target, contested)
    }

    private suspend fun observeIdentity(
        device: RegisteredDevice,
        knownContested: Boolean? = null,
    ): RokuDeviceInfo {
        val contested = knownContested ?: hasConflictingEndpoint(device)
        val network = networkGeneration.get()
        val info = try {
            rokuAdapter.queryDeviceInfo(device)
        } catch (error: Exception) {
            identities.remove(device.id)
            throw error
        }
        checkNetwork(network)
        val serial = info.serialNumber?.trim()?.takeIf { it.isNotEmpty() }
        val manual = device.uniqueId.startsWith("manual:")
        val matches = if (manual) {
            !contested && matchesSavedMac(device.wifiMac, device.ethernetMac, info.wifiMac, info.ethernetMac)
        } else {
            device.uniqueId.equals(serial, ignoreCase = true)
        }
        if (serial == null || !matches) {
            identities.remove(device.id)
            throw RokuIdentityMismatchException("Could not verify this address belongs to " + device.friendlyName + ". Rescan for your TV.")
        }
        requireCurrent(device.id, device)
        if (!manual) {
            identities[device.id] = IdentityObservation(device, network, System.nanoTime())
        }
        return info
    }

    /**
     * Manual-keyed devices are persisted under their canonical serial identity as soon as
     * an identity probe reveals the serial number, so later DHCP changes recover by serial.
     */
    private suspend fun promoteToSerialIdentity(source: RegisteredDevice, info: RokuDeviceInfo) {
        if (!source.uniqueId.startsWith("manual:")) return
        val serial = info.serialNumber?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val identity = canonicalRokuIdentity(
            serialNumber = serial,
            ipAddress = source.ipAddress,
            port = source.port,
        )
        if (identity.id == source.id) return
        rekey(source.id, source.copy(
            id = identity.id,
            uniqueId = identity.uniqueId,
            wifiMac = info.wifiMac,
            ethernetMac = info.ethernetMac,
        ))
    }

    private suspend fun <T> retryEcp(maxAttempts: Int, block: suspend () -> T): Result<T> {
        repeat(maxAttempts) { attempt ->
            val result = capture { block() }
            val error = result.exceptionOrNull()
            if (error == null || !error.isTransportFailure() || attempt == maxAttempts - 1) return result
            delay(retryDelaysMillis.getOrElse(attempt) { 500L })
        }
        error("At least one ECP attempt is required")
    }

    private suspend fun <T> capture(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }

    private data class IdentityObservation(val device: RegisteredDevice, val generation: Long, val verifiedAt: Long)

    companion object {
        private val IDENTITY_MAX_AGE_NANOS = TimeUnit.SECONDS.toNanos(10)
        private val DEFAULT_RETRY_DELAYS = listOf(200L, 500L)
        private const val DEFAULT_PROBE_ATTEMPTS = 3
        private const val DEFAULT_SEND_ATTEMPTS = 3
        private const val RECOVERY_PROBE_ATTEMPTS = 2
        private const val RECOVERY_SEND_ATTEMPTS = 2
    }
}

internal class RokuIdentityMismatchException(message: String) : IOException(message)
internal class RokuTargetChangedException(message: String) : IOException(message)

private fun Throwable.isTransportFailure(): Boolean =
    this is SocketException || this is SocketTimeoutException || this is EOFException

private fun RegisteredDevice.sameEndpointAndIdentity(other: RegisteredDevice): Boolean =
    id == other.id && ipAddress == other.ipAddress && port == other.port &&
        uniqueId.equals(other.uniqueId, ignoreCase = true)
