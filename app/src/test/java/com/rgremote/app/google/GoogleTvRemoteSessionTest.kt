package com.rgremote.app.google

import com.rgremote.app.domain.CommandDeliveryUncertainException
import com.rgremote.app.domain.UnsupportedTvCommandException
import com.rgremote.app.domain.DpadDirection
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.VolumeCommand
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private fun testSession(input: ByteArrayInputStream, output: ByteArrayOutputStream): GoogleTvRemoteV2Session {
    val script = input
    val writes = output
    return GoogleTvRemoteV2Session(object : GoogleTvRemoteTransport {
        override val input: InputStream = object : InputStream() {
            override fun read(): Int = script.read().also {
                if (it < 0) throw SocketTimeoutException("Quiet TLS link")
            }
            override fun available(): Int = script.available()
        }
        override val output: OutputStream = writes
        override fun pendingBytes(): Int = input.available()
        override fun withDrainReadTimeout(block: () -> Unit) = block()
    })
}

private fun negotiationScript(): ByteArrayInputStream =
    framed(
        serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
        serverRemoteSetActive(),
        serverRemoteStart(),
    )

private fun framed(vararg payloads: ByteArray): ByteArrayInputStream =
    ByteArrayInputStream(framedBytes(*payloads))

private fun framedBytes(vararg payloads: ByteArray): ByteArray =
    payloads.fold(byteArrayOf()) { acc, payload ->
        acc + ProtoWire.frame(payload)
    }

/**
 * Serves [script] byte-exactly, then throws [SocketTimeoutException] on every
 * further read, simulating the drain window elapsing on a quiet TLS link.
 */
private class DrainWindowTransport(script: ByteArray) : GoogleTvRemoteTransport {
    override val input: InputStream = object : InputStream() {
        private var index = 0

        override fun read(): Int =
            if (index < script.size) script[index++].toInt() and 0xFF
            else throw SocketTimeoutException("drain window elapsed")

        override fun available(): Int = script.size - index
    }
    override val output = ByteArrayOutputStream()

    override fun pendingBytes(): Int = input.available()

    override fun withDrainReadTimeout(block: () -> Unit) = block()
}

private fun containsKeyCode(output: ByteArray, keyCode: Long): Boolean =
    readClientFrames(output).any { frame ->
        keyCodeFromClientFrame(frame) == keyCode
    }

private fun containsPingResponse(output: ByteArray, pingValue: Long): Boolean =
    readClientFrames(output).any { frame ->
        pingValueFromClientFrame(frame) == pingValue
    }

private fun readClientFrames(output: ByteArray): List<ByteArray> {
    val frames = mutableListOf<ByteArray>()
    val input = ByteArrayInputStream(output)
    while (input.available() > 0) {
        frames += ProtoWire.readFrame(input)
    }
    return frames
}

class GoogleTvRemoteSessionTest {
    @Test
    fun sendRunsItsGuardAfterNegotiationAndBeforeWritingTheCommand() {
        val output = ByteArrayOutputStream()
        val session = testSession(input = negotiationScript(), output = output)
        val result = runCatching {
            session.send(RemoteCommand.Home) {
                assertTrue(output.size() > 0)
                error("Adapter shut down")
            }
        }

        assertEquals("Adapter shut down", result.exceptionOrNull()?.message)
        assertFalse(containsKeyCode(output.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_HOME))
    }

    @Test
    fun sendHome_injectsHomeKeyCode() {
        val output = ByteArrayOutputStream()
        val session = testSession(
            input = framed(
                serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
                serverRemoteSetActive(),
                serverRemoteStart(),
            ),
            output = output,
        )

        session.send(RemoteCommand.Home)

        assertTrue(containsKeyCode(output.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_HOME))
    }

    @Test
    fun sendDpad_injectsDirectionKeyCode() {
        val output = ByteArrayOutputStream()
        val session = testSession(
            input = negotiationScript(),
            output = output,
        )

        session.send(RemoteCommand.Dpad(DpadDirection.LEFT))

        assertTrue(containsKeyCode(output.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_DPAD_LEFT))
    }

    @Test
    fun sendVolume_injectsVolumeKeyCode() {
        val output = ByteArrayOutputStream()
        val session = testSession(
            input = negotiationScript(),
            output = output,
        )

        session.send(RemoteCommand.Volume(VolumeCommand.UP))

        assertTrue(containsKeyCode(output.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_VOLUME_UP))
    }

    @Test
    fun send_respondsToPingRequest() {
        val output = ByteArrayOutputStream()
        val session = testSession(
            input = framed(
                serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
                serverRemoteSetActive(),
                serverRemoteStart(),
                serverRemotePingRequest(4242),
            ),
            output = output,
        )

        session.send(RemoteCommand.Home)

        assertTrue(containsPingResponse(output.toByteArray(), 4242))
    }

    @Test
    fun send_rejectsRemoteErrorDuringNegotiation() {
        val session = testSession(
            input = framed(
                serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
                serverRemoteError(),
            ),
            output = ByteArrayOutputStream(),
        )

        val error = runCatching { session.send(RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(error is java.io.IOException)
        assertTrue(error?.message?.contains("Remote v2 error") == true)
    }

    @Test
    fun send_rejectsUnsupportedVolumeFeature() {
        val session = testSession(
            input = framed(
                serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_KEY),
                serverRemoteSetActive(GoogleTvRemoteProtocol.FEATURE_KEY),
                serverRemoteStart(),
            ),
            output = ByteArrayOutputStream(),
        )

        val error = runCatching {
            session.send(RemoteCommand.Volume(VolumeCommand.DOWN))
        }.exceptionOrNull()

        assertTrue(error is UnsupportedTvCommandException)
        assertTrue(error?.message?.contains("feature ${GoogleTvRemoteProtocol.FEATURE_VOLUME}") == true)
    }

    @Test
    fun uncorrelatedRemoteErrorAfterWriteMakesDeliveryUncertain() {
        val session = testSession(
            input = framed(
                serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
                serverRemoteSetActive(),
                serverRemoteStart(),
                serverRemoteError(),
            ),
            output = ByteArrayOutputStream(),
        )

        val error = runCatching { session.send(RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(error is CommandDeliveryUncertainException)
        assertTrue(error?.cause is GoogleTvRemoteServerException)
    }

    @Test
    fun echoedFirstCommandIsAnExplicitRejectionButDifferentEchoIsUncertain() {
        for (echo in listOf(RemoteCommand.Home, RemoteCommand.Back)) {
            val errorFrame = ProtoWire.messageField(
                GoogleTvRemoteProtocol.FIELD_REMOTE_ERROR,
                ProtoWire.message(
                    ProtoWire.varintField(1, 1),
                    ProtoWire.messageField(2, echo.toRemoteMessage()),
                ),
            )
            val session = testSession(framed(serverRemoteStart(), errorFrame), ByteArrayOutputStream())
            val failure = runCatching { session.send(RemoteCommand.Home) }.exceptionOrNull()

            if (echo == RemoteCommand.Home) assertTrue(failure is GoogleTvRemoteServerException)
            else assertTrue(failure is CommandDeliveryUncertainException)
        }
    }

    @Test
    fun send_reportsDesyncWhenFrameStraddlesDrainWindow() {
        // Truncated frame: size header + partial payload, then the drain window expires.
        val truncatedPing = ProtoWire.frame(serverRemotePingRequest(9)).copyOfRange(0, 3)
        val script = framedBytes(
            serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
            serverRemoteSetActive(),
            serverRemoteStart(),
        ) + truncatedPing
        val session = GoogleTvRemoteV2Session(DrainWindowTransport(script))

        val error = runCatching { session.send(RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(error is CommandDeliveryUncertainException)
        assertTrue(error?.cause is GoogleTvRemoteStreamDesyncException)
        assertFalse(error!!.safeToReconnectBeforeWrite())
    }

    @Test
    fun send_treatsQuietDrainTimeoutAsClean() {
        val transport = DrainWindowTransport(
            framedBytes(
                serverRemoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK),
                serverRemoteSetActive(),
                serverRemoteStart(),
            ),
        )
        val session = GoogleTvRemoteV2Session(transport)

        session.send(RemoteCommand.Home)

        assertTrue(containsKeyCode(transport.output.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_HOME))
    }

    @Test
    fun postWriteEofReportsUncertaintyAndEmitsExactlyOneApplicationFrame() {
        val writes = ByteArrayOutputStream()
        val session = GoogleTvRemoteV2Session(StreamGoogleTvRemoteTransport(negotiationScript(), writes))

        val failure = runCatching { session.send(RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(failure is CommandDeliveryUncertainException)
        assertFalse(failure!!.safeToReconnectBeforeWrite())
        assertEquals(1, readClientFrames(writes.toByteArray()).count {
            keyCodeFromClientFrame(it) == GoogleTvRemoteProtocol.KEYCODE_HOME
        })
    }

    @Test
    fun partialApplicationWriteIsNotEligibleForReplay() {
        val writes = ByteArrayOutputStream()
        val transport = object : GoogleTvRemoteTransport {
            override val input = negotiationScript()
            override val output = object : OutputStream() {
                override fun write(value: Int) { writes.write(value) }
                override fun write(bytes: ByteArray) {
                    if (containsKeyCode(bytes, GoogleTvRemoteProtocol.KEYCODE_HOME)) {
                        writes.write(bytes, 0, 2)
                        throw java.net.SocketException("link lost during application write")
                    }
                    writes.write(bytes)
                }
            }
            override fun pendingBytes() = input.available()
            override fun withDrainReadTimeout(block: () -> Unit) = block()
        }
        val session = GoogleTvRemoteV2Session(transport)
        val message = session.prepare(RemoteCommand.Home)
        val negotiationBytes = writes.size()

        val failure = runCatching { session.transmit(message) }.exceptionOrNull()

        assertTrue(failure is CommandDeliveryUncertainException)
        assertFalse(failure!!.safeToReconnectBeforeWrite())
        assertEquals(negotiationBytes + 2, writes.size())
    }

    @Test
    fun preWriteEofCanReconnectWithoutHavingEmittedACommand() {
        val writes = ByteArrayOutputStream()
        val session = GoogleTvRemoteV2Session(StreamGoogleTvRemoteTransport(ByteArrayInputStream(byteArrayOf()), writes))

        val failure = runCatching { session.prepare(RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(failure!!.safeToReconnectBeforeWrite())
        assertEquals(0, writes.size())
    }

    @Test
    fun standbyRemoteStartCompletesNegotiation() {
        val writes = ByteArrayOutputStream()
        val standby = ProtoWire.messageField(GoogleTvRemoteProtocol.FIELD_REMOTE_START, byteArrayOf())
        testSession(framed(standby), writes).send(RemoteCommand.PowerOn)
        assertTrue(containsKeyCode(writes.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_WAKEUP))
    }

    @Test
    fun remoteStartDoesNotHideErrorInSameEnvelope() {
        val writes = ByteArrayOutputStream()
        val session = testSession(framed(serverRemoteStart() + serverRemoteError()), writes)
        val failure = runCatching { session.send(RemoteCommand.Home) }.exceptionOrNull()

        assertTrue(failure is GoogleTvRemoteServerException)
        assertFalse(containsKeyCode(writes.toByteArray(), GoogleTvRemoteProtocol.KEYCODE_HOME))
    }

    @Test
    fun keyInjectMessage_usesShortDirection() {
        val frame = keyInject(GoogleTvRemoteProtocol.KEYCODE_HOME)
        val nested = ProtoWire.parse(frame)
            .single { it.number == GoogleTvRemoteProtocol.FIELD_REMOTE_KEY_INJECT }
            .nestedFields()

        assertEquals(GoogleTvRemoteProtocol.KEYCODE_HOME, nested.first { it.number == 1 }.varint)
        assertEquals(GoogleTvRemoteProtocol.DIRECTION_SHORT, nested.first { it.number == 2 }.varint)
    }

    @Test
    fun remoteConfigureMessage_includesClientIdentity() {
        val frame = remoteConfigure(GoogleTvRemoteProtocol.FEATURE_MASK)
        val configure = ProtoWire.parse(frame)
            .single { it.number == GoogleTvRemoteProtocol.FIELD_REMOTE_CONFIGURE }
            .nestedFields()
        val deviceInfo = configure.first { it.number == 2 }.nestedFields()

        assertEquals(GoogleTvRemoteProtocol.FEATURE_MASK, configure.first { it.number == 1 }.varint)
        assertEquals("atvremote", deviceInfo.first { it.number == 5 }.bytes?.decodeToString())
    }

    @RunWith(Parameterized::class)
    class KeyCommandTest(
        private val command: RemoteCommand,
        private val expectedKeyCode: Long,
    ) {
        @Test
        fun send_injectsExpectedKeyCode() {
            val output = ByteArrayOutputStream()
            val session = testSession(
                input = negotiationScript(),
                output = output,
            )

            session.send(command)

            assertTrue(containsKeyCode(output.toByteArray(), expectedKeyCode))
        }

        companion object {
            @JvmStatic
            @Parameterized.Parameters(name = "{0}")
            fun commands(): Collection<Array<Any>> = listOf(
                arrayOf(RemoteCommand.Home, GoogleTvRemoteProtocol.KEYCODE_HOME),
                arrayOf(RemoteCommand.Select, GoogleTvRemoteProtocol.KEYCODE_DPAD_CENTER),
                arrayOf(RemoteCommand.Dpad(DpadDirection.UP), GoogleTvRemoteProtocol.KEYCODE_DPAD_UP),
                arrayOf(RemoteCommand.Dpad(DpadDirection.DOWN), GoogleTvRemoteProtocol.KEYCODE_DPAD_DOWN),
                arrayOf(RemoteCommand.Dpad(DpadDirection.RIGHT), GoogleTvRemoteProtocol.KEYCODE_DPAD_RIGHT),
                arrayOf(
                    RemoteCommand.Volume(VolumeCommand.MUTE),
                    GoogleTvRemoteProtocol.KEYCODE_VOLUME_MUTE,
                ),
            )
        }
    }
}
