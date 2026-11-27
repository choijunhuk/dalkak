package app.dalkak.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import app.dalkak.triggers.WifiDelay
import app.dalkak.triggers.WifiNetworkPort

/**
 * Wi-Fi networks through [ConnectivityManager.registerNetworkCallback] (permission `ACCESS_NETWORK_STATE`; no
 * Wi-Fi state or location permission: the network's name is never read). The reports come on [handler].
 */
internal class AndroidWifiPort(context: Context, private val handler: Handler) : WifiNetworkPort {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    // Deprecated since API 31 for apps that want change notices; the watcher has those and only needs the state at its start.
    @Suppress("DEPRECATION")
    override fun current(): Set<Long> = manager.allNetworks.filter { network ->
        val capabilities = manager.getNetworkCapabilities(network)
        // The same capabilities the request below asks for, so a network the callback never reports is not counted here either.
        capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }.map { it.networkHandle }.toSet()

    override fun watch(listener: WifiNetworkPort.Listener): AutoCloseable {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = listener.available(network.networkHandle)
            override fun onLost(network: Network) = listener.lost(network.networkHandle)
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        manager.registerNetworkCallback(request, callback, handler)
        return AutoCloseable { runCatching { manager.unregisterNetworkCallback(callback) } }
    }
}

internal class HandlerWifiDelay(private val handler: Handler) : WifiDelay {
    override fun after(millis: Long, task: () -> Unit): AutoCloseable {
        val runnable = Runnable(task)
        handler.postDelayed(runnable, millis)
        return AutoCloseable { handler.removeCallbacks(runnable) }
    }
}
