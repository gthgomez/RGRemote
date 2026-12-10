package com.rgremote.app.discovery

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class GoogleTvNsdLifecycleTest {
    @Test
    fun previousStartFailureAndResolveCannotStopOrOverwriteReplacement() = onMain {
        val backend = FakeNsd()
        val discovery = GoogleTvNsdDiscovery(backend)
        val addresses = mutableListOf<String>()
        val errors = mutableListOf<String>()
        try {
            discovery.start({ addresses += it.ipAddress }, errors::add, errors::add)
            val oldSearch = backend.current
            oldSearch.onServiceFound(service("Den", "192.168.1.10"))
            val oldResolve = backend.resolveCalls.receive()

            discovery.start({ addresses += it.ipAddress }, errors::add, errors::add)
            val latest = backend.current
            oldSearch.onStartDiscoveryFailed("_androidtvremote2._tcp.", 1)
            latest.onServiceFound(service("Den", "192.168.1.20"))
            val latestResolve = backend.resolveCalls.receive()
            oldResolve.onServiceResolved(service("Den", "192.168.1.10"))
            latestResolve.onServiceResolved(service("Den", "192.168.1.20"))
            yield()
            yield()

            assertSame(latest, backend.current)
            assertEquals(listOf("192.168.1.20"), addresses)
            assertEquals(emptyList<String>(), errors)
        } finally {
            discovery.destroy()
        }
    }

    @Test
    fun timedOutAndLostResolutionsCannotPersistLaterResults() = onMain {
        val backend = FakeNsd()
        val discovery = GoogleTvNsdDiscovery(backend, resolveTimeoutMillis = 200)
        val warning = CompletableDeferred<String>()
        val addresses = mutableListOf<String>()
        try {
            discovery.start({ addresses += it.ipAddress }, { error(it) }, { warning.complete(it) })
            backend.current.onServiceFound(service("Lost", "192.168.1.10"))
            val expired = backend.resolveCalls.receive()
            warning.await()
            backend.current.onServiceFound(service("Found", "192.168.1.20"))
            val resolved = backend.resolveCalls.receive()
            expired.onServiceResolved(service("Lost", "192.168.1.10"))
            backend.current.onServiceLost(service("Found", "192.168.1.20"))
            resolved.onServiceResolved(service("Found", "192.168.1.20"))
            yield()
            yield()

            assertFalse(addresses.isNotEmpty())
        } finally {
            discovery.destroy()
        }
    }

    @Test
    fun lostServiceCancelsSuspendedPersistence() = onMain {
        val backend = FakeNsd()
        val discovery = GoogleTvNsdDiscovery(backend)
        val writing = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val canWrite = CompletableDeferred<Unit>()
        try {
            discovery.start({
                writing.complete(Unit)
                try {
                    canWrite.await()
                } finally {
                    if (!canWrite.isCompleted) cancelled.complete(Unit)
                }
            }, { error(it) }, { error(it) })
            val device = service("Den", "192.168.1.20")
            backend.current.onServiceFound(device)
            backend.resolveCalls.receive().onServiceResolved(device)
            writing.await()

            backend.current.onServiceLost(device)
            cancelled.await()

            assertFalse(canWrite.isCompleted)
        } finally {
            discovery.destroy()
        }
    }

    private fun onMain(test: suspend () -> Unit) = runBlocking {
        withContext(Dispatchers.Main) { withTimeout(5_000) { test() } }
    }

    private fun service(name: String, ip: String) = NsdServiceInfo().apply {
        serviceName = name
        serviceType = "_androidtvremote2._tcp"
        host = InetAddress.getByName(ip)
        port = 6466
    }

    private class FakeNsd : GoogleTvNsdPlatform {
        lateinit var current: NsdManager.DiscoveryListener
        val resolveCalls = Channel<NsdManager.ResolveListener>(Channel.UNLIMITED)

        override fun start(listener: NsdManager.DiscoveryListener) { current = listener }
        override fun stop(listener: NsdManager.DiscoveryListener) = Unit
        override fun resolve(service: NsdServiceInfo, listener: NsdManager.ResolveListener) {
            check(resolveCalls.trySend(listener).isSuccess)
        }
        override fun stopResolution(listener: NsdManager.ResolveListener): Boolean = false
    }
}
