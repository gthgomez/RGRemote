package com.rgremote.app.google

import com.rgremote.app.data.db.PairingCredentialEntity
import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.domain.CommandDeliveryUncertainException
import com.rgremote.app.domain.IncompatibleTvResponseException
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteAdapter
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.TvAccessRejectedException
import com.rgremote.app.network.socketOperation
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class GoogleTvAdapter internal constructor(
    private val findDevice: suspend (String) -> RegisteredDevice?,
    private val findCredential: suspend (String) -> PairingCredentialEntity?,
    private val createSocket: (PairingCredentialEntity) -> SSLSocket,
) : RemoteAdapter {
    constructor(registry: DeviceRegistry, keyStore: GoogleTvKeyStore) : this(
        findDevice = registry::getDevice,
        findCredential = registry::getCredential,
        createSocket = { credential ->
            val pin = credential.serverCertificateSha256
                ?: throw TvAccessRejectedException("Pair this Google TV again to verify its certificate.")
            keyStore.pairedSslContext(credential.keyAlias, pin).socketFactory.createSocket() as SSLSocket
        },
    )

    private val sessionMutex = Mutex()
    @Volatile private var cached: Session? = null
    @Volatile private var connecting: OwnedSocket? = null
    @Volatile private var isShutdown = false

    override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> =
        sendChecked(device, command) {}

    override suspend fun sendChecked(
        device: RegisteredDevice,
        command: RemoteCommand,
        beforeWrite: suspend () -> Unit,
    ): Result<Unit> =
        try {
            withContext(Dispatchers.IO) {
                sessionMutex.withLock { sendLocked(device.id, command, beforeWrite) }
            }
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: SSLHandshakeException) {
            Result.failure(TvAccessRejectedException("Google TV could not verify the pairing. Try pairing again.", error))
        } catch (error: GoogleTvRemoteServerException) {
            Result.failure(TvAccessRejectedException("Google TV rejected the remote request.", error))
        } catch (error: MalformedProtoWireException) {
            Result.failure(IncompatibleTvResponseException(error))
        } catch (error: GoogleTvRemoteStreamDesyncException) {
            Result.failure(IncompatibleTvResponseException(error))
        } catch (error: Exception) {
            Result.failure(error)
        }

    private suspend fun sendLocked(deviceId: String, command: RemoteCommand, beforeWrite: suspend () -> Unit) {
        beforeWrite()
        checkActive()
        val device = findDevice(deviceId) ?: error("The target TV is no longer saved")
        val credential = credential(deviceId)
        val previous = cached
        if (previous != null && previous.matches(device, credential) &&
            !previous.owner.socket.isClosed && System.nanoTime() - previous.lastUsed < IDLE_NANOS
        ) {
            val message = try {
                previous.prepare(command)
            } catch (error: Exception) {
                discard(previous)
                if (!error.safeToReconnectBeforeWrite()) throw error
                null
            }
            if (message != null) {
                sendPrepared(previous, message, beforeWrite)
                return
            }
        } else if (previous != null) {
            discard(previous)
        }

        val fresh = connect(device, credential)
        try {
            sendPrepared(fresh, fresh.prepare(command), beforeWrite)
        } catch (error: Exception) {
            discard(fresh)
            throw error
        }
    }

    private suspend fun credential(deviceId: String): PairingCredentialEntity =
        findCredential(deviceId) ?: throw TvAccessRejectedException("Pair this Google TV before using the remote.")

    private suspend fun connect(device: RegisteredDevice, credential: PairingCredentialEntity): Session {
        val owner = OwnedSocket(device.id, createSocket(credential))
        connecting = owner
        try {
            checkActive()
            val remote = owner.exchange {
                val socket = owner.socket
                socket.soTimeout = 1_500
                socket.connect(InetSocketAddress(device.ipAddress, device.port), 3_000)
                socket.startHandshake()
                GoogleTvRemoteV2Session(SslGoogleTvRemoteTransport(socket, drainTimeoutMillis = 50))
            }
            val session = Session(device, credential, owner, remote)
            cached = session
            checkActive()
            return session
        } catch (error: Exception) {
            if (cached?.owner === owner) cached = null
            owner.close()
            throw error
        } finally {
            connecting = null
        }
    }

    private suspend fun sendPrepared(
        session: Session,
        message: ByteArray,
        beforeWrite: suspend () -> Unit,
    ) {
        try {
            var started = false
            try {
                session.owner.exchange {
                    val currentDevice = findDevice(session.owner.deviceId)
                        ?: error("The target TV is no longer saved")
                    val currentCredential = credential(currentDevice.id)
                    check(session.matches(currentDevice, currentCredential)) { "Google TV connection changed. Try again." }
                    beforeWrite()
                    currentCoroutineContext().ensureActive()
                    checkActive()
                    check(!session.owner.socket.isClosed) { "Google TV connection changed. Try again." }
                    started = true
                    session.remote.transmit(message)
                }
            } catch (error: SocketTimeoutException) {
                if (started) throw CommandDeliveryUncertainException(error)
                throw error
            }
            session.lastUsed = System.nanoTime()
        } catch (error: Exception) {
            discard(session)
            throw error
        }
    }

    private fun checkActive() {
        check(!isShutdown) { "Google TV remote has stopped" }
    }

    private fun discard(session: Session) {
        if (cached === session) cached = null
        session.owner.close()
    }

    override fun invalidateSession(deviceId: String?) {
        val active = cached?.owner
        val pending = connecting
        if (active != null && (deviceId == null || active.deviceId == deviceId)) active.close()
        if (pending != null && pending !== active && (deviceId == null || pending.deviceId == deviceId)) pending.close()
    }

    override fun shutdown() {
        isShutdown = true
        invalidateSession()
    }

    private class OwnedSocket(val deviceId: String, val socket: SSLSocket) {
        suspend fun <T : Any> exchange(block: suspend () -> T): T =
            socketOperation(8_000, ::close, block)

        fun close() {
            runCatching { socket.close() }
        }
    }

    private class Session(
        private val device: RegisteredDevice,
        private val credential: PairingCredentialEntity,
        val owner: OwnedSocket,
        val remote: GoogleTvRemoteV2Session,
    ) {
        var lastUsed: Long = System.nanoTime()

        suspend fun prepare(command: RemoteCommand): ByteArray = owner.exchange { remote.prepare(command) }

        fun matches(target: RegisteredDevice, pairing: PairingCredentialEntity): Boolean =
            device.id == target.id && device.ipAddress == target.ipAddress && device.port == target.port &&
                credential.keyAlias == pairing.keyAlias &&
                credential.serverCertificateSha256 == pairing.serverCertificateSha256 &&
                credential.pairedAtMillis == pairing.pairedAtMillis
    }

    private companion object {
        val IDLE_NANOS = TimeUnit.SECONDS.toNanos(45)
    }
}

internal fun Throwable.safeToReconnectBeforeWrite(): Boolean =
    this is EOFException || this is SocketException || this is SocketTimeoutException
