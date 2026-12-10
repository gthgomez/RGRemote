package com.rgremote.app.google

import com.rgremote.app.domain.CommandDeliveryUncertainException
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.UnsupportedTvCommandException
import com.rgremote.app.google.ProtoWire.writeFrame
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

internal interface GoogleTvRemoteTransport {
    val input: InputStream
    val output: OutputStream
    fun pendingBytes(): Int
    fun withDrainReadTimeout(block: () -> Unit)
}

internal class SslGoogleTvRemoteTransport(
    private val socket: javax.net.ssl.SSLSocket,
    private val drainTimeoutMillis: Int,
) : GoogleTvRemoteTransport {
    override val input: InputStream
        get() = socket.inputStream
    override val output: OutputStream
        get() = socket.outputStream

    override fun pendingBytes(): Int = socket.inputStream.available()

    override fun withDrainReadTimeout(block: () -> Unit) {
        val previous = socket.soTimeout
        socket.soTimeout = drainTimeoutMillis
        try {
            block()
        } finally {
            socket.soTimeout = previous
        }
    }
}

internal class StreamGoogleTvRemoteTransport(
    override val input: InputStream,
    override val output: OutputStream,
) : GoogleTvRemoteTransport {
    override fun pendingBytes(): Int = input.available()

    override fun withDrainReadTimeout(block: () -> Unit) = block()
}

/** The server explicitly rejected a command (e.g. remote deauthorized); must reach the caller. */
internal class GoogleTvRemoteServerException(val echoedCommand: ByteArray?) :
    IOException("Google TV returned a Remote v2 error")

/**
 * A timeout or EOF struck after part of a frame was consumed: the prefix is
 * unrecoverable, so framing can no longer be trusted and the session must be
 * recycled. Extends [IOException] so the adapter's stale-session recovery path
 * tears down the connection and reconnects.
 */
internal class GoogleTvRemoteStreamDesyncException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class GoogleTvRemoteV2Session(
    private val transport: GoogleTvRemoteTransport,
    private val negotiationTimeoutMillis: Long = NEGOTIATION_TIMEOUT_MILLIS,
) {
    private val input = transport.input
    private val output = transport.output
    private var activeFeatures = GoogleTvRemoteProtocol.FEATURE_MASK
    private var sentInitialFallback = false
    private var negotiated = false
    private var sentApplicationCommand = false

    fun send(command: RemoteCommand, beforeWrite: () -> Unit = {}) {
        val message = prepare(command)
        beforeWrite()
        transmit(message)
    }

    fun prepare(command: RemoteCommand): ByteArray {
        if (!negotiated) {
            negotiateUntilStarted()
            negotiated = true
        } else {
            drainServerMessages()
        }
        requireFeature(command.requiredFeature())
        return command.toRemoteMessage()
    }

    fun transmit(message: ByteArray) {
        val firstApplicationCommand = !sentApplicationCommand
        sentApplicationCommand = true
        try {
            output.writeFrame(message)
            drainServerMessages()
        } catch (error: GoogleTvRemoteServerException) {
            // No request ID exists in Remote v2. A later error can be a delayed
            // echo of an earlier command, including an identical repeated key.
            if (firstApplicationCommand && error.echoedCommand?.contentEquals(message) == true) throw error
            throw CommandDeliveryUncertainException(error)
        } catch (error: IOException) {
            throw CommandDeliveryUncertainException(error)
        }
    }

    private fun negotiateUntilStarted() {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(negotiationTimeoutMillis)
        var sawServerMessage = false
        while (System.nanoTime() - deadline < 0) {
            val started = readAndHandleServerMessage(
                onTimeout = {
                    if (!sawServerMessage && !sentInitialFallback) {
                        sentInitialFallback = true
                        output.writeFrame(remoteConfigure(activeFeatures))
                        output.writeFrame(remoteSetActive(activeFeatures))
                        return@readAndHandleServerMessage false
                    }
                    if (System.nanoTime() - deadline >= 0) {
                        throw IOException("Google TV did not finish Remote v2 negotiation (timed out)")
                    }
                    false
                },
            )
            sawServerMessage = true
            if (started) return
        }
        throw IOException("Google TV Remote v2 negotiation timed out")
    }

    private fun drainServerMessages() {
        transport.withDrainReadTimeout {
            repeat(MAX_DRAIN_FRAMES) {
                readAndHandleServerMessage(onTimeout = { return@withDrainReadTimeout })
                if (transport.pendingBytes() == 0) return@withDrainReadTimeout
            }
        }
    }

    private inline fun readAndHandleServerMessage(onTimeout: () -> Boolean): Boolean {
        val frame = try {
            readServerFrame()
        } catch (_: SocketTimeoutException) {
            return onTimeout()
        }
        val fields = ProtoWire.parse(frame)
        var started = false
        for (field in fields) {
            when (field.number) {
                GoogleTvRemoteProtocol.FIELD_REMOTE_CONFIGURE -> handleConfigure(field)
                GoogleTvRemoteProtocol.FIELD_REMOTE_SET_ACTIVE -> {
                    field.requireMessage()
                    output.writeFrame(remoteSetActive(activeFeatures))
                }
                GoogleTvRemoteProtocol.FIELD_REMOTE_PING_REQUEST -> handlePing(field)
                GoogleTvRemoteProtocol.FIELD_REMOTE_ERROR -> {
                    val echo = field.requireMessage().firstOrNull { it.number == 2 }?.bytes
                    throw GoogleTvRemoteServerException(echo)
                }
                GoogleTvRemoteProtocol.FIELD_REMOTE_START -> {
                    field.requireMessage()
                    // Presence signifies the handshake completed. The inner boolean
                    // reports whether the device is awake and may be absent in standby.
                    started = true
                }
            }
        }
        return started
    }

    private fun readServerFrame(): ByteArray =
        ProtoWire.readFrame(input) { error ->
            GoogleTvRemoteStreamDesyncException("Incomplete Google TV Remote v2 frame", error)
        }

    private fun ProtoWire.Field.requireMessage(): List<ProtoWire.Field> =
        bytes?.let(ProtoWire::parse)
            ?: throw MalformedProtoWireException("Expected a Remote v2 message for field $number")

    private fun ProtoWire.Field.messageNumber(number: Int): Long? =
        requireMessage().firstOrNull { it.number == number }?.let {
            it.varint ?: throw MalformedProtoWireException("Expected a Remote v2 numeric field")
        }

    private fun handleConfigure(field: ProtoWire.Field) {
        val supportedFeatures = field.messageNumber(1)
            ?: GoogleTvRemoteProtocol.FEATURE_MASK
        activeFeatures = GoogleTvRemoteProtocol.FEATURE_MASK and supportedFeatures
        requireFeature(GoogleTvRemoteProtocol.FEATURE_KEY)
        output.writeFrame(remoteConfigure(activeFeatures))
    }

    private fun handlePing(field: ProtoWire.Field) {
        val pingValue = field.messageNumber(1)
            ?: 0L
        output.writeFrame(remotePingResponse(pingValue))
    }

    private fun requireFeature(feature: Long) {
        if ((activeFeatures and feature) != feature) {
            throw UnsupportedTvCommandException("Google TV Remote v2 feature $feature is not available")
        }
    }

    private companion object {
        private const val NEGOTIATION_TIMEOUT_MILLIS = 5_000L

        private const val MAX_DRAIN_FRAMES = 16
    }
}
