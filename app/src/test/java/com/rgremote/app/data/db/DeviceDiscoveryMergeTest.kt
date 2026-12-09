package com.rgremote.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceDiscoveryMergeTest {
    private val saved = DeviceEntity(
        id = "roku:living-room", type = "ROKU_TV", ipAddress = "192.168.1.20", port = 8060,
        uniqueId = "living-room", serviceName = null, friendlyName = "Living room",
        lastSeenMillis = 0, hdmiPortMapping = "HDMI2", isOnline = true,
        consecutiveFailures = 0, wifiMac = "00:11:22:33:44:55", ethernetMac = "00:11:22:33:44:66",
    )

    @Test
    fun sparseAnnouncementPreservesSavedMetadata() {
        val announcement = saved.copy(
            friendlyName = "Roku TV ${saved.ipAddress}", hdmiPortMapping = null,
            wifiMac = null, ethernetMac = null, lastSeenMillis = 1,
        )
        assertEquals(saved.copy(lastSeenMillis = 1), mergeDiscoveryRow(announcement, saved))
    }

    @Test
    fun conflictingIdentityOrMacCannotInheritAnotherTvsMetadata() {
        val anotherTv = saved.copy(id = "roku:bedroom", uniqueId = "bedroom")
        val manual = saved.copy(id = "manual", uniqueId = "manual:192.168.1.20:8060")
        assertFalse(canPromoteRokuAtEndpoint(saved, anotherTv))
        assertFalse(canPromoteRokuAtEndpoint(manual, anotherTv.copy(wifiMac = "00:11:22:33:44:77")))
        assertFalse(canPromoteRokuAtEndpoint(manual, anotherTv.copy(wifiMac = null, ethernetMac = null)))
        assertFalse(canPromoteRokuAtEndpoint(manual, anotherTv.copy(type = "GOOGLE_TV")))
        assertTrue(canPromoteRokuAtEndpoint(manual, saved.copy(ethernetMac = null)))
        assertTrue(canPromoteRokuAtEndpoint(manual, saved))
    }
}
