package com.rgremote.app.discovery

import java.io.Closeable
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RokuSsdpResourceOwnershipTest {
    @Test
    fun oldCompletionCannotCloseReplacementSocket() {
        val original = RokuSsdpListener.Session().apply { job = Job() }
        val first = SocketCounter()
        assertTrue(original.attachSocket(first))

        original.stop()
        val replacement = RokuSsdpListener.Session().apply { job = Job() }
        val second = SocketCounter()
        assertTrue(replacement.attachSocket(second))
        original.closeSocket()

        assertEquals(1, first.closes)
        assertEquals(0, second.closes)
        replacement.stop()
        assertEquals(1, second.closes)
    }

    @Test
    fun cancelledSessionClosesSocketCreatedBeforeAttachment() {
        val cancelled = RokuSsdpListener.Session().apply { job = Job() }
        cancelled.stop()
        val socket = SocketCounter()

        assertFalse(cancelled.attachSocket(socket))
        cancelled.closeSocket()

        assertEquals(1, socket.closes)
    }

    @Test
    fun failedInitializationReleasesAttachedSocketOnce() {
        val session = RokuSsdpListener.Session().apply { job = Job() }
        val socket = SocketCounter()
        assertTrue(session.attachSocket(socket))
        session.closeSocket()
        session.stop()

        assertEquals(1, socket.closes)
    }

    private class SocketCounter : Closeable {
        var closes = 0
        override fun close() { closes++ }
    }
}
