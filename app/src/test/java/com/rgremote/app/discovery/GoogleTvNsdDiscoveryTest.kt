package com.rgremote.app.discovery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleTvNsdDiscoveryTest {
    @Test
    fun recognizesOnlyRemoteV2TcpServiceType() {
        for (type in listOf("_androidtvremote2._tcp", "_androidtvremote2._tcp.", "._ANDROIDTVREMOTE2._TCP.")) {
            assertTrue(type, isGoogleTvServiceType(type))
        }
        for (type in listOf(null, "", "_androidtvremote._tcp.", "_androidtvremote2._udp.", "_androidtvremote2._tcp.local.")) {
            assertFalse(type, isGoogleTvServiceType(type))
        }
    }
}
