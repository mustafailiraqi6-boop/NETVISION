package com.netvision.app

import android.app.Application
import com.netvision.app.database.AppDatabase
import com.netvision.app.repository.DeviceRepository
import com.netvision.app.settings.SettingsRepository
import com.netvision.app.security.DeviceCredentialStore
import com.netvision.app.network.NetworkReachabilityService
import com.netvision.app.models.Manufacturer
import com.netvision.app.models.NetworkDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

data class CentralScanProgress(
    val isRunning: Boolean = false,
    val primaryCompleted: Int = 0,
    val primaryTotal: Int = 0,
    val verificationCompleted: Int = 0,
    val verificationTotal: Int = 0,
    val currentPrimaryIp: String? = null,
    val currentVerificationIp: String? = null,
    val cycleStartedAt: Long = 0L,
    val lastCycleCompletedAt: Long = 0L
)

class NetVisionApplication : Application() {
    val database by lazy { AppDatabase.getDatabase(this) }
    val deviceRepository by lazy { DeviceRepository(database.deviceDao(), database.networkRangeDao(), database.deviceFolderDao()) }
    val settingsRepository by lazy { SettingsRepository(this) }
    val deviceCredentialStore by lazy { DeviceCredentialStore(this) }

    // Process-wide reachability engine, independent from screen/ViewModel lifecycles.
    private val monitoringScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reachabilityService by lazy { NetworkReachabilityService(this) }
    private val primarySemaphore = Semaphore(10)
    private val verificationSemaphore = Semaphore(4)
    private val _vpnAvailable = MutableStateFlow(false)
    val vpnAvailable = _vpnAvailable.asStateFlow()
    private val _pausedPingDeviceIds = MutableStateFlow<Set<String>>(emptySet())
    val pausedPingDeviceIds = _pausedPingDeviceIds.asStateFlow()
    private val _scanProgress = MutableStateFlow(CentralScanProgress())
    val scanProgress = _scanProgress.asStateFlow()
    private val _verifyingDeviceIds = MutableStateFlow<Set<String>>(emptySet())
    val verifyingDeviceIds = _verifyingDeviceIds.asStateFlow()
    private val progressLock = Any()
    private val verifyingIdsLock = Any()
    @Volatile private var monitoringStarted = false

    companion object {
        private val _foregroundEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val foregroundEvents = _foregroundEvents.asSharedFlow()
        fun notifyAppForegrounded() { _foregroundEvents.tryEmit(Unit) }

        lateinit var instance: NetVisionApplication
            private set
    }

    /** Enable or pause central Ping for a selected set of saved devices. */
    fun setCentralPingEnabled(deviceIds: Set<String>, enabled: Boolean) {
        if (deviceIds.isEmpty()) return
        _pausedPingDeviceIds.value = if (enabled) {
            _pausedPingDeviceIds.value - deviceIds
        } else {
            _pausedPingDeviceIds.value + deviceIds
        }
    }

    private fun updateScanProgress(transform: (CentralScanProgress) -> CentralScanProgress) {
        synchronized(progressLock) { _scanProgress.value = transform(_scanProgress.value) }
    }

    private fun addVerifyingDevice(deviceId: String) {
        synchronized(verifyingIdsLock) { _verifyingDeviceIds.value = _verifyingDeviceIds.value + deviceId }
    }

    private fun removeVerifyingDevice(deviceId: String) {
        synchronized(verifyingIdsLock) { _verifyingDeviceIds.value = _verifyingDeviceIds.value - deviceId }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        startCentralReachabilityMonitoring()
    }

    private fun startCentralReachabilityMonitoring() {
        if (monitoringStarted) return
        monitoringStarted = true
        monitoringScope.launch {
            while (isActive) {
                try {
                    val vpnIsAvailable = reachabilityService.isVpnConnected()
                    _vpnAvailable.value = vpnIsAvailable
                    if (vpnIsAvailable) {
                        val pausedIds = _pausedPingDeviceIds.value
                        val devices = deviceRepository.getAllDevices().first()
                            .filterNot { it.id in pausedIds }
                        runCentralScanCycle(devices)
                    } else {
                        _verifyingDeviceIds.value = emptySet()
                        updateScanProgress { it.copy(isRunning = false, currentPrimaryIp = null, currentVerificationIp = null) }
                    }
                } catch (_: Exception) {
                    // Keep the application-wide monitor alive after a transient database/network error.
                    _verifyingDeviceIds.value = emptySet()
                    updateScanProgress { it.copy(isRunning = false, currentPrimaryIp = null, currentVerificationIp = null) }
                }
                // Ten seconds between completed scan cycles; a slow cycle is never overlapped.
                delay(10_000L)
            }
        }
    }

    /**
     * Stage one scans every saved device without waiting for verification.
     * Failed first probes are queued immediately for stage two, whose workers
     * retry only those devices while the primary scan continues.
     */
    private suspend fun runCentralScanCycle(devices: List<NetworkDevice>) = coroutineScope {
        val primaryActive = ConcurrentHashMap.newKeySet<String>()
        val verificationActive = ConcurrentHashMap.newKeySet<String>()
        val verificationQueue = Channel<NetworkDevice>(Channel.UNLIMITED)

        _verifyingDeviceIds.value = emptySet()
        updateScanProgress {
            CentralScanProgress(
                isRunning = true,
                primaryTotal = devices.size,
                cycleStartedAt = System.currentTimeMillis()
            )
        }

        val verificationWorkers = List(4) {
            launch(Dispatchers.IO) {
                for (device in verificationQueue) {
                    verificationActive.add(device.ipAddress)
                    updateScanProgress { it.copy(currentVerificationIp = verificationActive.firstOrNull()) }

                    var confirmedOnline = false
                    var confirmedLatencyMs = 0
                    var vpnLost = false

                    repeat(3) { attempt ->
                        if (!confirmedOnline && !vpnLost) {
                            val result = verificationSemaphore.withPermit {
                                reachabilityService.checkHostReachability(
                                    targetIp = device.ipAddress,
                                    portsToProbe = listOf(80),
                                    timeoutMs = 800,
                                    fallbackPorts = if (device.manufacturer == Manufacturer.MIKROTIK) listOf(8291) else emptyList()
                                )
                            }
                            if (result.failureReason == "VPN is not connected") {
                                vpnLost = true
                            } else if (result.isReachable) {
                                confirmedOnline = true
                                confirmedLatencyMs = result.latencyMs.toInt().coerceAtLeast(0)
                            } else if (attempt < 2) {
                                delay(450L)
                            }
                        }
                    }

                    if (!vpnLost) {
                        if (confirmedOnline) {
                            deviceRepository.updateDeviceStatus(device.id, true, confirmedLatencyMs)
                        } else {
                            deviceRepository.updateDeviceStatus(device.id, false, 0)
                        }
                    }

                    removeVerifyingDevice(device.id)
                    verificationActive.remove(device.ipAddress)
                    updateScanProgress {
                        it.copy(
                            verificationCompleted = it.verificationCompleted + 1,
                            currentVerificationIp = verificationActive.firstOrNull()
                        )
                    }
                }
            }
        }

        devices.map { device ->
            async(Dispatchers.IO) {
                primaryActive.add(device.ipAddress)
                updateScanProgress { it.copy(currentPrimaryIp = primaryActive.firstOrNull()) }

                val result = primarySemaphore.withPermit {
                    reachabilityService.checkHostReachability(
                        targetIp = device.ipAddress,
                        portsToProbe = listOf(80),
                        timeoutMs = 800,
                        fallbackPorts = if (device.manufacturer == Manufacturer.MIKROTIK) listOf(8291) else emptyList()
                    )
                }

                when {
                    result.failureReason == "VPN is not connected" -> Unit
                    result.isReachable -> {
                        deviceRepository.updateDeviceStatus(
                            device.id,
                            true,
                            result.latencyMs.toInt().coerceAtLeast(0)
                        )
                    }
                    else -> {
                        addVerifyingDevice(device.id)
                        updateScanProgress { it.copy(verificationTotal = it.verificationTotal + 1) }
                        verificationQueue.send(device)
                    }
                }

                primaryActive.remove(device.ipAddress)
                updateScanProgress {
                    it.copy(
                        primaryCompleted = it.primaryCompleted + 1,
                        currentPrimaryIp = primaryActive.firstOrNull()
                    )
                }
            }
        }.awaitAll()

        verificationQueue.close()
        verificationWorkers.joinAll()

        _verifyingDeviceIds.value = emptySet()
        updateScanProgress {
            it.copy(
                isRunning = false,
                currentPrimaryIp = null,
                currentVerificationIp = null,
                lastCycleCompletedAt = System.currentTimeMillis()
            )
        }
    }
}
