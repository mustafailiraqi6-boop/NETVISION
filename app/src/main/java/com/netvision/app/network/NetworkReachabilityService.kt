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
     * Checks device reachability over the active VPN using TCP.
     * Port 80 is the primary probe; vendor-specific fallback ports are supplied
     * by the caller (8291 for MikroTik). Each port has its own bounded timeout.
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
        var lastFailure: String? = null
        val ports = (portsToProbe + fallbackPorts).filter { it in 1..65535 }.distinct()

        for (port in ports) {
            try {
                Socket().use { socket ->
                    vpnNetwork.bindSocket(socket)
                    socket.connect(InetSocketAddress(targetIp, port), timeoutMs)
                }
                return@withContext ReachabilityResult(
                    targetIp = targetIp,
                    isReachable = true,
                    portTested = port,
                    latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                )
            } catch (e: Exception) {
                lastFailure = e.localizedMessage ?: "TCP connection failed on port $port"
            }
        }

        ReachabilityResult(
            targetIp = targetIp,
            isReachable = false,
            portTested = ports.lastOrNull() ?: 0,
            latencyMs = System.currentTimeMillis() - startedAt,
            failureReason = lastFailure ?: "No configured TCP probe ports"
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
