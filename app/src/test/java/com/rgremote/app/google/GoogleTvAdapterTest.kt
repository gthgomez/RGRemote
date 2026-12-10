package com.rgremote.app.google

import com.rgremote.app.data.db.PairingCredentialEntity
import com.rgremote.app.domain.CommandDeliveryUncertainException
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteCommand
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketAddress
import java.net.SocketTimeoutException
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleTvAdapterTest {
    private val device = RegisteredDevice(
        id = "googletv:den",
        type = DeviceType.GOOGLE_TV,
        ipAddress = "192.168.1.2",
        port = 6466,
        uniqueId = "den",
        friendlyName = "Den",
        lastSeenMillis = 0,
        hdmiPortMapping = null,
        isOnline = true,
        consecutiveFailures = 0,
    )
    private val credential = PairingCredentialEntity(device.id, "alias", "pem", "pin", "androidtvremote2", 1)

    @Test
    fun lostResponseAfterCachedWriteNeverReplaysTheCommand() = runBlocking {
        val first = TestSocket()
        val second = TestSocket()
        val sockets = ArrayDeque(listOf(first, second))
        val adapter = GoogleTvAdapter({ device }, { credential }, { sockets.removeFirst() })
        try {
            adapter.send(device, RemoteCommand.Home).getOrThrow()
            first.disconnectAfterCommand = true

            val result = adapter.send(device, RemoteCommand.Back)

            assertTrue(result.exceptionOrNull() is CommandDeliveryUncertainException)
            assertEquals(listOf(GoogleTvRemoteProtocol.KEYCODE_HOME, GoogleTvRemoteProtocol.KEYCODE_BACK), first.keys)
            assertTrue(second.keys.isEmpty())
            assertTrue(first.isClosed)
            adapter.send(device, RemoteCommand.Select).getOrThrow()
            assertEquals(listOf(GoogleTvRemoteProtocol.KEYCODE_DPAD_CENTER), second.keys)
        } finally {
            adapter.shutdown()
        }
    }

    @Test
    fun cachedPreWriteDisconnectReconnectsAndWritesOnce() = runBlocking {
        val first = TestSocket()
        val second = TestSocket()
        val sockets = ArrayDeque(listOf(first, second))
        val adapter = GoogleTvAdapter({ device }, { credential }, { sockets.removeFirst() })
        try {
            adapter.send(device, RemoteCommand.Home).getOrThrow()
            first.disconnected = true

            adapter.send(device, RemoteCommand.Back).getOrThrow()

            assertEquals(listOf(GoogleTvRemoteProtocol.KEYCODE_HOME), first.keys)
            assertEquals(listOf(GoogleTvRemoteProtocol.KEYCODE_BACK), second.keys)
        } finally {
            adapter.shutdown()
        }
    }

    @Test
    fun credentialChangeOrRemovalDuringNegotiationPreventsCommand() = runBlocking {
        for (removed in listOf(false, true)) {
            var saved: RegisteredDevice? = device
            var pairing = credential
            val transport = TestSocket {
                if (removed) saved = null else pairing = credential.copy(pairedAtMillis = 2)
            }
            val adapter = GoogleTvAdapter({ saved }, { pairing }, { transport })
            try {
                assertTrue(adapter.send(device, RemoteCommand.Home).isFailure)
                assertTrue(transport.keys.isEmpty())
                assertTrue(transport.isClosed)
            } finally {
                adapter.shutdown()
            }
        }
    }

    @Test
    fun shutdownDuringHandshakeClosesSocketAndPreventsCommand() = runBlocking {
        lateinit var adapter: GoogleTvAdapter
        val transport = TestSocket { adapter.shutdown() }
        adapter = GoogleTvAdapter({ device }, { credential }, { transport })

        assertTrue(adapter.send(device, RemoteCommand.Home).isFailure)
        assertTrue(transport.keys.isEmpty())
        assertTrue(transport.isClosed)
    }

    private class TestSocket(private val duringHandshake: () -> Unit = {}) : SSLSocket() {
        private val script = ByteArrayInputStream(ProtoWire.frame(serverRemoteStart()))
        val keys = mutableListOf<Long>()
        var disconnectAfterCommand = false
        var disconnected = false
        private var closed = false
        private var readTimeout = 0

        private val input = object : InputStream() {
            override fun read(): Int {
                if (closed || disconnected) return -1
                return script.read().also { if (it < 0) throw SocketTimeoutException() }
            }

            override fun available(): Int = script.available()
        }
        private val output = object : OutputStream() {
            override fun write(byte: Int) = error("Expected a complete framed write")

            override fun write(bytes: ByteArray) {
                check(!closed)
                val key = keyCodeFromClientFrame(ProtoWire.readFrame(ByteArrayInputStream(bytes))) ?: return
                keys += key
                if (disconnectAfterCommand) disconnected = true
            }
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
        override fun startHandshake() = duringHandshake()
        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun setSoTimeout(timeout: Int) { readTimeout = timeout }
        override fun getSoTimeout(): Int = readTimeout
        override fun isClosed(): Boolean = closed
        override fun close() { closed = true }

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<out String>?) = Unit
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<out String>?) = Unit
        override fun getSession(): SSLSession = error("No TLS session needed in this test")
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = true
    }
}
