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
     * ICMP reachability probe using the same Android system ping command
     * as the manual Ping screen. A single echo request is sent per probe.
     * The central monitor calls this method for primary, verification,
     * and offline-recovery checks.
     */
    suspend fun checkHostReachability(
        targetIp: String,
        portsToProbe: List<Int> = listOf(80),
        timeoutMs: Int = 800,
        fallbackPorts: List<Int> = emptyList()
    ): ReachabilityResult = withContext(Dispatchers.IO) {
        val hasVpn = connectivityManager.allNetworks.any { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        if (!hasVpn) {
            return@withContext ReachabilityResult(
                targetIp, false, 0, 0, "VPN is not connected"
            )
        }

        val startedAt = System.currentTimeMillis()
        var process: Process? = null
        try {
            // Match the manual Ping screen's ICMP behavior and 2-second reply window.
            process = ProcessBuilder(
                "ping", "-c", "1", "-W", "2", targetIp
            ).redirectErrorStream(true).start()

            val finished = process.waitFor(2500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext ReachabilityResult(
                    targetIp, false, 0,
                    System.currentTimeMillis() - startedAt,
                    "ICMP ping timed out"
                )
            }

            val output = process.inputStream.bufferedReader().use { it.readText() }
            val latency = Regex("time[=<]([0-9.]+)\\s*ms", RegexOption.IGNORE_CASE)
                .find(output)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toLong()
            val receivedReply = process.exitValue() == 0 &&
                (output.contains("bytes from", ignoreCase = true) || latency != null)

            if (receivedReply) {
                ReachabilityResult(
                    targetIp = targetIp,
                    isReachable = true,
                    portTested = 0,
                    latencyMs = latency ?: (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                )
            } else {
                ReachabilityResult(
                    targetIp = targetIp,
                    isReachable = false,
                    portTested = 0,
                    latencyMs = System.currentTimeMillis() - startedAt,
                    failureReason = output.lineSequence().lastOrNull { it.isNotBlank() }
                        ?: "No ICMP echo reply"
                )
            }
        } catch (e: Exception) {
            process?.destroyForcibly()
            ReachabilityResult(
                targetIp = targetIp,
                isReachable = false,
                portTested = 0,
                latencyMs = System.currentTimeMillis() - startedAt,
                failureReason = e.localizedMessage ?: "ICMP ping failed"
            )
        }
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
