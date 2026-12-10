package com.rgremote.app.roku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeBroadcastAddressesTest {
    @Test
    fun usesActualInterfacePrefixAndBroadcast() {
        val interfaces = listOf(
            WakeSubnet("10.0.0.81", 23, "10.0.1.255"),
            WakeSubnet("192.168.1.5", 24, "192.168.1.255"),
        )

        assertEquals(listOf("255.255.255.255", "10.0.1.255"), wakeBroadcastAddresses("10.0.1.39", interfaces))
        assertEquals(listOf("255.255.255.255"), wakeBroadcastAddresses("10.0.2.39", interfaces))
    }

    @Test
    fun unknownOrInvalidNetworkUsesOnlyLimitedBroadcast() {
        for (value in listOf(null, "", "not-an-ip", "10.0.0.999", "10.0.0.1")) {
            assertEquals(listOf("255.255.255.255"), wakeBroadcastAddresses(value))
        }
    }

    @Test
    fun invalidMacAddressesDoNotProduceMagicPackets() {
        for (mac in listOf("00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "00:00:00:00:00:xx", "garbage")) {
            assertNull(wakePayload(mac))
        }
        assertEquals(102, wakePayload("02:23:45:67:89:ab")?.size)
    }
}
