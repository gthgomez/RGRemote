package com.rgremote.app.roku

import com.rgremote.app.domain.ActiveApp
import com.rgremote.app.domain.CommandDeliveryUncertainException
import com.rgremote.app.domain.IncompatibleTvResponseException
import com.rgremote.app.network.normalizedUnicastMac
import org.xml.sax.SAXException
import com.rgremote.app.domain.UnsupportedTvCommandException
import com.rgremote.app.network.socketOperation
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.rgremote.app.domain.DpadDirection
import com.rgremote.app.domain.RegisteredDevice
import com.rgremote.app.domain.RemoteAdapter
import com.rgremote.app.domain.RemoteCommand
import com.rgremote.app.domain.RokuApp
import com.rgremote.app.domain.RokuDeviceInfo
import com.rgremote.app.domain.VolumeCommand
import com.rgremote.app.network.RokuXmlReaders
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class RokuNetworkAccessException(
    path: String,
    code: Int
) : IOException(
    "Roku refused /$path with HTTP $code. Set Settings > System > Advanced system settings > Control by mobile apps > Network access to Enabled."
)

/**
 * ECP literal-text key for a character, or null when it cannot be typed:
 * alphanumerics go as-is, other printable ASCII is percent-encoded (space
 * becomes %20, not +). Non-ASCII returns null because one Lit_ keypress
 * carries a single byte — multi-byte UTF-8 would garble on the TV.
 */
internal fun rokuLitKey(char: Char): String? =
    when {
        char.code !in ' '.code..'~'.code -> null
        char.isLetterOrDigit() -> "Lit_$char"
        else -> "Lit_" + URLEncoder.encode(char.toString(), "UTF-8").replace("+", "%20")
    }

class RokuEcpClient(
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    private val wakeTimeoutMillis: Int = WAKE_TIMEOUT_MILLIS,
) : RemoteAdapter, RokuEcpGateway {
    override suspend fun send(device: RegisteredDevice, command: RemoteCommand): Result<Unit> =
        sendChecked(device, command) {}

    override suspend fun sendChecked(
        device: RegisteredDevice,
        command: RemoteCommand,
        beforeWrite: suspend () -> Unit,
    ): Result<Unit> =
        try {
            val path = when (command) {
                is RemoteCommand.Dpad -> "keypress/" + command.direction.rokuKey()
                RemoteCommand.Select -> "keypress/Select"
                RemoteCommand.Home, RemoteCommand.PowerOn -> "keypress/Home"
                RemoteCommand.Back -> "keypress/Back"
                RemoteCommand.PlayPause -> "keypress/Play"
                RemoteCommand.Rewind -> "keypress/Rev"
                RemoteCommand.FastForward -> "keypress/Fwd"
                is RemoteCommand.Character -> {
                    val key = rokuLitKey(command.char)
                        ?: throw UnsupportedTvCommandException("Roku can't type this character.")
                    "keypress/$key"
                }
                RemoteCommand.KeyboardEnter -> "keypress/Enter"
                RemoteCommand.KeyboardBackspace -> "keypress/Backspace"
                is RemoteCommand.Volume -> "keypress/" + command.command.rokuKey()
                RemoteCommand.PowerOff -> "keypress/PowerOff"
                RemoteCommand.PowerToggle -> throw UnsupportedTvCommandException("Use Power Off or Wake on this Roku.")
                is RemoteCommand.LaunchApp -> RokuLaunchTarget.parse(command.appIdOrUri).path
                is RemoteCommand.SetInput -> "keypress/" + command.port.rokuKey
            }
            val timeout = if (command == RemoteCommand.PowerOn) wakeTimeoutMillis else timeoutMillis
            post(device, path, timeout, beforeWrite)
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }

    override suspend fun wake(device: RegisteredDevice, beforeBurst: suspend () -> Unit) {
        val payloads = listOfNotNull(device.wifiMac, device.ethernetMac).distinct().mapNotNull(::wakePayload)
        if (payloads.isEmpty()) return
        withContext(Dispatchers.IO) {
            val interfaces = try {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .filter { it.isUp && !it.isLoopback }.flatMap { it.interfaceAddresses }
            } catch (_: java.net.SocketException) {
                emptyList()
            }
            val targets = wakeBroadcastAddresses(device.ipAddress, interfaces.map(InterfaceAddress::toWakeSubnet)).map(InetAddress::getByName)
            var sent = false
            var lastFailure: IOException? = null
            repeat(WAKE_BURSTS) { burst ->
                currentCoroutineContext().ensureActive()
                beforeBurst()
                for (target in targets) {
                    for (payload in payloads) {
                        currentCoroutineContext().ensureActive()
                        try {
                            DatagramSocket().use { socket ->
                                socket.broadcast = true
                                socket.send(DatagramPacket(payload, payload.size, target, 9))
                                socket.send(DatagramPacket(payload, payload.size, target, 7))
                            }
                            sent = true
                        } catch (error: IOException) {
                            lastFailure = error
                        }
                    }
                }
                if (burst < WAKE_BURSTS - 1) delay(WAKE_BURST_SPACING_MILLIS)
            }
            if (!sent) throw (lastFailure ?: IOException("Could not send the wake packet"))
            delay(WAKE_SETTLE_MILLIS)
        }
    }

    override suspend fun queryDeviceInfo(device: RegisteredDevice): RokuDeviceInfo =
        query(device, "query/device-info", RokuXmlReaders::deviceInfo).let { info ->
            info.copy(
                wifiMac = info.wifiMac?.takeIf { normalizedUnicastMac(it) != null },
                ethernetMac = info.ethernetMac?.takeIf { normalizedUnicastMac(it) != null },
            )
        }

    override suspend fun queryActiveApp(device: RegisteredDevice): ActiveApp? =
        query(device, "query/active-app", RokuXmlReaders::activeApp)

    override suspend fun queryApps(device: RegisteredDevice): List<RokuApp> =
        query(device, "query/apps", RokuXmlReaders::apps)

    private suspend fun <T> query(device: RegisteredDevice, path: String, parse: (String) -> T): T =
        withContext(Dispatchers.IO) {
            try {
                parse(get(device, path))
            } catch (error: SAXException) {
                throw IncompatibleTvResponseException(error)
            }
        }

    private suspend fun get(device: RegisteredDevice, path: String): String {
        val connection = (URL("http", device.ipAddress, device.port, "/$path")
            .openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = timeoutMillis
            readTimeout = timeoutMillis
            useCaches = false
        }
        try {
            return socketOperation(timeoutMillis.toLong() * 2, connection::disconnect) {
                val code = connection.responseCode
                if (code !in 200..299) throw rokuHttpException(path, code)
                connection.inputStream.bufferedReader().use { input ->
                    val buffer = CharArray(4096)
                    val body = StringBuilder()
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (body.length + count > MAX_QUERY_CHARS) throw IOException("Roku response was too large")
                        body.append(buffer, 0, count)
                    }
                    body.toString()
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * ECP mutation is a single zero-body request on a fresh connection.
     * Own the write to exclude redirects and connection-level replay.
     */
    private suspend fun post(
        device: RegisteredDevice,
        path: String,
        requestTimeoutMillis: Int,
        beforeWrite: suspend () -> Unit,
    ) {
        val url = URL("http", device.ipAddress, device.port, "/$path")
        val request = ("POST %s HTTP/1.1\r\nHost: %s\r\n" +
            "Connection: close\r\nContent-Length: 0\r\n\r\n")
            .format(url.file, url.authority).toByteArray(Charsets.US_ASCII)
        val socket = Socket()
        try {
            socketOperation(requestTimeoutMillis.toLong(), socket::close) {
                socket.soTimeout = requestTimeoutMillis
                socket.connect(InetSocketAddress(device.ipAddress, device.port), requestTimeoutMillis)
            }
            var started = false
            try {
                socketOperation(requestTimeoutMillis.toLong(), socket::close) {
                    beforeWrite()
                    currentCoroutineContext().ensureActive()
                    val output = socket.getOutputStream()
                    started = true
                    output.write(request)
                    val code = readEcpStatus(socket.getInputStream().buffered())
                    if (code !in 200..299) throw rokuHttpException(path, code)
                }
            } catch (error: IOException) {
                if (!started || error is RokuNetworkAccessException ||
                    (error is RokuHttpRejectionException && error.code in 300..499 && error.code != 408)
                ) throw error
                throw CommandDeliveryUncertainException(error)
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 2_000
        const val WAKE_TIMEOUT_MILLIS = 6_000
        const val WAKE_BURSTS = 3
        const val WAKE_BURST_SPACING_MILLIS = 80L
        const val WAKE_SETTLE_MILLIS = 500L
        private const val MAX_QUERY_CHARS = 1_048_576
    }

    private fun rokuHttpException(path: String, code: Int): IOException =
        if (code == 403 || code == 401) RokuNetworkAccessException(path, code)
        else RokuHttpRejectionException(code)
}

internal class RokuHttpRejectionException(val code: Int) : IOException("Roku returned HTTP $code")

private fun readEcpStatus(input: InputStream): Int {
    var budget = 16_384
    fun line(): String {
        val value = StringBuilder()
        while (budget-- > 0) {
            val byte = input.read()
            if (byte < 0) throw java.io.EOFException("Roku closed before completing its HTTP response")
            if (byte == 13) {
                if (input.read() != 10) throw IOException("Invalid Roku HTTP line ending")
                return value.toString()
            }
            value.append(byte.toChar())
        }
        throw IOException("Roku HTTP response headers were too large")
    }
    while (true) {
        val status = line().split(' ', limit = 3)
        val code = status.getOrNull(1)?.toIntOrNull()
        if (status.first() !in listOf("HTTP/1.0", "HTTP/1.1") || code == null || code !in 100..599) {
            throw IOException("Invalid Roku HTTP status")
        }
        while (line().isNotEmpty()) { /* Skip bounded headers. */ }
        if (code >= 200 || code == 101) return code
    }
}

private fun DpadDirection.rokuKey(): String =
    when (this) {
        DpadDirection.UP -> "Up"
        DpadDirection.DOWN -> "Down"
        DpadDirection.LEFT -> "Left"
        DpadDirection.RIGHT -> "Right"
    }

private fun VolumeCommand.rokuKey(): String =
    when (this) {
        VolumeCommand.UP -> "VolumeUp"
        VolumeCommand.DOWN -> "VolumeDown"
        VolumeCommand.MUTE -> "VolumeMute"
    }

internal fun wakePayload(macAddress: String): ByteArray? {
    val hex = normalizedUnicastMac(macAddress) ?: return null
    val mac = ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    return ByteArray(102) { index -> if (index < 6) 0xff.toByte() else mac[(index - 6) % 6] }
}

internal data class WakeSubnet(val address: String?, val prefix: Int, val broadcast: String?)

private fun InterfaceAddress.toWakeSubnet() =
    WakeSubnet(address.hostAddress, networkPrefixLength.toInt(), broadcast?.hostAddress)

internal fun wakeBroadcastAddresses(deviceIp: String?, interfaces: List<WakeSubnet> = emptyList()): List<String> {
    val target = ipv4Number(deviceIp)
    return buildList {
        add("255.255.255.255")
        if (target != null) {
            for (address in interfaces) {
                val local = ipv4Number(address.address) ?: continue
                val prefix = address.prefix
                if (prefix !in 1..30 || (local xor target) ushr (32 - prefix) != 0L) continue
                address.broadcast?.let(::add)
            }
        }
    }.distinct()
}

private fun ipv4Number(ip: String?): Long? {
    val parts = ip?.trim()?.split('.') ?: return null
    if (parts.size != 4) return null
    var value = 0L
    for (part in parts) {
        val octet = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        value = (value shl 8) or octet.toLong()
    }
    return value
}
