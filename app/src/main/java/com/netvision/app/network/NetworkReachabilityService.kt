package com.netvision.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

data class ReachabilityResult(
    val targetIp: String,
    val isReachable: Boolean,
    val portTested: Int,
    val latencyMs: Long,
    val failureReason: String? = null
)

class NetworkReachabilityService(private val context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val commonPorts = listOf(80, 443, 8291, 8728, 22, 8080, 8443)

    /** Returns true only when Android currently exposes an active VPN transport. */
    fun isVpnConnected(): Boolean = connectivityManager.allNetworks.any { network ->
        connectivityManager.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    /**
     * Fast TCP reachability probe bound to the active VPN.
     * Try the primary ports first, then device-specific fallback ports.
     * A connection-refused response still proves that the host is reachable.
     */
    suspend fun checkHostReachability(
        targetIp: String,
        portsToProbe: List<Int> = listOf(80),
        timeoutMs: Int = 800,
        fallbackPorts: List<Int> = emptyList()
    ): ReachabilityResult = withContext(Dispatchers.IO) {
        val vpnNetwork = connectivityManager.allNetworks.firstOrNull { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } ?: return@withContext ReachabilityResult(
            targetIp, false, 0, 0, "VPN is not connected"
        )

        val startedAt = System.currentTimeMillis()
        val ports = (portsToProbe + fallbackPorts).distinct().filter { it in 1..65535 }
        if (ports.isEmpty()) {
            return@withContext ReachabilityResult(targetIp, false, 0, 0, "No TCP ports configured")
        }

        var lastFailure = "No configured TCP port responded"
        for (port in ports) {
            try {
                Socket().use { socket ->
                    vpnNetwork.bindSocket(socket)
                    socket.connect(InetSocketAddress(targetIp, port), timeoutMs)
                }
                return@withContext ReachabilityResult(
                    targetIp, true, port,
                    (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                )
            } catch (_: java.net.ConnectException) {
                // A TCP RST (connection refused) confirms the target IP is reachable.
                return@withContext ReachabilityResult(
                    targetIp, true, port,
                    (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                )
            } catch (e: Exception) {
                lastFailure = e.localizedMessage ?: "TCP probe failed on port $port"
            }
        }

        ReachabilityResult(
            targetIp, false, 0, System.currentTimeMillis() - startedAt,
            lastFailure
        )
    }

    suspend fun testReachability(
        targetIp: String,
        port: Int = 80,
        timeoutMs: Int = 1200
    ): ReachabilityResult = withContext(Dispatchers.IO) {
        val vpnNetwork = connectivityManager.allNetworks.firstOrNull { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } ?: return@withContext ReachabilityResult(
            targetIp, false, port, 0, "VPN is not connected"
        )

        val startTime = System.currentTimeMillis()
        try {
            Socket().use { socket ->
                vpnNetwork.bindSocket(socket)
                socket.connect(InetSocketAddress(targetIp, port), timeoutMs)
                ReachabilityResult(
                    targetIp = targetIp,
                    isReachable = true,
                    portTested = port,
                    latencyMs = System.currentTimeMillis() - startTime
                )
            }
        } catch (e: Exception) {
            ReachabilityResult(
                targetIp = targetIp,
                isReachable = false,
                portTested = port,
                latencyMs = System.currentTimeMillis() - startTime,
                failureReason = e.localizedMessage ?: "VPN connection failed"
            )
        }
    }

    suspend fun probeDevicePorts(targetIp: String, timeoutMs: Int = 800): List<Int> =
        withContext(Dispatchers.IO) {
            val vpnNetwork = connectivityManager.allNetworks.firstOrNull { network ->
                connectivityManager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            } ?: return@withContext emptyList()

            val openPorts = mutableListOf<Int>()
            for (port in commonPorts) {
                try {
                    Socket().use { socket ->
                        vpnNetwork.bindSocket(socket)
                        socket.connect(InetSocketAddress(targetIp, port), timeoutMs)
                        openPorts.add(port)
                    }
                } catch (_: Exception) { }
            }
            openPorts
        }
}
