package com.rgremote.app.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceDiscoveryTransactionTest {
    @Test
    fun obsoleteObservationCannotReplaceNewerEndpoint() = withDao { dao ->
        val recent = googleTv("192.168.1.20", lastSeen = 200)
        dao.upsertAtEndpointReplacingDuplicates(recent, false)
        dao.upsertAtEndpointReplacingDuplicates(googleTv("192.168.1.10", lastSeen = 100), false)

        assertEquals(recent, dao.getDevice(recent.id))
    }

    @Test
    fun pairingAckCanOnlyStoreCredentialForItsCurrentSavedEndpoint() = withDao { dao ->
        val original = googleTv("192.168.1.10", lastSeen = 100)
        val moved = googleTv("192.168.1.20", lastSeen = 200)
        val credential = PairingCredentialEntity(original.id, "alias", "pem", "pin", "androidtvremote2", 1)
        dao.upsertDevice(original)
        dao.upsertAtEndpointReplacingDuplicates(moved, false)

        assertFalse(dao.savePairingForSavedDevice(credential, original.ipAddress, original.port))
        assertNull(dao.getPairingCredential(original.id))
        assertTrue(dao.savePairingForSavedDevice(credential, moved.ipAddress, moved.port))
        dao.removeDeviceAndDedupe(moved.id)
        assertFalse(dao.savePairingForSavedDevice(credential, moved.ipAddress, moved.port))
        assertNull(dao.getPairingCredential(moved.id))
    }

    @Test
    fun manualRokuPromotionDoesNotMoveNewerCanonicalEndpointBack() = withDao { dao ->
        val canonical = googleTv("192.168.1.20", 200).copy(
            id = "roku:den", uniqueId = "den", type = "ROKU_TV", port = 8060,
            wifiMac = "02:11:22:33:44:55",
        )
        val old = canonical.copy(
            id = "roku:manual:192.168.1.10:8060", uniqueId = "manual:192.168.1.10:8060",
            ipAddress = "192.168.1.10", lastSeenMillis = 100, hdmiPortMapping = "HDMI2",
        )
        dao.upsertDevice(canonical)
        for (observationTime in listOf(150L, 200L)) {
            dao.upsertDevice(old)

            assertTrue(dao.rekeyDeviceIdentity(old.id, canonical.copy(ipAddress = old.ipAddress, lastSeenMillis = observationTime)))
            assertNull(dao.getDevice(old.id))
            assertEquals(canonical.copy(hdmiPortMapping = "HDMI2"), dao.getDevice(canonical.id))
        }
    }

    private fun withDao(test: suspend (DeviceDao) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, RGRemoteDatabase::class.java).build()
        try {
            test(database.deviceDao())
        } finally {
            database.close()
        }
    }

    private fun googleTv(ip: String, lastSeen: Long) = DeviceEntity(
        id = "googletv:den",
        type = "GOOGLE_TV",
        ipAddress = ip,
        port = 6466,
        uniqueId = "den",
        serviceName = "den",
        friendlyName = "Den",
        lastSeenMillis = lastSeen,
        hdmiPortMapping = null,
        isOnline = true,
        consecutiveFailures = 0,
    )
}
