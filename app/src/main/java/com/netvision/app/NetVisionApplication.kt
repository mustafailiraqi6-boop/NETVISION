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
import kotlinx.coroutines.flow.collect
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
    val offlineQueueCount: Int = 0,
    val currentRecoveryIp: String? = null,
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

    private sealed interface MonitoringCommand {
        data object FullRefresh : MonitoringCommand
        data class NewDevices(val ids: Set<String>) : MonitoringCommand
    }

    private fun startCentralReachabilityMonitoring() {
        if (monitoringStarted) return
        monitoringStarted = true
        monitoringScope.launch {
            val commands = Channel<MonitoringCommand>(Channel.UNLIMITED)

            launch {
                foregroundEvents.collect { commands.send(MonitoringCommand.FullRefresh) }
            }

            launch {
                var firstSnapshot = true
                var knownIds = emptySet<String>()
                deviceRepository.getAllDevices().collect { devices ->
                    val currentIds = devices.map { it.id }.toSet()
                    if (firstSnapshot) {
                        firstSnapshot = false
                        commands.send(MonitoringCommand.FullRefresh)
                    } else {
                        val addedIds = currentIds - knownIds
                        if (addedIds.isNotEmpty()) commands.send(MonitoringCommand.NewDevices(addedIds))
                    }
                    knownIds = currentIds
                }
            }

            var pendingCommand: MonitoringCommand? = null
            while (isActive) {
                val command = pendingCommand ?: commands.receive()
                pendingCommand = null

                try {
                    val vpnIsAvailable = reachabilityService.isVpnConnected()
                    _vpnAvailable.value = vpnIsAvailable
                    if (!vpnIsAvailable) {
                        _verifyingDeviceIds.value = emptySet()
                        updateScanProgress { it.copy(isRunning = false, currentPrimaryIp = null, currentVerificationIp = null, currentRecoveryIp = null) }
                        delay(1000L)
                        pendingCommand = command
                        continue
                    }

                    val pausedIds = _pausedPingDeviceIds.value
                    val allDevices = deviceRepository.getAllDevices().first()
                    val targets = when (command) {
                        MonitoringCommand.FullRefresh -> allDevices
                        is MonitoringCommand.NewDevices -> allDevices.filter { it.id in command.ids }
                    }.filterNot { it.id in pausedIds }

                    if (targets.isNotEmpty()) runCentralScanCycle(targets)
                    pendingCommand = runOfflineRecoveryQueue(commands)
                } catch (_: Exception) {
                    _verifyingDeviceIds.value = emptySet()
                    updateScanProgress { it.copy(isRunning = false, currentPrimaryIp = null, currentVerificationIp = null, currentRecoveryIp = null) }
                    delay(500L)
                }
            }
        }
    }

    /**
     * Runs one explicit initial/full refresh. Devices that fail the first probe
     * receive three bounded verification attempts before being marked OFFLINE.
     */
    private suspend fun runCentralScanCycle(devices: List<NetworkDevice>) = coroutineScope {
        val primaryActive = ConcurrentHashMap.newKeySet<String>()
        val verificationActive = ConcurrentHashMap.newKeySet<String>()
        val verificationQueue = Channel<NetworkDevice>(Channel.UNLIMITED)

        synchronized(verifyingIdsLock) { _verifyingDeviceIds.value = emptySet() }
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

                    if (!vpnLost) deviceRepository.updateDeviceStatus(device.id, confirmedOnline, confirmedLatencyMs)

                    removeVerifyingDevice(device.id)
                    verificationActive.remove(device.ipAddress)
                    updateScanProgress {
                        it.copy(
                            verificationCompleted = (it.verificationCompleted + 1).coerceAtMost(it.verificationTotal),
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
                    result.isReachable -> deviceRepository.updateDeviceStatus(
                        device.id, true, result.latencyMs.toInt().coerceAtLeast(0)
                    )
                    else -> {
                        addVerifyingDevice(device.id)
                        updateScanProgress { it.copy(verificationTotal = it.verificationTotal + 1) }
                        verificationQueue.send(device)
                    }
                }

                primaryActive.remove(device.ipAddress)
                updateScanProgress {
                    it.copy(primaryCompleted = (it.primaryCompleted + 1).coerceAtMost(it.primaryTotal), currentPrimaryIp = primaryActive.firstOrNull())
                }
            }
        }.awaitAll()

        verificationQueue.close()
        verificationWorkers.joinAll()

        synchronized(verifyingIdsLock) { _verifyingDeviceIds.value = emptySet() }
        updateScanProgress {
            it.copy(
                isRunning = false,
                currentPrimaryIp = null,
                currentVerificationIp = null,
                lastCycleCompletedAt = System.currentTimeMillis()
            )
        }
    }

    /**
     * Continuously checks only confirmed OFFLINE devices in a sequential
     * round-robin queue. ONLINE devices are never polled here. A user refresh
     * or newly added device interrupts the queue immediately.
     */
    private suspend fun runOfflineRecoveryQueue(
        commands: Channel<MonitoringCommand>
    ): MonitoringCommand {
        while (isActive) {
            val vpnIsAvailable = reachabilityService.isVpnConnected()
            _vpnAvailable.value = vpnIsAvailable
            if (!vpnIsAvailable) {
                updateScanProgress { it.copy(currentRecoveryIp = null, offlineQueueCount = 0) }
                delay(1000L)
                continue
            }

            val pausedIds = _pausedPingDeviceIds.value
            val offlineDevices = deviceRepository.getAllDevices().first()
                .filter { it.status == com.netvision.app.models.DeviceStatus.OFFLINE && it.id !in pausedIds }
                .sortedBy { it.name.lowercase() }

            updateScanProgress { it.copy(offlineQueueCount = offlineDevices.size) }
            if (offlineDevices.isEmpty()) {
                updateScanProgress { it.copy(currentRecoveryIp = null, offlineQueueCount = 0) }
                return commands.receive()
            }

            for (device in offlineDevices) {
                commands.tryReceive().getOrNull()?.let { return it }

                val stillSaved = deviceRepository.getDeviceById(device.id) ?: continue
                if (stillSaved.status != com.netvision.app.models.DeviceStatus.OFFLINE ||
                    device.id in _pausedPingDeviceIds.value
                ) continue

                updateScanProgress { it.copy(currentRecoveryIp = device.ipAddress, offlineQueueCount = offlineDevices.size) }
                val result = reachabilityService.checkHostReachability(
                    targetIp = device.ipAddress,
                    portsToProbe = listOf(80),
                    timeoutMs = 800,
                    fallbackPorts = if (device.manufacturer == Manufacturer.MIKROTIK) listOf(8291) else emptyList()
                )

                if (result.failureReason == "VPN is not connected") {
                    updateScanProgress { it.copy(currentRecoveryIp = null) }
                    break
                }
                if (result.isReachable) {
                    deviceRepository.updateDeviceStatus(device.id, true, result.latencyMs.toInt().coerceAtLeast(0))
                }

                commands.tryReceive().getOrNull()?.let { return it }
                delay(200L)
            }
        }
        return commands.receive()
    }

}
