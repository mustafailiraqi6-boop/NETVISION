package com.netvision.app.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netvision.app.models.NetworkDevice
import com.netvision.app.NetVisionApplication
import com.netvision.app.ui.viewmodels.MonitoringViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

private data class PingTarget(val id: String, val name: String, val ip: String, val groupId: String, val groupName: String, val managed: Boolean)
private data class PingResult(val online: Boolean = false, val latency: String = "—", val checked: Boolean = false)

private class ContinuousPingManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val processes = mutableMapOf<String, Process>()
    private val _results = MutableStateFlow<Map<String, PingResult>>(emptyMap())
    val results = _results.asStateFlow()
    private val _running = MutableStateFlow<Set<String>>(emptySet())
    val running = _running.asStateFlow()

    fun start(target: PingTarget) {
        if (jobs[target.id]?.isActive == true) return
        _running.value = _running.value + target.id
        _results.value = _results.value + (target.id to PingResult())
        jobs[target.id] = scope.launch {
            try {
                val process = ProcessBuilder("ping", "-i", "1", "-W", "2", target.ip).redirectErrorStream(true).start()
                processes[target.id] = process
                val reader = process.inputStream.bufferedReader()
                while (isActive) {
                    val line = withContext(Dispatchers.IO) { reader.readLine() } ?: break
                    val time = Regex("time[=<]([0-9.]+)\\s*ms", RegexOption.IGNORE_CASE).find(line)?.groupValues?.getOrNull(1)
                    val success = line.contains("bytes from", true) || time != null
                    if (success) {
                        _results.value = _results.value + (target.id to PingResult(true, time?.let { "$it ms" } ?: "<1 ms", true))
                    } else if (line.contains("unreachable", true) || line.contains("timeout", true) || line.contains("100% packet loss", true)) {
                        _results.value = _results.value + (target.id to PingResult(false, "—", true))
                    }
                }
                process.destroy()
            } catch (_: Exception) {
                _results.value = _results.value + (target.id to PingResult(false, "غير مدعوم", true))
            }
        }
    }

    fun stop(id: String) {
        jobs.remove(id)?.cancel()
        processes.remove(id)?.destroy()
        _running.value = _running.value - id
        _results.value = _results.value + (id to PingResult())
    }
    fun stopAll() { jobs.keys.toList().forEach(::stop) }
    fun isRunning(id: String) = jobs[id]?.isActive == true
}

private data class ManualPingDevice(val id: String, val name: String, val ip: String, val group: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PingScreen(isArabic: Boolean, viewModel: MonitoringViewModel) {
    val context = LocalContext.current
    val pingBackground = MaterialTheme.colorScheme.background
    val pingPanel = MaterialTheme.colorScheme.surface
    val pingTile = MaterialTheme.colorScheme.surfaceVariant
    val pingGreen = MaterialTheme.colorScheme.primary
    val pingRed = MaterialTheme.colorScheme.error
    val pingYellow = MaterialTheme.colorScheme.tertiary
    val pingText = MaterialTheme.colorScheme.onSurface
    val pingMuted = MaterialTheme.colorScheme.onSurfaceVariant
    val devices by viewModel.savedDevices.collectAsState()
    val folders by viewModel.savedFolders.collectAsState()
    val manager = remember { ContinuousPingManager() }
    val results by manager.results.collectAsState()
    val running by manager.running.collectAsState()
    val pausedCentralIds by NetVisionApplication.instance.pausedCentralDeviceIds.collectAsState()
    var collapsedGroups by remember { mutableStateOf(setOf<String>()) }
    var searchQuery by remember { mutableStateOf("") }
    var initialCollapseApplied by remember { mutableStateOf(false) }
    val prefs = remember { context.getSharedPreferences("netvision_ping", Context.MODE_PRIVATE) }
    var manual by remember { mutableStateOf(loadManual(prefs)) }
    var favorites by remember { mutableStateOf(prefs.getStringSet("favorite_groups", emptySet())?.toSet() ?: emptySet()) }
    var showAdd by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var ip by remember { mutableStateOf("") }
    var group by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }

    val targets = remember(devices, folders, manual) {
        val folderNames = folders.associate { it.id to it.name }
        devices.map { d -> PingTarget("monitor-${d.id}", d.name, d.ipAddress, d.folderId, folderNames[d.folderId] ?: "أجهزة غير تابعة لبرج", true) } +
            manual.map { PingTarget(it.id, it.name, it.ip, "custom:${it.group}", it.group, false) }
    }
    val visibleTargets = targets.filter { target ->
        searchQuery.isBlank() || target.name.contains(searchQuery, ignoreCase = true) ||
            target.groupName.contains(searchQuery, ignoreCase = true) || target.ip.contains(searchQuery, ignoreCase = true)
    }
    fun managedDevice(target: PingTarget) = if (target.managed) devices.firstOrNull { target.id == "monitor-${it.id}" } else null
    fun targetIsOffline(target: PingTarget): Boolean {
        val device = managedDevice(target)
        return if (device != null) device.lastPingTimestamp > 0L && device.status == com.netvision.app.models.DeviceStatus.OFFLINE
        else running.contains(target.id) && (results[target.id]?.let { it.checked && !it.online && it.latency != "غير مدعوم" } == true)
    }
    val offlineTargets = visibleTargets.filter(::targetIsOffline)
    val offlineIds = offlineTargets.map { it.id }.toSet()
    val grouped = visibleTargets.filterNot { it.id in offlineIds }.groupBy { it.groupId }.toList().sortedWith(compareByDescending<Pair<String, List<PingTarget>>> { it.first in favorites }.thenBy { it.second.firstOrNull()?.groupName ?: "" })

    LaunchedEffect(targets.map { it.groupId }.toSet()) {
        if (!initialCollapseApplied && targets.isNotEmpty()) {
            collapsedGroups = targets.map { it.groupId }.toSet() + "__offline__"
            initialCollapseApplied = true
        }
    }

    DisposableEffect(Unit) { onDispose { targets.filterNot { it.managed }.forEach { manager.stop(it.id) } } }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text(if (editingId == null) { if (isArabic) "إضافة جهاز إلى Ping" else "Add Ping device" } else { if (isArabic) "تعديل الجهاز" else "Edit device" }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text(if (isArabic) "اسم الجهاز" else "Device name") }, singleLine = true)
                    OutlinedTextField(ip, { ip = it }, label = { Text("IP Address") }, singleLine = true)
                    OutlinedTextField(group, { group = it }, label = { Text(if (isArabic) "المجموعة / البرج" else "Group / Tower") }, singleLine = true)
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = {
                val cleanIp = ip.trim()
                val valid = cleanIp.split(".").size == 4 && cleanIp.split(".").all { it.toIntOrNull()?.let { value -> value in 0..255 } == true }
                when {
                    name.isBlank() || group.isBlank() || !valid -> error = if (isArabic) "تأكد من الاسم والمجموعة وعنوان IP" else "Enter a valid name, group and IPv4 address"
                    targets.any { it.id != editingId && it.ip.equals(cleanIp, true) } -> error = if (isArabic) "عنوان IP موجود مسبقاً" else "This IP already exists"
                    else -> {
                        manual = manual + ManualPingDevice(UUID.randomUUID().toString(), name.trim(), cleanIp, group.trim())
                        saveManual(prefs, manual)
                        name = ""; ip = ""; group = ""; error = ""; showAdd = false
                    }
                }
            }) { Text(if (editingId == null) { if (isArabic) "إضافة" else "Add" } else { if (isArabic) "حفظ" else "Save" }) } },
            dismissButton = { TextButton(onClick = { showAdd = false; editingId = null; error = "" }) { Text(if (isArabic) "إلغاء" else "Cancel") } }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(pingBackground).padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(if (isArabic) "اختبار Ping المباشر" else "Live Ping", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = pingText)
                    Text(if (isArabic) "فحص مستمر للأجهزة وزمن الاستجابة" else "Continuous ICMP reachability and latency", color = pingMuted, fontSize = 12.sp)
                }
                Button(onClick = { editingId = null; name = ""; ip = ""; group = ""; showAdd = true }, colors = ButtonDefaults.buttonColors(containerColor = pingGreen, contentColor = pingText)) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(4.dp)); Text(if (isArabic) "إضافة" else "Add") }
            }
        }
        item {
            OutlinedTextField(
                value = searchQuery, onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(if (isArabic) "ابحث عن اسم البرج أو السكتر..." else "Search tower or sector...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = pingGreen) },
                trailingIcon = { if (searchQuery.isNotEmpty()) IconButton(onClick = { searchQuery = "" }) { Icon(Icons.Default.Close, contentDescription = if (isArabic) "مسح البحث" else "Clear search") } }
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { targets.filterNot { it.managed }.forEach(manager::start) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = pingGreen, contentColor = pingText)) { Icon(Icons.Default.PlayArrow, null); Text(if (isArabic) "تشغيل الكل" else "Start all") }
                Button(onClick = { manager.stopAll() }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = pingRed, contentColor = pingText)) { Icon(Icons.Default.Stop, null); Text(if (isArabic) "إيقاف الكل" else "Stop all") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { collapsedGroups = emptySet() }, modifier = Modifier.weight(1f)) { Text(if (isArabic) "توسيع الكل" else "Expand all") }
                OutlinedButton(onClick = { collapsedGroups = (grouped.map { it.first } + if (offlineTargets.isNotEmpty()) listOf("__offline__") else emptyList()).toSet() }, modifier = Modifier.weight(1f)) { Text(if (isArabic) "طي الكل" else "Collapse all") }
            }
        }
        if (targets.isEmpty()) item { Text(if (isArabic) "لا توجد أجهزة بعد. أضف جهازاً أو أضف أجهزة من قسم المراقبة." else "No devices yet. Add one or save devices in Monitoring.", color = pingMuted) }
        else if (visibleTargets.isEmpty()) item { Text(if (isArabic) "لا توجد نتائج مطابقة للبحث." else "No matching results.", color = pingMuted) }
        if (offlineTargets.isNotEmpty()) item(key = "__offline__") {
            Card(shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, pingRed.copy(alpha = 0.55f)), colors = CardDefaults.cardColors(containerColor = pingPanel)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (isArabic) "الأجهزة غير المتصلة" else "Offline devices", modifier = Modifier.weight(1f), color = pingRed, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text(offlineTargets.size.toString(), color = pingMuted, fontSize = 12.sp)
                        TextButton(onClick = { collapsedGroups = if ("__offline__" in collapsedGroups) collapsedGroups - "__offline__" else collapsedGroups + "__offline__" }) { Text(if ("__offline__" in collapsedGroups) (if (isArabic) "توسيع" else "Expand") else (if (isArabic) "طي" else "Collapse")) }
                    }
                    if (searchQuery.isNotBlank() || "__offline__" !in collapsedGroups) offlineTargets.forEach { target ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().background(pingTile, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp)) {
                            Box(Modifier.size(10.dp).background(pingRed, CircleShape))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(target.name, fontWeight = FontWeight.Medium, fontSize = 14.sp, color = pingText)
                                Text("${target.ip} • ${target.groupName}", color = pingMuted, fontSize = 11.sp)
                            }
                            Text(if (isArabic) "غير متصل" else "Offline", color = pingRed, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            if (!target.managed) TextButton(onClick = {
                                manager.stop(target.id)
                                manual = manual.filterNot { it.id == target.id }
                                saveManual(prefs, manual)
                            }) { Text(if (isArabic) "حذف" else "Delete", color = pingRed, fontSize = 11.sp) }
                        }
                    }
                }
            }
        }
        items(grouped, key = { it.first }) { (groupId, groupTargets) ->
            val groupName = groupTargets.first().groupName
            Card(shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, Color(0xFF202020)), colors = CardDefaults.cardColors(containerColor = pingPanel)) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = {
                            favorites = if (groupId in favorites) favorites - groupId else favorites + groupId
                            prefs.edit().putStringSet("favorite_groups", favorites).apply()
                        }) { Icon(if (groupId in favorites) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null, tint = if (groupId in favorites) pingYellow else pingMuted) }
                        Text(groupName, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 16.sp, color = pingText)
                        Text("${groupTargets.size}", color = pingMuted, fontSize = 12.sp)
                        TextButton(onClick = { collapsedGroups = if (groupId in collapsedGroups) collapsedGroups - groupId else collapsedGroups + groupId }) { Text(if (groupId in collapsedGroups) (if (isArabic) "توسيع" else "Expand") else (if (isArabic) "طي" else "Collapse")) }
                    }
                    val managedGroupIds = groupTargets.filter { it.managed }.map { it.id.removePrefix("monitor-") }
                    val groupPingPaused = managedGroupIds.isNotEmpty() && managedGroupIds.all { it in pausedCentralIds }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = {
                                val managedIds = groupTargets.filter { it.managed }
                                    .map { it.id.removePrefix("monitor-") }.toSet()
                                NetVisionApplication.instance.setCentralPingEnabled(managedIds, true)
                                groupTargets.filterNot { it.managed }.forEach(manager::start)
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = pingGreen, contentColor = pingText)
                        ) {
                            Icon(Icons.Default.PlayArrow, null)
                            Text(if (isArabic) { if (groupPingPaused) "استئناف Ping للمجموعة" else "تشغيل Ping للمجموعة" } else { if (groupPingPaused) "Resume group Ping" else "Start group Ping" })
                        }
                        Button(
                            onClick = {
                                val managedIds = groupTargets.filter { it.managed }
                                    .map { it.id.removePrefix("monitor-") }.toSet()
                                NetVisionApplication.instance.setCentralPingEnabled(managedIds, false)
                                groupTargets.filterNot { it.managed }.forEach { manager.stop(it.id) }
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = pingRed, contentColor = pingText)
                        ) {
                            Icon(Icons.Default.Stop, null)
                            Text(if (isArabic) "إيقاف Ping للمجموعة" else "Stop group Ping")
                        }
                    }
                    if (searchQuery.isNotBlank() || groupId !in collapsedGroups) groupTargets.forEach { target ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().background(pingTile, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 12.dp)) {
                            val result = results[target.id] ?: PingResult()
                            val managed = managedDevice(target)
                            val isOnline = if (managed != null) managed.lastPingTimestamp > 0L && managed.status == com.netvision.app.models.DeviceStatus.ONLINE else result.online
                            val isOffline = targetIsOffline(target)
                            val latencyText = if (managed != null) managed.metrics.pingLatencyMs.takeIf { isOnline && it > 0 }?.let { "${it} ms" } ?: "—" else result.latency
                            Box(Modifier.size(10.dp).background(if (isOnline) pingGreen else if (isOffline) pingRed else pingMuted, CircleShape))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(target.name, fontWeight = FontWeight.Medium, fontSize = 14.sp, color = pingText)
                                Text(target.ip, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                            Text(if (isOffline) (if (isArabic) "غير متصل" else "Offline") else latencyText, color = if (isOnline) pingGreen else if (isOffline) pingRed else pingMuted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            if (!target.managed) {
                                TextButton(onClick = {
                                    manager.stop(target.id)
                                    manual = manual.filterNot { it.id == target.id }
                                    saveManual(prefs, manual)
                                }) { Text(if (isArabic) "حذف" else "Delete", color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun loadManual(prefs: android.content.SharedPreferences): List<ManualPingDevice> =
    prefs.getString("manual_devices", "").orEmpty().lines().mapNotNull { line ->
        val p = line.split('|')
        if (p.size == 4) ManualPingDevice(p[0], p[1], p[2], p[3]) else null
    }

private fun saveManual(prefs: android.content.SharedPreferences, devices: List<ManualPingDevice>) {
    prefs.edit().putString("manual_devices", devices.joinToString("\n") { "${it.id}|${it.name.replace("|", "")}|${it.ip}|${it.group.replace("|", "")}" }).apply()
}
