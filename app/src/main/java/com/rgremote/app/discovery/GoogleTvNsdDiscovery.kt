package com.rgremote.app.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.MainThread
import com.rgremote.app.domain.DeviceType
import com.rgremote.app.domain.RegisteredDevice
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch

@Suppress("DEPRECATION")
class GoogleTvNsdDiscovery internal constructor(
    private val platform: GoogleTvNsdPlatform,
    private val resolveTimeoutMillis: Long = 8_000,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(AndroidGoogleTvNsdPlatform(context))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var current: Search? = null
    private var resolving: Resolution? = null

    @MainThread
    fun start(
        onDevice: suspend (RegisteredDevice) -> Unit,
        onError: (String) -> Unit,
        onWarning: (String) -> Unit,
    ) {
        stop()
        val search = Search(onDevice, onError, onWarning)
        current = search
        try {
            platform.start(search)
        } catch (error: RuntimeException) {
            stop()
            throw error
        }
    }

    @MainThread
    fun stop() {
        val obsolete = current ?: return
        current = null
        obsolete.job.cancel()
        resolving?.takeIf { it.search === obsolete }?.cancel()
        runCatching { platform.stop(obsolete) }
    }

    @MainThread
    fun destroy() {
        stop()
        scope.cancel()
    }

    private inner class Search(
        val onDevice: suspend (RegisteredDevice) -> Unit,
        val onError: (String) -> Unit,
        val onWarning: (String) -> Unit,
    ) : NsdManager.DiscoveryListener {
        val job = SupervisorJob(scope.coroutineContext[Job])
        val pending = linkedMapOf<String, NsdServiceInfo>()
        val saves = mutableMapOf<String, Job>()

        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            scope.launch {
                if (current !== this@Search || !isGoogleTvServiceType(serviceInfo.serviceType)) return@launch
                val name = serviceInfo.serviceName.lowercase(Locale.US)
                if (pending.size >= MAX_QUEUED_SERVICES && name !in pending) return@launch
                if (resolving?.let { it.search === this@Search && it.name == name && !it.obsolete } == true) return@launch
                pending[name] = serviceInfo
                resolveNext()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            scope.launch {
                if (current !== this@Search || !isGoogleTvServiceType(serviceInfo.serviceType)) return@launch
                val name = serviceInfo.serviceName.lowercase(Locale.US)
                pending.remove(name)
                saves.remove(name)?.cancel()
                resolving?.takeIf { it.search === this@Search && it.name == name }?.cancel()
            }
        }

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            scope.launch {
                if (current !== this@Search) return@launch
                stop()
                onError("Google TV search couldn't start (error $errorCode). Try again.")
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
    }

    private fun resolveNext() {
        if (resolving != null) return
        val search = current ?: return
        val next = search.pending.entries.firstOrNull()?.key ?: return
        val service = search.pending.remove(next) ?: return
        val operation = Resolution(search, next)
        resolving = operation
        operation.timeout = scope.launch {
            delay(resolveTimeoutMillis)
            if (resolving !== operation || operation.obsolete) return@launch
            operation.cancel()
            if (current === search) search.onWarning("Google TV search timed out. Search again or add the TV by address.")
        }
        try {
            platform.resolve(service, operation)
        } catch (_: RuntimeException) {
            operation.complete(null, "Couldn't look up a Google TV on this network.")
        }
    }

    private inner class Resolution(val search: Search, val name: String) : NsdManager.ResolveListener {
        var timeout: Job? = null
        var obsolete = false
            private set

        fun cancel() {
            if (obsolete) return
            obsolete = true
            timeout?.cancel()
            if (runCatching { platform.stopResolution(this) }.getOrDefault(false)) {
                timeout = scope.launch {
                    delay(STOP_TIMEOUT_MILLIS)
                    complete(null, null)
                }
            } else {
                // Android's legacy resolver enforces its own single native operation
                // per client. Retire this token even if the callback never arrives.
                complete(null, null)
            }
        }

        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            complete(null, "Couldn't look up a Google TV (error $errorCode).")
        }

        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            complete(serviceInfo, null)
        }

        override fun onResolutionStopped(serviceInfo: NsdServiceInfo) {
            complete(null, null)
        }

        override fun onStopResolutionFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            complete(null, null)
        }

        fun complete(serviceInfo: NsdServiceInfo?, warning: String?) {
            scope.launch {
                if (resolving !== this@Resolution) return@launch
                timeout?.cancel()
                resolving = null
                if (!obsolete && current === search) {
                    if (warning != null) search.onWarning(warning)
                    val device = serviceInfo?.toDevice(name)
                    if (device != null) {
                        search.saves.remove(name)?.cancel()
                        search.saves[name] = scope.launch(search.job) {
                            try {
                                search.onDevice(device)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                if (current === search) search.onWarning("Couldn't save the discovered Google TV.")
                            } finally {
                                if (search.saves[name] === currentCoroutineContext()[Job]) search.saves.remove(name)
                            }
                        }
                    }
                }
                resolveNext()
            }
        }
    }

    private fun NsdServiceInfo.toDevice(name: String): RegisteredDevice? {
        val host = host?.hostAddress ?: return null
        if (port !in 1..65535 || name.isBlank()) return null
        return RegisteredDevice(
            id = "googletv:$name",
            type = DeviceType.GOOGLE_TV,
            ipAddress = host,
            port = port,
            uniqueId = serviceName,
            friendlyName = serviceName,
            lastSeenMillis = clockMillis(),
            hdmiPortMapping = null,
            isOnline = true,
            consecutiveFailures = 0,
        )
    }

    companion object {
        const val SERVICE_TYPE = "_androidtvremote2._tcp."
        private const val STOP_TIMEOUT_MILLIS = 1_000L
        private const val MAX_QUEUED_SERVICES = 32
    }
}

internal fun isGoogleTvServiceType(type: String?): Boolean =
    type?.trim('.')?.equals("_androidtvremote2._tcp", ignoreCase = true) == true

internal interface GoogleTvNsdPlatform {
    fun start(listener: NsdManager.DiscoveryListener)
    fun stop(listener: NsdManager.DiscoveryListener)
    fun resolve(service: NsdServiceInfo, listener: NsdManager.ResolveListener)
    fun stopResolution(listener: NsdManager.ResolveListener): Boolean
}

@Suppress("DEPRECATION")
private class AndroidGoogleTvNsdPlatform(context: Context) : GoogleTvNsdPlatform {
    private val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    override fun start(listener: NsdManager.DiscoveryListener) =
        manager.discoverServices(GoogleTvNsdDiscovery.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)

    override fun stop(listener: NsdManager.DiscoveryListener) = manager.stopServiceDiscovery(listener)

    override fun resolve(service: NsdServiceInfo, listener: NsdManager.ResolveListener) =
        manager.resolveService(service, listener)

    override fun stopResolution(listener: NsdManager.ResolveListener): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) < 7
        ) return false
        manager.stopServiceResolution(listener)
        return true
    }
}
