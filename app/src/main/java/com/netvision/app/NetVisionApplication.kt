package com.netvision.app

import android.app.Application
import com.netvision.app.database.AppDatabase
import com.netvision.app.repository.DeviceRepository
import com.netvision.app.settings.SettingsRepository
import com.netvision.app.security.DeviceCredentialStore
import com.netvision.app.network.NetworkReachabilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class NetVisionApplication : Application() {
    val database by lazy { AppDatabase.getDatabase(this) }
    val deviceRepository by lazy { DeviceRepository(database.deviceDao(), database.networkRangeDao(), database.deviceFolderDao()) }
    val settingsRepository by lazy { SettingsRepository(this) }
    val deviceCredentialStore by lazy { DeviceCredentialStore(this) }

    // Process-wide reachability engine, independent from screen/ViewModel lifecycles.
    private val monitoringScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reachabilityService by lazy { NetworkReachabilityService(this) }
    private val pingSemaphore = Semaphore(64)
    private val scanRequests = Channel<Unit>(Channel.CONFLATED)
    private val _pausedCentralDeviceIds = MutableStateFlow<Set<String>>(emptySet())
    val pausedCentralDeviceIds = _pausedCentralDeviceIds.asStateFlow()
    private val consecutivePingFailures = ConcurrentHashMap<String, AtomicInteger>()
    private val _vpnAvailable = MutableStateFlow(false)
    val vpnAvailable = _vpnAvailable.asStateFlow()
    @Volatile private var monitoringStarted = false

    companion object {
        private val _foregroundEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val foregroundEvents = _foregroundEvents.asSharedFlow()
        fun notifyAppForegrounded() {
            _foregroundEvents.tryEmit(Unit)
            if (::instance.isInitialized) instance.requestCentralScan()
        }

        lateinit var instance: NetVisionApplication
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        startCentralReachabilityMonitoring()
    }

    private fun startCentralReachabilityMonitoring() {
        if (monitoringStarted) return
        monitoringStarted = true
        scanRequests.trySend(Unit) // Run the first scan immediately after app startup.
        monitoringScope.launch {
            while (isActive) {
                try {
                    val vpnIsAvailable = reachabilityService.isVpnConnected()
                    _vpnAvailable.value = vpnIsAvailable
                    // VPN loss is a network-level outage, not proof that all devices are offline.
                    if (vpnIsAvailable) {
                        val pausedIds = _pausedCentralDeviceIds.value
                        val devices = deviceRepository.getAllDevices().first().filterNot { it.id in pausedIds }
                        coroutineScope {
                            devices.map { device ->
                                async(Dispatchers.IO) {
                                    pingSemaphore.withPermit {
                                        val result = reachabilityService.checkHostReachability(device.ipAddress, timeoutMs = 2000)
                                        if (result.failureReason == "VPN is not connected") return@withPermit
                                        if (result.isReachable) {
                                            consecutivePingFailures.remove(device.id)
                                            deviceRepository.updateDeviceStatus(device.id, true, result.latencyMs.toInt().coerceAtLeast(0))
                                        } else {
                                            val failures = consecutivePingFailures.computeIfAbsent(device.id) { AtomicInteger(0) }.incrementAndGet()
                                            if (failures >= 3) deviceRepository.updateDeviceStatus(device.id, false, 0)
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                } catch (_: Exception) {
                    // Keep the application-wide monitor alive after a transient database/network error.
                }
                // Wait up to 10 seconds, but start immediately when the user requests refresh.
                withTimeoutOrNull(5000L) { scanRequests.receive() }
            }
        }
    }

    /** Enable or pause central ICMP checks for a selected group of managed devices. */
    fun setCentralPingEnabled(deviceIds: Collection<String>, enabled: Boolean) {
        if (deviceIds.isEmpty()) return
        _pausedCentralDeviceIds.value = if (enabled) {
            _pausedCentralDeviceIds.value - deviceIds.toSet()
        } else {
            _pausedCentralDeviceIds.value + deviceIds
        }
        requestCentralScan()
    }

    private fun requestCentralScan() {
        scanRequests.trySend(Unit)
    }
}
