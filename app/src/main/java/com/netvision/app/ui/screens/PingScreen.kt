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
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ChevronRight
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
import com.netvision.app.ui.viewmodels.MonitoringViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withPermit
import java.util.UUID

private data class PingTarget(val id: String, val name: String, val ip: String, val groupId: String, val groupName: String, val managed: Boolean)
private data class PingResult(val online: Boolean = false, val latency: String = "—", val checked: Boolean = false)

private data class PingBatchProgress(
    val active: Boolean = false,
    val stage: String = "idle",
    val completed: Int = 0,
    val total: Int = 0
)

private class ContinuousPingManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val processes = mutableMapOf<String, Process>()
    private var allScanJob: Job? = null
    private val resultsLock = Any()
    private val batchLock = Any()
    private val _results = MutableStateFlow<Map<String, PingResult>>(emptyMap())
    val results = _results.asStateFlow()
    private val _running = MutableStateFlow<Set<String>>(emptySet())
    val running = _running.asStateFlow()
    private val _batchProgress = MutableStateFlow(PingBatchProgress())
    val batchProgress = _batchProgress.asStateFlow()

    private fun setResult(id: String, result: PingResult) { synchronized(resultsLock) { _results.value = _results.value + (id to result) } }

    private suspend fun probeOnce(target: PingTarget, timeoutSeconds: Int = 1): PingResult {
        return withContext(Dispatchers.IO) {
            var process: Process? = null
            try {
                process = ProcessBuilder("ping", "-c", "1", "-W", timeoutSeconds.toString(), target.ip)
                    .redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val finished = process.waitFor((timeoutSeconds + 2).toLong(), java.util.concurrent.TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    PingResult(false, "—", true)
                } else {
                    val time = Regex("time[=<]([0-9.]+)\\s*ms", RegexOption.IGNORE_CASE)
                        .find(output)?.groupValues?.getOrNull(1)
                    val success = process.exitValue() == 0 || output.contains("bytes from", true) || time != null
                    if (success) PingResult(true, time?.let { "$it ms" } ?: "<1 ms", true)
                    else PingResult(false, "—", true)
                }
            } catch (_: Exception) {
                process?.destroyForcibly()
                PingResult(false, "غير مدعوم", true)
            }
        }
    }

    fun start(target: PingTarget) {
        if (jobs[target.id]?.isActive == true) return
        _running.value = _running.value + target.id
        _results.value = _results.value + (target.id to PingResult())
        jobs[target.id] = scope.launch {
            try {
                val process = ProcessBuilder("ping", "-i", "1", "-W", "2", target.ip)
                    .redirectErrorStream(true).start()
                processes[target.id] = process
                val reader = process.inputStream.bufferedReader()
                while (isActive) {
                    val line = reader.readLine() ?: break
                    val time = Regex("time[=<]([0-9.]+)\\s*ms", RegexOption.IGNORE_CASE).find(line)?.groupValues?.getOrNull(1)
                    val success = line.contains("bytes from", true) || time != null
                    if (success) setResult(target.id, PingResult(true, time?.let { "$it ms" } ?: "<1 ms", true))
                    else if (line.contains("unreachable", true) || line.contains("timeout", true) || line.contains("100% packet loss", true))
                        setResult(target.id, PingResult(false, "—", true))
                }
                process.destroy()
            } catch (_: Exception) {
                setResult(target.id, PingResult(false, "غير مدعوم", true))
            }
        }
    }

    fun startAll(targets: List<PingTarget>) {
        stopAll()
        if (targets.isEmpty()) return
        allScanJob = scope.launch {
            val ids = targets.map { it.id }.toSet()
            _running.value = _running.value + ids
            synchronized(resultsLock) { _results.value = _results.value + targets.associate { it.id to PingResult() } }
            val primaryFailed = java.util.Collections.synchronizedList(mutableListOf<PingTarget>())
            val primarySemaphore = kotlinx.coroutines.sync.Semaphore(12)
            val secondarySemaphore = kotlinx.coroutines.sync.Semaphore(6)

            _batchProgress.value = PingBatchProgress(true, "primary", 0, targets.size)
            targets.map { target ->
                async {
                    val result = primarySemaphore.withPermit { probeOnce(target, 1) }
                    if (result.online) setResult(target.id, result)
                    else primaryFailed.add(target)
                    synchronized(batchLock) { _batchProgress.value = _batchProgress.value.copy(completed = _batchProgress.value.completed + 1) }
                }
            }.awaitAll()

            if (primaryFailed.isNotEmpty()) {
                _batchProgress.value = PingBatchProgress(true, "secondary", 0, primaryFailed.size)
                primaryFailed.map { target ->
                    async {
                        val result = secondarySemaphore.withPermit { probeOnce(target, 1) }
                        _results.value = _results.value + (target.id to result)
                        _batchProgress.value = _batchProgress.value.copy(completed = _batchProgress.value.completed + 1)
                    }
                }.awaitAll()
            }

            _batchProgress.value = PingBatchProgress(false, "recovery", 0, primaryFailed.size)
            while (isActive) {
                for (target in primaryFailed) {
                    if (!isActive) break
                    val current = _results.value[target.id]
                    if (current?.online == true) continue
                    val recovered = probeOnce(target, 1)
                    if (recovered.online) _results.value = _results.value + (target.id to recovered)
                    delay(150L)
                }
                delay(1200L)
            }
        }
    }

    fun stop(id: String) {
        jobs.remove(id)?.cancel()
        processes.remove(id)?.destroy()
        _running.value = _running.value - id
        _results.value = _results.value + (id to PingResult())
    }

    fun stopAll() {
        allScanJob?.cancel()
        allScanJob = null
        jobs.keys.toList().forEach { id ->
            jobs.remove(id)?.cancel()
            processes.remove(id)?.destroy()
        }
        _running.value = emptySet()
        _batchProgress.value = PingBatchProgress()
    }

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
    val batchProgress by manager.batchProgress.collectAsState()

    val targets = remember(devices, folders, manual) {
        val folderNames = folders.associate { it.id to it.name }
        devices.map { d -> PingTarget("monitor-${d.id}", d.name, d.ipAddress, d.folderId, folderNames[d.folderId] ?: "أجهزة غير تابعة لبرج", true) } +
            manual.map { PingTarget(it.id, it.name, it.ip, "custom:${it.group}", it.group, false) }
    }
    val visibleTargets = targets.filter { target ->
        searchQuery.isBlank() || target.name.contains(searchQuery, ignoreCase = true) ||
            target.groupName.contains(searchQuery, ignoreCase = true) || target.ip.contains(searchQuery, ignoreCase = true)
    }
    fun targetIsOffline(target: PingTarget): Boolean =
        running.contains(target.id) && (results[target.id]?.let { it.checked && !it.online && it.latency != "غير مدعوم" } == true)
    val offlineTargets = visibleTargets.filter(::targetIsOffline)
    val offlineGrouped = offlineTargets.groupBy { it.groupName }.toSortedMap()
    val allScanProgress = if (batchProgress.total == 0) 0f else batchProgress.completed.toFloat() / batchProgress.total
    val grouped = visibleTargets.groupBy { it.groupId }.toList().sortedWith(compareByDescending<Pair<String, List<PingTarget>>> { it.first in favorites }.thenBy { it.second.firstOrNull()?.groupName ?: "" })

    LaunchedEffect(targets.map { it.groupId }.toSet()) {
        if (!initialCollapseApplied && targets.isNotEmpty()) {
            collapsedGroups = targets.map { it.groupId }.toSet()
            initialCollapseApplied = true
        }
    }

    DisposableEffect(Unit) { onDispose { manager.stopAll() } }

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
                    Text(if (isArabic) "فحص ICMP يدوي — لا يبدأ إلا بأمر منك" else "Manual ICMP only — starts when you ask", color = pingMuted, fontSize = 12.sp)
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
                OutlinedButton(onClick = {
                    manager.startAll(targets)
                }, modifier = Modifier.weight(1f), colors = ButtonDefaults.outlinedButtonColors(contentColor = pingGreen), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(5.dp)); Text(if (isArabic) "تشغيل الكل" else "Start all") }
                OutlinedButton(onClick = {
                    manager.stopAll()
                }, modifier = Modifier.weight(1f), colors = ButtonDefaults.outlinedButtonColors(contentColor = pingRed), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Icon(Icons.Default.Stop, null); Spacer(Modifier.width(5.dp)); Text(if (isArabic) "إيقاف الكل" else "Stop all") }
            }
            if (batchProgress.active) {
                Column(
                    modifier = Modifier.fillMaxWidth().background(pingPanel, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text(if (isArabic) when (batchProgress.stage) { "primary" -> "الفحص الرئيسي"; "secondary" -> "الفحص الثانوي"; else -> "مراقبة الأجهزة غير المتصلة" } else when (batchProgress.stage) { "primary" -> "Primary scan"; "secondary" -> "Secondary scan"; else -> "Offline recovery" }, color = pingText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("${(allScanProgress * 100).toInt()}%", color = pingGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    LinearProgressIndicator(
                        progress = { allScanProgress },
                        modifier = Modifier.fillMaxWidth().height(7.dp),
                        color = pingGreen,
                        trackColor = pingMuted.copy(alpha = 0.22f)
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text(if (isArabic) "تم فحص ${batchProgress.completed} من ${batchProgress.total} جهاز" else "${batchProgress.completed} of ${batchProgress.total} devices checked", color = pingMuted, fontSize = 10.sp)
                        Text(if (isArabic) "متبقي ${(batchProgress.total - batchProgress.completed).coerceAtLeast(0)}" else "${(batchProgress.total - batchProgress.completed).coerceAtLeast(0)} remaining", color = pingMuted, fontSize = 10.sp)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { collapsedGroups = emptySet() }, modifier = Modifier.weight(1f)) { Text(if (isArabic) "توسيع الكل" else "Expand all") }
                OutlinedButton(onClick = { collapsedGroups = grouped.map { it.first }.toSet() }, modifier = Modifier.weight(1f)) { Text(if (isArabic) "طي الكل" else "Collapse all") }
            }
        }
        if (targets.isEmpty()) item { Text(if (isArabic) "لا توجد أجهزة بعد. أضف جهازاً أو أضف أجهزة من قسم المراقبة." else "No devices yet. Add one or save devices in Monitoring.", color = pingMuted) }
        else if (visibleTargets.isEmpty()) item { Text(if (isArabic) "لا توجد نتائج مطابقة للبحث." else "No matching results.", color = pingMuted) }
        if (offlineTargets.isNotEmpty()) {
            item(key = "offline-devices-header") {
                Card(shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, pingRed.copy(alpha = 0.45f)), colors = CardDefaults.cardColors(containerColor = pingPanel)) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Close, contentDescription = null, tint = pingRed, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (isArabic) "الأجهزة غير المتصلة" else "Offline devices", modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, color = pingText, fontSize = 14.sp)
                            Text("${offlineTargets.size}", color = pingRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        offlineGrouped.forEach { (towerName, towerTargets) ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(towerName, fontWeight = FontWeight.SemiBold, color = pingMuted, fontSize = 12.sp)
                                towerTargets.forEach { target ->
                                    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                        Box(Modifier.size(7.dp).background(pingRed, CircleShape))
                                        BoxWithConstraints(Modifier.weight(1f)) {
                                            val fittedSize = (maxWidth.value / (target.name.length.coerceAtLeast(1) * 0.55f)).coerceIn(5f, 14f).sp
                                            Text(target.name, fontWeight = FontWeight.Medium, color = pingText, fontSize = fittedSize, maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        items(grouped, key = { it.first }) { (groupId, groupTargets) ->
            val groupName = groupTargets.first().groupName
            Card(shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, Color(0xFF202020)), colors = CardDefaults.cardColors(containerColor = pingPanel)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        IconButton(
                            onClick = { collapsedGroups = if (groupId in collapsedGroups) collapsedGroups - groupId else collapsedGroups + groupId },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(if (groupId in collapsedGroups) Icons.Default.ChevronRight else Icons.Default.ExpandMore, contentDescription = if (isArabic) "طي أو توسيع المجموعة" else "Collapse or expand group", tint = pingMuted, modifier = Modifier.size(21.dp))
                        }
                        Text(groupName, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 14.sp, color = pingText, maxLines = 1)
                        Text("${groupTargets.size}", color = pingMuted, fontSize = 11.sp)
                        IconButton(
                            onClick = { favorites = if (groupId in favorites) favorites - groupId else favorites + groupId; prefs.edit().putStringSet("favorite_groups", favorites).apply() },
                            modifier = Modifier.size(28.dp)
                        ) { Icon(if (groupId in favorites) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null, tint = if (groupId in favorites) pingYellow else pingMuted, modifier = Modifier.size(17.dp)) }
                        IconButton(onClick = { groupTargets.forEach(manager::start) }, modifier = Modifier.size(29.dp)) {
                            Icon(Icons.Default.PlayArrow, contentDescription = if (isArabic) "تشغيل المجموعة" else "Start group", tint = pingGreen, modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { groupTargets.forEach { manager.stop(it.id) } }, modifier = Modifier.size(29.dp)) {
                            Icon(Icons.Default.Stop, contentDescription = if (isArabic) "إيقاف المجموعة" else "Stop group", tint = pingRed, modifier = Modifier.size(18.dp))
                        }
                    }
                    if (searchQuery.isNotBlank() || groupId !in collapsedGroups) groupTargets.forEach { target ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().background(pingTile, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            val result = results[target.id] ?: PingResult()
                            val isOnline = result.checked && result.online
                            val isOffline = targetIsOffline(target)
                            val latencyText = result.latency
                            Box(Modifier.size(7.dp).background(if (isOnline) pingGreen else if (isOffline) pingRed else pingMuted, CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val fittedSize = (maxWidth.value / (target.name.length.coerceAtLeast(1) * 0.55f)).coerceIn(5f, 14f).sp
                                    Text(target.name, fontWeight = FontWeight.Medium, fontSize = fittedSize, color = pingText, maxLines = 1, softWrap = false)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(target.ip, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp, maxLines = 1)
                                    Text(if (isOffline) (if (isArabic) "غير متصل" else "Offline") else latencyText, color = if (isOnline) pingGreen else if (isOffline) pingRed else pingMuted, fontWeight = FontWeight.SemiBold, fontSize = 10.sp, maxLines = 1)
                                }
                            }
                            if (running.contains(target.id)) {
                                IconButton(onClick = { manager.stop(target.id) }, modifier = Modifier.size(27.dp)) { Icon(Icons.Default.Stop, contentDescription = if (isArabic) "إيقاف Ping" else "Stop Ping", tint = pingRed, modifier = Modifier.size(16.dp)) }
                            } else {
                                IconButton(onClick = { manager.start(target) }, modifier = Modifier.size(27.dp)) { Icon(Icons.Default.PlayArrow, contentDescription = if (isArabic) "تشغيل Ping" else "Start Ping", tint = pingGreen, modifier = Modifier.size(16.dp)) }
                            }
                            if (!target.managed) {
                                TextButton(onClick = {
                                    manager.stop(target.id)
                                    manual = manual.filterNot { it.id == target.id }
                                    saveManual(prefs, manual)
                                }, contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)) { Text(if (isArabic) "حذف" else "Delete", color = MaterialTheme.colorScheme.error, fontSize = 10.sp) }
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
