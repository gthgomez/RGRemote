package com.rgremote.app.ui

import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.ui.controller.DeviceStatusWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceSelectionTest {
    private val bedroom = roku("bedroom", "192.168.1.10")
    private val livingRoom = roku("living-room", "192.168.1.20")
    private val devices = listOf(bedroom, livingRoom)

    @Test
    fun identityReplacementKeepsTheSelectedTv() {
        val replacements = mapOf("manual" to "provisional", "provisional" to livingRoom.id)
        assertEquals(livingRoom.id, resolveSelectedDeviceId("manual", devices, replacements))
    }

    @Test
    fun missingSelectionDoesNotFallBackToAnotherTv() {
        assertNull(resolveSelectedDeviceId("missing", devices, emptyMap()))
        assertNull(RGRemoteUiState(devices = devices, selectedDeviceId = "missing").selectedDevice)
        assertEquals(bedroom.id, resolveSelectedDeviceId(null, devices, emptyMap()))
    }

    @Test
    fun statusUpdatesOnlyFollowTheSelectedIdentity() {
        var state = RGRemoteUiState(devices = devices, selectedDeviceId = "manual")
        val writer = DeviceStatusWriter(
            getState = { state },
            updateState = { state = it(state) },
            resolveDeviceId = { if (it == "manual") livingRoom.id else it },
        )

        writer.writeForDevice(livingRoom.id, withStatus(ConnectionStatus.ONLINE))
        writer.writeForDevice(bedroom.id, withStatus(ConnectionStatus.OFFLINE))

        assertEquals(ConnectionStatus.ONLINE, state.connectionStatus)
    }

    private fun roku(id: String, ip: String): RegisteredDevice =
        RegisteredDevice(id, DeviceType.ROKU_TV, ip, 8060, id, id, 0, null, true, 0)
}
