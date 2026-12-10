package com.rgremote.app.roku

import com.rgremote.app.domain.ActiveApp
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.DpadDirection
import com.rgremote.app.domain.HdmiPort
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.RokuApp
import com.rgremote.app.domain.RokuDeviceInfo
import com.rgremote.app.domain.CommandDeliveryUncertainException
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RokuConnectionCoordinatorTest {
    @Test
    fun sendWithRecovery_onlySendsToTheMatchingSerialAtAReusedAddress() = runBlocking {
        val livingRoom = testDevice().copy(uniqueId = "living-room")
        var contested = false
        val bedroom = livingRoom.copy(id = "roku:bedroom", uniqueId = "bedroom")
        val delivered = mutableListOf<RegisteredDevice>()
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> {
                delivered += device
                return Result.success(Unit)
            }

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                RokuDeviceInfo(friendlyName = "Bedroom", serialNumber = "Bedroom", powerMode = "PowerOn")

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = error("Unexpected probe")
            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = error("Unexpected probe")
        }
        val coordinator = RokuConnectionCoordinator(
            gateway,
            rescan = { 0 },
            lookup = { id -> listOf(livingRoom, bedroom).firstOrNull { it.id == id } },
            hasConflictingEndpoint = { contested },
        )

        assertTrue(coordinator.sendWithRecovery(livingRoom, RemoteCommand.Home).isFailure)
        contested = true
        assertTrue(coordinator.sendWithRecovery(livingRoom, RemoteCommand.Home).isFailure)
        assertTrue(coordinator.sendWithRecovery(bedroom, RemoteCommand.Home).isSuccess)
        assertEquals(listOf(bedroom), delivered)
    }

    @Test
    fun sendWithRecovery_usesTheReplacementIdentityAndSkipsRemovedDevices() = runBlocking {
        val original = testDevice(id = "roku:manual", ipAddress = "192.168.1.10")
        val replacement = testDevice(id = "roku:serial", ipAddress = "192.168.1.30")
        val delivered = mutableListOf<RegisteredDevice>()
        var saved: RegisteredDevice? = replacement
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> {
                delivered += device
                return Result.success(Unit)
            }

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                RokuDeviceInfo(null, device.uniqueId, null)
            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = error("Unexpected probe")
            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = error("Unexpected probe")
        }
        val coordinator = RokuConnectionCoordinator(gateway, rescan = { 0 }, lookup = { saved })

        assertTrue(coordinator.sendWithRecovery(original, RemoteCommand.Home).isSuccess)
        saved = null
        assertTrue(coordinator.sendWithRecovery(original, RemoteCommand.Home).isFailure)
        assertEquals(listOf(replacement), delivered)
    }

    @Test
    fun sendWithRecovery_preWriteTransportFailureRetriesAfterRescan() = runBlocking {
        var sendAttempts = 0
        var scanCalls = 0
        var device = testDevice(ipAddress = "192.168.1.10")
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> {
                sendAttempts++
                return if (sendAttempts <= 3) {
                    Result.failure(SocketTimeoutException("connect timed out"))
                } else {
                    Result.success(Unit)
                }
            }

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                RokuDeviceInfo(null, device.uniqueId, null)

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? =
                throw UnsupportedOperationException()

            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> =
                throw UnsupportedOperationException()
        }
        val coordinator = RokuConnectionCoordinator(
            rokuAdapter = gateway,
            rescan = {
                scanCalls++
                device = device.copy(ipAddress = "192.168.1.11")
                1
            },
            lookup = { _ -> device },
            retryDelaysMillis = listOf(1L, 1L),
        )

        val result = coordinator.sendWithRecovery(
            device,
            RemoteCommand.SetInput(HdmiPort.HDMI2)
        )

        assertTrue(result.isSuccess)
        assertTrue(scanCalls >= 1)
        assertEquals(4, sendAttempts)
    }

    @Test
    fun sendWithRecovery_nonIdempotentCommandSendsExactlyOnce() = runBlocking {
        var sendAttempts = 0
        var scanCalls = 0
        val device = testDevice()
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> {
                sendAttempts++
                return Result.failure(CommandDeliveryUncertainException(IOException("response lost")))
            }

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                RokuDeviceInfo(null, device.uniqueId, null)

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? =
                throw UnsupportedOperationException()

            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> =
                throw UnsupportedOperationException()
        }
        val coordinator = RokuConnectionCoordinator(
            rokuAdapter = gateway,
            rescan = {
                scanCalls++
                1
            },
            lookup = { _ -> device },
            retryDelaysMillis = listOf(1L, 1L),
        )

        val result = coordinator.sendWithRecovery(
            device,
            RemoteCommand.Dpad(DpadDirection.UP)
        )

        assertTrue(result.isFailure)
        assertEquals(1, sendAttempts)
        assertEquals(0, scanCalls)
    }

    @Test
    fun probeDeviceInfo_promotesManualDeviceToSerialIdentity() = runBlocking {
        var rekeyedFrom: String? = null
        var rekeyedTo: RegisteredDevice? = null
        val device = testDevice(id = "roku:manual:192.168.1.50:8060")
            .copy(uniqueId = "manual:192.168.1.50:8060", wifiMac = "02:11:22:33:44:55")
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> =
                Result.failure(UnsupportedOperationException())

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                RokuDeviceInfo(
                    friendlyName = "Living Room",
                    serialNumber = "ABC123",
                    powerMode = "DisplayOff",
                    wifiMac = "02-11-22-33-44-55",
                )

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = null

            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = emptyList()
        }
        val coordinator = RokuConnectionCoordinator(
            rokuAdapter = gateway,
            rescan = { 0 },
            lookup = { _ -> device },
            rekey = { staleDeviceId, replacement ->
                rekeyedFrom = staleDeviceId
                rekeyedTo = replacement
            },
            retryDelaysMillis = listOf(1L),
        )

        val result = coordinator.probeDeviceInfo(device)

        assertTrue(result.isSuccess)
        assertEquals("roku:manual:192.168.1.50:8060", rekeyedFrom)
        assertEquals("roku:abc123", rekeyedTo?.id)
        assertEquals("ABC123", rekeyedTo?.uniqueId)
    }

    @Test
    fun probeDeviceInfo_serialKeyedDeviceIsNotRekeyed() = runBlocking {
        var rekeyInvocations = 0
        val device = testDevice(id = "roku:abc123").copy(uniqueId = "ABC123")
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> =
                Result.failure(UnsupportedOperationException())

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                RokuDeviceInfo(friendlyName = null, serialNumber = "ABC123", powerMode = null)

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = null

            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = emptyList()
        }
        val coordinator = RokuConnectionCoordinator(
            rokuAdapter = gateway,
            rescan = { 0 },
            lookup = { _ -> device },
            rekey = { _, _ -> rekeyInvocations++ },
            retryDelaysMillis = listOf(1L),
        )

        val result = coordinator.probeDeviceInfo(device)

        assertTrue(result.isSuccess)
        assertEquals(0, rekeyInvocations)
    }

    @Test
    fun probeDeviceInfo_skipsRescanWhenNetworkAccessDenied() = runBlocking {
        var scanCalls = 0
        val device = testDevice()
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> =
                Result.failure(UnsupportedOperationException())

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
                throw RokuNetworkAccessException("query/device-info", 403)

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = null

            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = emptyList()
        }
        val coordinator = RokuConnectionCoordinator(
            rokuAdapter = gateway,
            rescan = {
                scanCalls++
                0
            },
            lookup = { _ -> device },
            retryDelaysMillis = listOf(1L),
        )

        val result = coordinator.probeDeviceInfo(device)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is RokuNetworkAccessException)
        assertEquals(0, scanCalls)
    }

    @Test
    fun probeDeviceInfo_retriesBeforeRescan() = runBlocking {
        var probeAttempts = 0
        var scanCalls = 0
        val device = testDevice()
        val gateway = object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> =
                Result.failure(UnsupportedOperationException())

            override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo {
                probeAttempts++
                if (probeAttempts < 2) throw SocketTimeoutException("timeout")
                return RokuDeviceInfo(
                    friendlyName = "Living Room",
                    serialNumber = "test",
                    powerMode = "DisplayOff",
                )
            }

            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = null

            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = emptyList()
        }
        val coordinator = RokuConnectionCoordinator(
            rokuAdapter = gateway,
            rescan = {
                scanCalls++
                0
            },
            lookup = { _ -> device },
            retryDelaysMillis = listOf(1L),
        )

        val result = coordinator.probeDeviceInfo(device)

        assertTrue(result.isSuccess)
        assertEquals("DisplayOff", result.getOrNull()?.powerMode)
        assertEquals(2, probeAttempts)
        assertEquals(0, scanCalls)
    }

    @Test
    fun deviceRemovedAfterPreWriteFailureDoesNotReceiveRetry() = runBlocking {
        val device = testDevice()
        var saved: RegisteredDevice? = device
        var sends = 0
        val coordinator = RokuConnectionCoordinator(
            gateway { _, _ ->
                sends++
                saved = null
                Result.failure(SocketTimeoutException("connect failed"))
            },
            rescan = { error("Removed device should not rescan") },
            lookup = { saved },
            retryDelaysMillis = listOf(0),
        )

        assertTrue(coordinator.sendWithRecovery(device, RemoteCommand.Home).isFailure)
        assertEquals(1, sends)
    }

    @Test
    fun cancellationInRecoveryPropagatesBeforeRetry() = runBlocking {
        val device = testDevice()
        var sends = 0
        val coordinator = RokuConnectionCoordinator(
            gateway { _, _ ->
                sends++
                Result.failure(SocketTimeoutException("connect failed"))
            },
            rescan = { throw CancellationException("Scan cancelled") },
            lookup = { device },
            retryDelaysMillis = listOf(0, 0),
        )

        val error = runCatching { coordinator.sendWithRecovery(device, RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertEquals(3, sends)
    }

    @Test
    fun accessRejectionStopsAfterOneAttempt() = runBlocking {
        val device = testDevice()
        var sends = 0
        val coordinator = RokuConnectionCoordinator(
            gateway { _, _ ->
                sends++
                Result.failure(RokuNetworkAccessException("keypress/Home", 403))
            },
            rescan = { error("Rejected command should not rescan") },
            lookup = { device },
        )

        val result = coordinator.sendWithRecovery(device, RemoteCommand.PowerOn)

        assertTrue(result.exceptionOrNull() is RokuNetworkAccessException)
        assertEquals(1, sends)
    }

    @Test
    fun legacyManualIdentityNeedsMatchingMacBeforeCommandOrPromotion() = runBlocking {
        val device = testDevice().copy(uniqueId = "manual:192.168.1.50:8060", wifiMac = "02:11:22:33:44:55")
        var sends = 0
        val coordinator = RokuConnectionCoordinator(
            gateway { _, _ -> sends++; Result.success(Unit) },
            rescan = { 0 },
            lookup = { device },
        )

        val result = coordinator.sendWithRecovery(device, RemoteCommand.Home)

        assertTrue(result.exceptionOrNull() is RokuIdentityMismatchException)
        assertEquals(0, sends)
    }

    @Test
    fun obsoleteNavigationCannotWriteAfterRecoveryStarts() = runBlocking {
        val device = testDevice()
        var current = true
        var sends = 0
        val coordinator = RokuConnectionCoordinator(
            gateway { _, _ -> sends++; Result.failure(SocketTimeoutException("connect failed")) },
            rescan = { current = false; 1 },
            lookup = { device },
            retryDelaysMillis = listOf(0, 0),
        )

        val result = coordinator.sendWithRecovery(device, RemoteCommand.Dpad(DpadDirection.LEFT)) {
            check(current) { "Gesture ended" }
        }

        assertEquals("Gesture ended", result.exceptionOrNull()?.message)
        assertEquals(3, sends)
    }

    @Test
    fun cancelledWakeCannotFallThroughToHome() = runBlocking {
        val device = testDevice()
        var sends = 0
        val delegate = gateway { _, _ -> sends++; Result.success(Unit) }
        val wake = object : RokuEcpGateway by delegate {
            override suspend fun wake(device: RegisteredDevice, beforeBurst: suspend () -> Unit) {
                beforeBurst()
                throw CancellationException("Wake cancelled")
            }
        }
        val coordinator = RokuConnectionCoordinator(wake, { error("Do not scan") }, { device })

        val failure = runCatching { coordinator.sendWithRecovery(device, RemoteCommand.PowerOn) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals(0, sends)
    }

    @Test
    fun rediscoveryCannotReauthorizeCommandQueuedBeforeRemoval() = runBlocking {
        val device = testDevice()
        var version = 0L
        var sends = 0
        val coordinator = RokuConnectionCoordinator(
            gateway { _, _ -> sends++; Result.failure(SocketTimeoutException("connect lost")) },
            rescan = { version++; 1 },
            lookup = { device },
            retryDelaysMillis = listOf(0, 0),
            removalVersion = { version },
        )

        val failure = coordinator.sendWithRecovery(device, RemoteCommand.Home).exceptionOrNull()

        assertTrue(failure is RokuTargetChangedException)
        assertEquals(3, sends)
    }

    private fun gateway(deliver: suspend (RegisteredDevice, RemoteCommand) -> Result<Unit>): RokuEcpGateway =
        object : RokuEcpGateway {
            override suspend fun send(device: RegisteredDevice, command: RemoteCommand) = deliver(device, command)
            override suspend fun queryDeviceInfo(device: RegisteredDevice) = RokuDeviceInfo(null, device.uniqueId, null)
            override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? = error("Unexpected query")
            override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> = error("Unexpected query")
        }

    private fun testDevice(id: String = "roku:test", ipAddress: String = "192.168.1.50"): RegisteredDevice =
        RegisteredDevice(
            id = id,
            type = DeviceType.ROKU_TV,
            ipAddress = ipAddress,
            port = 8060,
            uniqueId = "test",
            friendlyName = "Test Roku",
            lastSeenMillis = 0L,
            hdmiPortMapping = null,
            isOnline = true,
            consecutiveFailures = 0
        )
}
