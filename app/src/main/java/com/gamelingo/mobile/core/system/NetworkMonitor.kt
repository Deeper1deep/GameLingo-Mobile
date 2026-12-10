package com.gamelingo.mobile.core.system

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Read-only view of the device's internet connectivity, for the status UI. */
@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)

    fun isOnlineNow(): Boolean {
        val manager = connectivityManager ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return hasInternet(capabilities)
    }

    /** Emits the current state first, then every change. */
    val isOnline: Flow<Boolean> = callbackFlow {
        val manager = connectivityManager
        if (manager == null) {
            trySend(false)
            awaitClose { }
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(isOnlineNow())
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                trySend(hasInternet(networkCapabilities))
            }

            override fun onLost(network: Network) {
                // The lost network may already have been replaced as the
                // default; report the current default, not a stale false.
                trySend(isOnlineNow())
            }

            override fun onUnavailable() {
                trySend(false)
            }
        }
        trySend(isOnlineNow())
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    private fun hasInternet(capabilities: NetworkCapabilities): Boolean =
        isValidatedInternet(
            hasInternetCapability = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            hasValidatedCapability = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )

    companion object {
        /**
         * INTERNET alone only says the network claims to offer internet
         * (a captive portal or a dead uplink still claims it). VALIDATED is
         * the system's own probe succeeding, so require both before the UI
         * promises the online engine can work.
         */
        internal fun isValidatedInternet(
            hasInternetCapability: Boolean,
            hasValidatedCapability: Boolean,
        ): Boolean = hasInternetCapability && hasValidatedCapability
    }
}
