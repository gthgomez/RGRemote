package com.rgremote.app.google

import com.rgremote.app.data.db.PairingCredentialEntity
import com.rgremote.app.data.registry.DeviceRegistry
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.google.ProtoWire.message
import com.rgremote.app.google.ProtoWire.messageField
import com.rgremote.app.google.ProtoWire.stringField
import com.rgremote.app.google.ProtoWire.varintField
import com.rgremote.app.google.ProtoWire.writeFrame
import com.rgremote.app.network.socketOperation
import java.math.BigInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GoogleTvPairingManager(
    private val registry: DeviceRegistry,
    private val keyStore: GoogleTvKeyStore
) {
    // Watchdog scope: only runs session-expiry timers, so a failure in one must not
    // cancel the others (SupervisorJob) and timers need no Android main dispatcher.
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<String, PairingAttempt>()
    private val sessionsLock = Any()
    private var stopped = false

    suspend fun startPairing(device: RegisteredDevice): Result<Unit> = pairingResult {
        var attempt: PairingAttempt? = null
        try {
            withContext(Dispatchers.IO) {
                requireSameEndpoint(device)
                val savedAlias = registry.getCredential(device.id)?.keyAlias
                val credential = keyStore.ensureClientCredential(device.id, savedAlias)
                val socket = keyStore.pairingSslContext(credential.alias).socketFactory.createSocket() as SSLSocket
                val owner = PairingAttempt(device, socket)
                attempt = owner
                synchronized(sessionsLock) {
                    check(!stopped) { "Google TV pairing has stopped" }
                    sessions.put(device.id, owner)?.also { it.cancelled = true }
                }?.close()

                requireSameEndpoint(device)
                val certificate = socketOperation(15_000, socket::close) {
                    socket.connect(java.net.InetSocketAddress(device.ipAddress, PAIRING_PORT), PAIRING_CONNECT_TIMEOUT_MILLIS)
                    socket.soTimeout = 8_000
                    socket.startHandshake()
                    val peer = socket.session.peerCertificates.first() as X509Certificate
                    socket.outputStream.writeFrame(outer(pairingRequest()))
                    expectOk(socket.inputStream, expectedField = FIELD_PAIRING_REQUEST_ACK)
                    socket.outputStream.writeFrame(outer(options()))
                    check(readOk(socket.inputStream).hasField(FIELD_OPTIONS)) {
                        "Google TV did not return pairing options"
                    }
                    socket.outputStream.writeFrame(outer(configuration()))
                    expectOk(socket.inputStream, expectedField = FIELD_CONFIGURATION_ACK)
                    peer
                }
                requireSameEndpoint(device)
                currentCoroutineContext().ensureActive()
                synchronized(sessionsLock) {
                    checkCurrent(owner)
                    owner.identity = PairingIdentity(credential, certificate)
                    owner.watchdogJob = watchdogScope.launch {
                        delay(SESSION_EXPIRY_MILLIS)
                        expireIfAwaitingPin(owner)
                    }
                }
            }
        } catch (error: Exception) {
            val owner = attempt
            val replaced = owner != null && synchronized(sessionsLock) { stopped || owner.cancelled }
            if (owner != null) closeAttempt(owner)
            if (replaced) throw CancellationException("Google TV pairing was cancelled")
            throw error
        }
    }

    suspend fun cancelPairing(deviceId: String) {
        synchronized(sessionsLock) { sessions.remove(deviceId)?.also { it.cancelled = true } }?.close()
    }

    suspend fun finishPairing(device: RegisteredDevice, pin: String): Result<Unit> = pairingResult {
        withContext(Dispatchers.IO) {
            val (owner, identity) = synchronized(sessionsLock) {
                val current = sessions[device.id] ?: error("Start pairing before entering the TV PIN")
                val ready = current.identity ?: error("Start pairing before entering the TV PIN")
                current.identity = null
                current.watchdogJob?.cancel()
                current to ready
            }
            try {
                requireSameEndpoint(owner.device)
                val secret = pairingSecret(pin.normalizedPin(), identity.credential.certificate, identity.certificate)
                val socket = owner.socket
                socketOperation(10_000, socket::close) {
                    checkCurrent(owner)
                    socket.outputStream.writeFrame(outer(secretMessage(secret)))
                    expectOk(socket.inputStream, expectedField = FIELD_SECRET_ACK)
                }
                currentCoroutineContext().ensureActive()
                checkCurrent(owner)
                val saved = registry.saveCredential(
                    PairingCredentialEntity(
                        deviceId = device.id,
                        keyAlias = identity.credential.alias,
                        certificatePem = identity.credential.certificatePem,
                        serverCertificateSha256 = keyStore.certificateSha256(identity.certificate),
                        protocolVersion = "androidtvremote2",
                        pairedAtMillis = System.currentTimeMillis(),
                    ),
                    owner.device,
                )
                check(saved) { "Google TV was removed or changed address before pairing completed" }
            } catch (error: Exception) {
                checkCurrent(owner)
                throw error
            } finally {
                closeAttempt(owner)
            }
        }
    }

    fun shutdown() {
        val abandoned = synchronized(sessionsLock) {
            stopped = true
            sessions.values.toList().also { sessions.clear() }
        }
        watchdogScope.cancel()
        abandoned.forEach { it.close() }
    }

    private suspend fun requireSameEndpoint(expected: RegisteredDevice) {
        val current = registry.getDevice(expected.id)
        check(current?.ipAddress == expected.ipAddress && current.port == expected.port) {
            "Google TV address changed or the TV was removed. Find the TV and pair again."
        }
    }

    private fun checkCurrent(owner: PairingAttempt) {
        synchronized(sessionsLock) {
            if (stopped || sessions[owner.device.id] !== owner) throw CancellationException("Google TV pairing was cancelled")
        }
    }

    private fun expireIfAwaitingPin(owner: PairingAttempt) {
        val expired = synchronized(sessionsLock) {
            if (sessions[owner.device.id] === owner && owner.identity != null) {
                sessions.remove(owner.device.id)
            } else {
                null
            }
        }
        expired?.close()
    }

    private fun closeAttempt(owner: PairingAttempt) {
        synchronized(sessionsLock) {
            if (sessions[owner.device.id] === owner) sessions.remove(owner.device.id)
        }
        owner.close()
    }

    private suspend fun pairingResult(block: suspend () -> Unit): Result<Unit> =
        try {
            block()
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }

    private fun outer(payload: ByteArray): ByteArray =
        message(
            varintField(1, PROTOCOL_VERSION),
            varintField(2, 200),
            payload
        )

    private fun pairingRequest(): ByteArray =
        messageField(
            10,
            message(
                stringField(1, SERVICE_NAME),
                stringField(2, CLIENT_NAME)
            )
        )

    private fun options(): ByteArray {
        val encoding = message(
            varintField(1, 3),
            varintField(2, 6)
        )
        return messageField(
            20,
            message(
                messageField(1, encoding),
                varintField(3, 1)
            )
        )
    }

    private fun configuration(): ByteArray {
        val encoding = message(
            varintField(1, ENCODING_HEXADECIMAL),
            varintField(2, PIN_SYMBOL_LENGTH)
        )
        return messageField(
            FIELD_CONFIGURATION,
            message(
                messageField(1, encoding),
                varintField(2, ROLE_INPUT)
            )
        )
    }

    private fun secretMessage(secret: ByteArray): ByteArray =
        messageField(FIELD_SECRET, message(ProtoWire.bytesField(1, secret)))

    private fun expectOk(input: java.io.InputStream, expectedField: Int) {
        val fields = readOk(input)
        check(fields.hasField(expectedField)) {
            "Android TV pairing response did not include field $expectedField"
        }
    }

    private fun readOk(input: java.io.InputStream): List<ProtoWire.Field> {
        val frame = ProtoWire.readFrame(input)
        val fields = ProtoWire.parse(frame)
        val status = fields.firstOrNull { it.number == 2 }?.varint
        check(status == 200L) { "Android TV pairing status was ${status ?: "missing"}" }
        return fields
    }

    private fun pairingSecret(
        normalizedPin: String,
        clientCertificate: X509Certificate,
        serverCertificate: X509Certificate
    ): ByteArray {
        val firstByte = normalizedPin.substring(0, 2).toInt(16).toByte()
        val codeBytes = normalizedPin.substring(2).chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val input = hexBytes(clientCertificate.rsaPublicKey().modulus) +
            hexBytes(clientCertificate.rsaPublicKey().publicExponent) +
            hexBytes(serverCertificate.rsaPublicKey().modulus) +
            hexBytes(serverCertificate.rsaPublicKey().publicExponent) +
            codeBytes
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        check(digest.first() == firstByte) { "Pairing PIN failed certificate hash check" }
        return digest
    }

    private fun X509Certificate.rsaPublicKey(): RSAPublicKey =
        publicKey as? RSAPublicKey
            ?: error("Android TV pairing requires RSA certificates")

    private fun hexBytes(integer: BigInteger): ByteArray {
        val hex = integer.toString(16).let { if (it.length % 2 == 0) it else "0$it" }
        return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun String.normalizedPin(): String {
        val value = trim().uppercase()
        require(value.matches(Regex("[0-9A-F]{6}"))) {
            "Android TV pairing PIN must be 6 hexadecimal characters"
        }
        return value
    }

    private data class PairingIdentity(
        val credential: GoogleTvKeyStore.ClientCredential,
        val certificate: X509Certificate,
    )

    private class PairingAttempt(val device: RegisteredDevice, val socket: SSLSocket) {
        var identity: PairingIdentity? = null
        var watchdogJob: Job? = null
        var cancelled = false

        fun close() {
            watchdogJob?.cancel()
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val PAIRING_PORT = 6467
        private const val PAIRING_CONNECT_TIMEOUT_MILLIS = 3_000
        private const val SESSION_EXPIRY_MILLIS = 60_000L
        private const val PROTOCOL_VERSION = 2L
        private const val SERVICE_NAME = "atvremote"
        private const val CLIENT_NAME = "RGRemote"
        private const val ROLE_INPUT = 1L
        private const val ENCODING_HEXADECIMAL = 3L
        private const val PIN_SYMBOL_LENGTH = 6L
        private const val FIELD_PAIRING_REQUEST_ACK = 11
        private const val FIELD_OPTIONS = 20
        private const val FIELD_CONFIGURATION = 30
        private const val FIELD_CONFIGURATION_ACK = 31
        private const val FIELD_SECRET = 40
        private const val FIELD_SECRET_ACK = 41
    }
}

private fun List<ProtoWire.Field>.hasField(number: Int): Boolean =
    any { it.number == number }
