package dev.fit3.koreader

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class BondedDeviceItem(val name: String, val address: String)

class MainActivity : ComponentActivity() {
    private var batteryOptExempt by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshBatteryOptState()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                KoReaderBridgeApp(
                    batteryOptExempt = batteryOptExempt,
                    onRequestBatteryOptExempt = { requestIgnoreBatteryOptimizations() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryOptState()
    }

    private fun refreshBatteryOptState() {
        val pm = getSystemService(PowerManager::class.java)
        batteryOptExempt = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KoReaderBridgeApp(
    batteryOptExempt: Boolean,
    onRequestBatteryOptExempt: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui by BridgeState.state.collectAsState()

    val initialCfg = remember { AppPrefs.load(context) }
    var host by remember { mutableStateOf(initialCfg.host) }
    var portText by remember { mutableStateOf(initialCfg.port.toString()) }
    var nextPath by remember { mutableStateOf(initialCfg.nextPath) }
    var prevPath by remember { mutableStateOf(initialCfg.prevPath) }
    var lightPath by remember { mutableStateOf(initialCfg.lightPath) }
    var showAdvanced by remember { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf<String?>(null) }
    var isScanning by remember { mutableStateOf(false) }
    var scanStatus by remember { mutableStateOf<String?>(null) }
    var discoveredHosts by remember { mutableStateOf<List<KoReaderDiscovery.FoundHost>>(emptyList()) }

    LaunchedEffect(ui.discoveredHost) {
        val found = ui.discoveredHost
        if (!found.isNullOrBlank() && found != host) {
            host = found
            saveMessage = "Tự cập nhật IP: $found"
        }
    }

    var selectedAddress by remember { mutableStateOf(initialCfg.deviceAddress) }
    var selectedName by remember { mutableStateOf(initialCfg.deviceName) }
    var showDevicePicker by remember { mutableStateOf(false) }
    var bondedDevices by remember { mutableStateOf<List<BondedDeviceItem>>(emptyList()) }
    var pendingStart by remember { mutableStateOf(false) }
    var permissionError by remember { mutableStateOf<String?>(null) }

    fun hasBlePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun loadBondedDevices(): List<BondedDeviceItem> {
        if (!hasBlePermission()) return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        val list = try {
            adapter.bondedDevices.orEmpty().map { d ->
                BondedDeviceItem(name = d.name?.ifBlank { "Thiết bị không tên" } ?: "Thiết bị không tên", address = d.address)
            }
        } catch (_: SecurityException) {
            emptyList()
        }
        // Sort likely Fit3 devices to the top.
        return list.sortedWith(
            compareByDescending<BondedDeviceItem> {
                it.name.contains("Fit3", ignoreCase = true) || it.name.contains("R390", ignoreCase = true)
            }.thenBy { it.name.lowercase() }
        )
    }

    fun startServiceIfReady() {
        if (selectedAddress.isBlank()) {
            bondedDevices = loadBondedDevices()
            showDevicePicker = true
            return
        }
        KoReaderBridgeService.start(context, selectedAddress)
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            grants[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else {
            true
        }
        if (btOk) {
            permissionError = null
            bondedDevices = loadBondedDevices()
            if (pendingStart) {
                pendingStart = false
                startServiceIfReady()
            } else {
                showDevicePicker = true
            }
        } else {
            pendingStart = false
            permissionError = "Cần cấp quyền Bluetooth để kết nối Galaxy Fit3."
        }
    }

    fun requestRequiredPermissions(startAfter: Boolean) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBlePermission()) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) {
            permissionError = null
            if (startAfter) startServiceIfReady() else {
                bondedDevices = loadBondedDevices()
                showDevicePicker = true
            }
        } else {
            pendingStart = startAfter
            permLauncher.launch(needed.toTypedArray())
        }
    }

    fun saveServerConfig(): KoReaderConfig? {
        val cleanHost = KoReaderConfig.normalizeHost(host)
        val parsedPort = portText.trim().toIntOrNull()
        if (cleanHost.isBlank()) {
            saveMessage = "Vui lòng nhập IP hoặc hostname."
            return null
        }
        if (parsedPort == null || parsedPort !in 1..65535) {
            saveMessage = "Cổng phải nằm trong khoảng 1..65535."
            return null
        }
        host = cleanHost
        portText = parsedPort.toString()
        AppPrefs.saveServer(context, cleanHost, parsedPort, nextPath, prevPath, lightPath)
        val saved = AppPrefs.load(context)
        nextPath = saved.nextPath
        prevPath = saved.prevPath
        lightPath = saved.lightPath
        saveMessage = "Đã lưu: http://${saved.host}:${saved.port}"
        BridgeState.log("Đã lưu KOReader server: ${saved.host}:${saved.port}")
        return saved
    }

    fun testAction(urlSelector: (KoReaderConfig) -> String, label: String) {
        val cfg = saveServerConfig() ?: return
        val url = urlSelector(cfg)
        scope.launch {
            val res = withContext(Dispatchers.IO) { KoReaderClient.sendGet(url) }
            BridgeState.recordHttp(res)
            BridgeState.log("[Test] $label → ${res.message} ($url)")
        }
    }

    fun applyDiscoveredHost(ip: String, port: Int) {
        host = ip
        portText = port.toString()
        AppPrefs.saveServer(context, ip, port, nextPath, prevPath, lightPath)
        BridgeState.setDiscoveredHost(ip)
        saveMessage = "Đã lưu: http://$ip:$port"
        scanStatus = null
        discoveredHosts = emptyList()
        BridgeState.log("Chọn KOReader: http://$ip:$port")
    }

    fun scanForKoReader() {
        if (isScanning) return
        val parsedPort = portText.trim().toIntOrNull()
        if (parsedPort == null || parsedPort !in 1..65535) {
            saveMessage = "Cổng phải nằm trong khoảng 1..65535."
            return
        }
        isScanning = true
        discoveredHosts = emptyList()
        saveMessage = null
        scanStatus = "Đang dò dải mạng nội bộ..."
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                KoReaderDiscovery.discover(
                    context = context,
                    port = parsedPort,
                    onProgress = { msg ->
                        scope.launch { if (isScanning) scanStatus = msg }
                    },
                )
            }
            isScanning = false
            when {
                result.error != null -> {
                    scanStatus = result.error
                    BridgeState.log("Quét IP lỗi: ${result.error}")
                }
                result.found.isEmpty() -> {
                    val nets = result.subnetsScanned.joinToString(", ")
                    scanStatus = "Không thấy KOReader ở cổng $parsedPort ($nets)."
                    BridgeState.log("Quét $nets cổng $parsedPort: không thấy thiết bị.")
                }
                result.found.size == 1 -> {
                    val h = result.found.first()
                    applyDiscoveredHost(h.ip, h.port)
                    val tag = if (h.verifiedStrong) "đã xác thực KOReader" else "khớp /koreader/"
                    scanStatus = "Đã tìm thấy ${h.ip}:${h.port} ($tag)."
                }
                else -> {
                    discoveredHosts = result.found
                    scanStatus = "Tìm thấy ${result.found.size} thiết bị, chọn IP đúng:"
                    BridgeState.log("Quét thấy ${result.found.size} thiết bị trên cổng $parsedPort.")
                }
            }
        }
    }

    val previewPort = portText.trim().toIntOrNull() ?: KoReaderConfig.DEFAULT_PORT
    val previewCfg = KoReaderConfig(
        host = host.ifBlank { KoReaderConfig.DEFAULT_HOST },
        port = previewPort,
        nextPath = nextPath.ifBlank { KoReaderConfig.DEFAULT_NEXT_PATH },
        prevPath = prevPath.ifBlank { KoReaderConfig.DEFAULT_PREV_PATH },
        lightPath = lightPath.ifBlank { KoReaderConfig.DEFAULT_LIGHT_PATH },
    )

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Fit3 KOReader Bridge") })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Card 1: Fit3 BLE connection
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(if (ui.bleConnected) Color(0xFF4CAF50) else Color(0xFFFF9800))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Kết nối Galaxy Fit3",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text("Trạng thái: ${ui.bleStatus}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = if (selectedAddress.isBlank()) "Thiết bị: chưa chọn"
                        else "Thiết bị: ${selectedName.ifBlank { "Fit3" }} ($selectedAddress)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "BLE RX: ${ui.rxCount}  |  Frame: ${ui.frameCount}  |  KR: ${ui.matchedCount}\nRX cuối: ${ui.lastRxHex}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (permissionError != null) {
                        Text(permissionError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!batteryOptExempt) {
                        OutlinedButton(
                            onClick = onRequestBatteryOptExempt,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Cho phép chạy nền khi tắt màn hình")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { requestRequiredPermissions(startAfter = false) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Chọn Fit3")
                        }
                        if (ui.serviceRunning) {
                            Button(
                                onClick = { KoReaderBridgeService.stop(context) },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Dừng")
                            }
                        } else {
                            Button(
                                onClick = { requestRequiredPermissions(startAfter = true) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Bắt đầu")
                            }
                        }
                    }

                    if (showDevicePicker) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("Thiết bị đã ghép nối:", style = MaterialTheme.typography.labelLarge)
                            if (bondedDevices.isEmpty()) {
                                Text(
                                    "Không thấy thiết bị nào. Hãy ghép nối Fit3 qua Galaxy Wearable trước.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                bondedDevices.forEach { d ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                selectedAddress = d.address
                                                selectedName = d.name
                                                AppPrefs.saveDevice(context, d.address, d.name)
                                                showDevicePicker = false
                                                BridgeState.log("Đã chọn: ${d.name} (${d.address})")
                                            }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(
                                            selected = d.address == selectedAddress,
                                            onClick = {
                                                selectedAddress = d.address
                                                selectedName = d.name
                                                AppPrefs.saveDevice(context, d.address, d.name)
                                                showDevicePicker = false
                                                BridgeState.log("Đã chọn: ${d.name} (${d.address})")
                                            }
                                        )
                                        Column {
                                            Text(d.name, style = MaterialTheme.typography.bodyMedium)
                                            Text(d.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                        }
                                    }
                                }
                            }
                            TextButton(onClick = { showDevicePicker = false }) { Text("Đóng") }
                        }
                    }
                }
            }

            // Card 2: KOReader HTTP Settings
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Cài đặt KOReader HTTP",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it; saveMessage = null },
                            label = { Text("IP / Host") },
                            placeholder = { Text("192.168.0.114") },
                            singleLine = true,
                            modifier = Modifier.weight(2f),
                        )
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it.filter(Char::isDigit).take(5); saveMessage = null },
                            label = { Text("Cổng") },
                            placeholder = { Text("8080") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }

                    TextButton(onClick = { showAdvanced = !showAdvanced }) {
                        Text(if (showAdvanced) "Ẩn đường dẫn API" else "Tùy chỉnh đường dẫn API")
                    }
                    if (showAdvanced) {
                        OutlinedTextField(
                            value = nextPath,
                            onValueChange = { nextPath = it; saveMessage = null },
                            label = { Text("Path lật trang (+1)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = prevPath,
                            onValueChange = { prevPath = it; saveMessage = null },
                            label = { Text("Path lùi trang (-1)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = lightPath,
                            onValueChange = { lightPath = it; saveMessage = null },
                            label = { Text("Path đèn nền (Toggle)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Text(
                        text = "Next: ${previewCfg.nextUrl()}\nPrev: ${previewCfg.prevUrl()}\nLight: ${previewCfg.lightUrl()}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { saveServerConfig() },
                            modifier = Modifier.weight(1f),
                        ) { Text("Lưu cài đặt") }
                        OutlinedButton(
                            onClick = { scanForKoReader() },
                            enabled = !isScanning,
                            modifier = Modifier.weight(1f),
                        ) { Text(if (isScanning) "Đang dò..." else "Tự tìm IP") }
                    }
                    if (saveMessage != null) {
                        Text(
                            text = saveMessage!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (scanStatus != null) {
                        Text(
                            text = scanStatus!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (discoveredHosts.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            discoveredHosts.forEach { found ->
                                OutlinedButton(
                                    onClick = { applyDiscoveredHost(found.ip, found.port) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        "${found.ip}:${found.port}" +
                                            if (found.verifiedStrong) "  (KOReader)" else "  (?)"
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Card 3: Manual test & stats
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Kiểm tra nhanh",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { testAction({ it.prevUrl() }, "Trang trước (-1)") },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("← Lùi (-1)")
                        }
                        Button(
                            onClick = { testAction({ it.nextUrl() }, "Trang sau (+1)") },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Tiếp (+1) →")
                        }
                    }
                    OutlinedButton(
                        onClick = { testAction({ it.lightUrl() }, "Đèn nền (Toggle)") },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Bật / Tắt đèn nền (Frontlight)")
                    }
                    Text(
                        text = "Lệnh gần nhất: ${ui.lastCommand}   |   HTTP: ${ui.lastHttpResult}\nThành công: ${ui.okCount}   |   Lỗi: ${ui.failCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Card 4: Logs
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Nhật ký",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row {
                            TextButton(onClick = { BridgeState.setRawLogEnabled(!ui.rawLogEnabled) }) {
                                Text(if (ui.rawLogEnabled) "Log thô: BẬT" else "Log thô: TẮT")
                            }
                            TextButton(onClick = { BridgeState.clearLogs() }) { Text("Xóa") }
                        }
                    }
                    if (ui.logs.isEmpty()) {
                        Text("Chưa có sự kiện nào.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        ui.logs.take(30).forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}
