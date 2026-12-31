package com.shan.labelscan

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainVM(app: Application) : AndroidViewModel(app) {
    private val dao = AppDb.get(app).dao()

    /** Lịch sử quét (không gồm cuộn đã xoá). */
    val rolls = dao.all().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Danh sách nhập hàng, tra theo lot đã chuẩn hoá. */
    val imports = dao.imports()
        .map { l -> l.associateBy { it.key } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Lưu cuộn; nếu Lot No đã có thì thay bản cũ (người dùng đã xác nhận ở hộp thoại). */
    fun save(r: Roll) = viewModelScope.launch {
        val app = getApplication<Application>()
        dao.upsert(
            r.copy(
                id = 0, synced = false, deleted = false,
                device = Prefs.deviceName(app), scannedAt = System.currentTimeMillis()
            )
        )
        scheduleSync(app)
    }

    /** Cuộn cắt (slit). */
    val slits = dao.slits().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Lưu cuộn cắt: đã có cùng tên + rộng + dài + lot thì CỘNG THÊM [add] vào số lượng. */
    fun saveSlit(s: Slit, add: Int) = viewModelScope.launch {
        val app = getApplication<Application>()
        val old = dao.findSlit(s.item, s.width, s.length, s.lot)
        val now = System.currentTimeMillis()
        val dev = Prefs.deviceName(app)
        if (old == null) {
            dao.insertSlit(s.copy(id = 0, qty = add, scannedAt = now, synced = false, device = dev, deleted = false))
        } else {
            val base = if (old.deleted) 0 else old.qty
            val th = if (s.thickness > 0) s.thickness else old.thickness
            dao.updateSlit(
                old.copy(qty = base + add, thickness = th, scannedAt = now, synced = false, device = dev, deleted = false)
            )
        }
        scheduleSync(app)
    }

    fun changeSlitQty(s: Slit, delta: Int) = viewModelScope.launch {
        val q = (s.qty + delta).coerceAtLeast(1)
        if (q == s.qty) return@launch
        val app = getApplication<Application>()
        dao.updateSlit(s.copy(qty = q, synced = false, scannedAt = System.currentTimeMillis(), device = Prefs.deviceName(app)))
        scheduleSync(app)
    }

    fun deleteSlit(s: Slit) = viewModelScope.launch {
        dao.markSlitDeleted(s.id)
        scheduleSync(getApplication<Application>())
    }

    fun delete(r: Roll) = viewModelScope.launch {
        dao.markDeleted(r.id)
        scheduleSync(getApplication<Application>())
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scheduleSync(this) // có gì chưa đẩy thì đẩy khi mở app
        setContent { MaterialTheme { Surface { App() } } }
    }
}

@Composable
fun App(vm: MainVM = viewModel()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val rolls by vm.rolls.collectAsState()
    val imports by vm.imports.collectAsState()

    val slits by vm.slits.collectAsState()
    var tab by remember { mutableStateOf(0) }
    var slitScanning by remember { mutableStateOf(false) }
    var slitReview by remember { mutableStateOf<SlitParsed?>(null) }
    var slitToDelete by remember { mutableStateOf<Slit?>(null) }
    var slitQuery by remember { mutableStateOf("") }
    var pendingSlitCam by remember { mutableStateOf(false) }

    var scanning by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<ParsedLabel?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var showPhieu by remember { mutableStateOf(false) }
    var phieuSlit by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var toDelete by remember { mutableStateOf<Roll?>(null) }
    var sheetOn by remember { mutableStateOf(Prefs.sheetUrl(ctx).isNotBlank()) }

    // --- Cập nhật qua GitHub ---
    var update by remember { mutableStateOf<Updater.Release?>(null) }
    var progress by remember { mutableStateOf<Int?>(null) }
    fun checkUpdate(manual: Boolean) {
        scope.launch {
            when (val r = Updater.check(ctx)) {
                is Updater.CheckResult.Available -> update = r.release
                is Updater.CheckResult.UpToDate ->
                    if (manual) msg = "Đang dùng bản mới nhất (${Updater.currentVersion(ctx)})"
                is Updater.CheckResult.Error ->
                    if (manual) msg = "Không kiểm tra được: ${r.message}"
            }
        }
    }
    LaunchedEffect(Unit) { checkUpdate(false) }

    // --- Chia sẻ file Excel của hôm nay (dự phòng, gửi qua OneDrive/Zalo/mail…) ---
    fun shareToday() {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val today = fmt.format(Date())
        val list = rolls.filter { fmt.format(Date(it.scannedAt)) == today }.sortedBy { it.scannedAt }
        if (list.isEmpty()) {
            msg = "Hôm nay chưa quét cuộn nào"
            return
        }
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                File(File(ctx.cacheDir, "share").apply { mkdirs() }, "LabelScan_${today}_${Prefs.deviceName(ctx)}.xlsx")
                    .also { f -> f.outputStream().use { Exporter.build(list, it) } }
            }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(send, "Gửi file Excel"))
        }
    }

    // --- Xuất phiếu "Kiểm tồn khu vực để hàng OCA, giá treo" (50 dòng/file) ---
    fun sharePhieu(onlyToday: Boolean, fromSlit: Boolean) {
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val today = dayFmt.format(Date())
        val all: List<Pair<Long, PhieuRow>> =
            if (fromSlit) slits.map { it.scannedAt to it.toPhieuRow() }
            else rolls.map { it.scannedAt to it.toPhieuRow() }
        val list = all
            .filter { !onlyToday || dayFmt.format(Date(it.first)) == today }
            .sortedBy { it.first }
            .map { it.second }
        if (list.isEmpty()) {
            msg = "Không có cuộn nào để xuất"
            return
        }
        val pages = list.chunked(Phieu.ROWS)
        val dateText = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(Date())
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
                pages.mapIndexed { i, part ->
                    val name = "Kiem_ton_OCA_" + (if (fromSlit) "Cat_" else "") + today + (if (pages.size > 1) "_${i + 1}" else "") + ".xlsx"
                    File(dir, name).also { f -> f.outputStream().use { Phieu.build(ctx, part, dateText, it) } }
                }
            }
            val uris = ArrayList<android.net.Uri>(
                files.map { FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", it) }
            )
            val send = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
            send.setType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(send, "Gửi phiếu kiểm tồn"))
        }
    }

    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) {
            if (pendingSlitCam) slitScanning = true else scanning = true
        } else msg = "Cần cấp quyền camera"
    }

    if (scanning) {
        CameraScreen(
            known = rolls.map { it.item }.distinct(),
            existing = rolls.map { it.lot }.toSet(),
            onResult = {
                if (it.lot in rolls.map { r -> r.lot }) Beep.duplicate(ctx) else Beep.ok(ctx)
                scanning = false; review = it
            },
            onClose = { scanning = false }
        )
    } else if (slitScanning) {
        SlitCameraScreen(
            find = { item, w, l, lot -> slits.firstOrNull { it.item == item && it.width == w && it.length == l && it.lot == lot } },
            onResult = { p ->
                val dup = p.width != null && p.length != null &&
                    slits.any { it.item == p.item && it.width == p.width && it.length == p.length && it.lot == p.lot }
                if (dup) Beep.duplicate(ctx) else Beep.ok(ctx)
                slitScanning = false
                slitReview = p
            },
            onClose = { slitScanning = false }
        )
    } else {
        val timeFmt = remember { SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()) }
        val startScan = {
            msg = null
            pendingSlitCam = tab == 1
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) { if (tab == 1) slitScanning = true else scanning = true }
            else camPerm.launch(Manifest.permission.CAMERA)
        }
        Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Label Scan", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { showSettings = true }) { Text("Cài đặt") }
            }
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Cuộn") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Cắt (slit)") })
            }
            Spacer(Modifier.height(8.dp))
            if (tab == 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { msg = null; phieuSlit = false; showPhieu = true }) { Text("Xuất phiếu kiểm tồn") }
            }

            msg?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            // Trạng thái đồng bộ
            val pending = rolls.count { !it.synced }
            val err = Prefs.lastError(ctx)
            val last = Prefs.lastSync(ctx)
            Spacer(Modifier.height(8.dp))
            if (!sheetOn) {
                Text(
                    "Chưa kết nối Google Sheet – vào Cài đặt để kết nối. Dữ liệu vẫn lưu trong máy.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall
                )
            } else {
                Text(
                    "Google Sheet: " + (if (pending == 0) "đã đồng bộ hết" else "còn $pending cuộn chưa đồng bộ") +
                        (if (last > 0) " · lần cuối ${timeFmt.format(Date(last))}" else ""),
                    style = MaterialTheme.typography.bodySmall
                )
                if (err != null) {
                    Text("⚠ $err", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text("Tìm theo lot hoặc tên sản phẩm (${rolls.size} cuộn)") },
                supportingText = {
                    if (imports.isNotEmpty()) Text("Danh sách nhập hàng: ${imports.size} lot")
                }
            )
            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            val q = query.trim().uppercase()
            val shown = if (q.isEmpty()) rolls
            else rolls.filter { it.lot.uppercase().contains(q) || it.item.uppercase().contains(q) }
            LazyColumn(contentPadding = PaddingValues(bottom = 110.dp)) {
                items(shown, key = { it.id }) { r ->
                    RollRow(r, lookupImport(imports, r.lot)?.date) { toDelete = r }
                }
            }
            } else {
                OutlinedButton(onClick = { msg = null; phieuSlit = true; showPhieu = true }) { Text("Xuất phiếu kiểm tồn") }

                msg?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                Spacer(Modifier.height(8.dp))
                val slitPending = slits.count { !it.synced }
                Text(
                    "Tổng ${slits.sumOf { it.qty }} cuộn · ${slits.size} dòng" +
                        (if (slitPending > 0) " · $slitPending dòng chờ đồng bộ" else ""),
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    slitQuery, { slitQuery = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Tìm theo tên hoặc lot") }
                )
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                val sq = slitQuery.trim().uppercase()
                val shownSlits = if (sq.isEmpty()) slits
                else slits.filter { it.lot.uppercase().contains(sq) || it.item.uppercase().contains(sq) }
                LazyColumn(contentPadding = PaddingValues(bottom = 110.dp)) {
                    items(shownSlits, key = { it.id }) { s ->
                        SlitRow(
                            s,
                            onMinus = { vm.changeSlitQty(s, -1) },
                            onPlus = { vm.changeSlitQty(s, 1) },
                            onDelete = { slitToDelete = s }
                        )
                    }
                }
            }
        }
        // Nút quét nổi ở giữa dưới: bấm bằng ngón cái một tay
        ExtendedFloatingActionButton(
            onClick = { startScan() },
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 20.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ) {
            Text(if (tab == 1) "📷  Quét tem cắt" else "📷  Quét tem", style = MaterialTheme.typography.titleMedium)
        }
        }
    }

    // --- Hộp thoại ---
    slitToDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { slitToDelete = null },
            title = { Text("Xoá dòng này?") },
            text = { Text("${s.item} · ${s.lot}\n${s.width} mm × ${s.length} m · số lượng ${s.qty}") },
            confirmButton = { Button(onClick = { vm.deleteSlit(s); slitToDelete = null }) { Text("Xoá") } },
            dismissButton = { TextButton(onClick = { slitToDelete = null }) { Text("Huỷ") } }
        )
    }
    slitReview?.let { p ->
        SlitReviewDialog(
            init = p,
            find = { item, w, l, lot -> slits.firstOrNull { it.item == item && it.width == w && it.length == l && it.lot == lot } },
            onCancel = { slitReview = null },
            onSave = { slit, add -> vm.saveSlit(slit, add); slitReview = null; msg = null }
        )
    }
    toDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Xoá cuộn này?") },
            text = { Text("${r.item} · ${r.lot}\nSẽ xoá cả trên Google Sheet.") },
            confirmButton = { Button(onClick = { vm.delete(r); toDelete = null }) { Text("Xoá") } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Huỷ") } }
        )
    }

    if (showSettings) {
        SettingsDialog(
            scope = scope,
            onClose = { showSettings = false },
            onSaved = { sheetOn = Prefs.sheetUrl(ctx).isNotBlank() },
            onCheckUpdate = { showSettings = false; msg = null; checkUpdate(true) },
            onShare = { showSettings = false; shareToday() }
        )
    }

    if (showPhieu) {
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val today = dayFmt.format(Date())
        val nToday = if (phieuSlit) slits.count { dayFmt.format(Date(it.scannedAt)) == today }
        else rolls.count { dayFmt.format(Date(it.scannedAt)) == today }
        val nAll = if (phieuSlit) slits.size else rolls.size
        AlertDialog(
            onDismissRequest = { showPhieu = false },
            title = { Text("Xuất phiếu kiểm tồn") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!phieuSlit) Button(onClick = {}) { Text("Cuộn") }
                        else OutlinedButton(onClick = { phieuSlit = false }) { Text("Cuộn") }
                        if (phieuSlit) Button(onClick = {}) { Text("Cắt (slit)") }
                        else OutlinedButton(onClick = { phieuSlit = true }) { Text("Cắt (slit)") }
                    }
                    Text(
                        "Điền vào biểu mẫu \"Kiểm tồn khu vực để hàng OCA, giá treo\" (50 dòng mỗi file; " +
                            "nhiều hơn sẽ tách thành nhiều file)." +
                            if (phieuSlit) " Số lượng ghi ở cột Ghi chú." else ""
                    )
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(enabled = nToday > 0, onClick = { showPhieu = false; sharePhieu(true, phieuSlit) }) {
                        Text("Hôm nay ($nToday dòng)")
                    }
                    TextButton(enabled = nAll > 0, onClick = { showPhieu = false; sharePhieu(false, phieuSlit) }) {
                        Text("Tất cả ($nAll dòng)")
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showPhieu = false }) { Text("Huỷ") } }
        )
    }

    update?.let { u ->
        AlertDialog(
            onDismissRequest = { if (progress == null) update = null },
            title = { Text("Có bản mới ${u.version}") },
            text = {
                Column {
                    Text(u.notes.ifBlank { "Bản cập nhật mới." }.take(500))
                    progress?.let {
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(progress = { it / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("Đang tải… $it%", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(enabled = progress == null, onClick = {
                    progress = 0
                    scope.launch {
                        try {
                            val apk = Updater.download(ctx, u) { progress = it }
                            progress = null
                            if (Updater.install(ctx, apk)) update = null
                            else msg = "Hãy cho phép cài ứng dụng từ app này, rồi quay lại bấm Cập nhật."
                        } catch (e: Exception) {
                            progress = null
                            msg = "Tải thất bại: ${e.message}"
                        }
                    }
                }) { Text("Cập nhật") }
            },
            dismissButton = {
                TextButton(enabled = progress == null, onClick = { update = null }) { Text("Để sau") }
            }
        )
    }

    review?.let { p ->
        ReviewDialog(
            init = p,
            find = { lot -> rolls.firstOrNull { it.lot == lot } },
            imp = { lot -> lookupImport(imports, lot) },
            importsLoaded = imports.isNotEmpty(),
            onCancel = { review = null },
            onSave = { roll -> vm.save(roll); review = null; msg = null }
        )
    }
}

@Composable
fun RollRow(r: Roll, importDate: String?, onDelete: () -> Unit) {
    val fmt = remember { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${r.item}  ·  ${r.lot}")
            Text("${r.thickness} µm · ${r.width} mm · ${r.length} m", style = MaterialTheme.typography.bodySmall)
            if (importDate != null) {
                Text("Hàng về: ${showDate(importDate)}", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                fmt.format(Date(r.scannedAt)) +
                    (if (r.device.isNotBlank()) " · ${r.device}" else "") +
                    (if (r.synced) "  ✓" else "  (chờ đồng bộ)"),
                style = MaterialTheme.typography.bodySmall
            )
        }
        TextButton(onClick = onDelete) { Text("Xoá") }
    }
}

@Composable
fun SettingsDialog(
    scope: CoroutineScope,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onCheckUpdate: () -> Unit,
    onShare: () -> Unit
) {
    val ctx = LocalContext.current
    var url by remember { mutableStateOf(Prefs.sheetUrl(ctx)) }
    var secret by remember { mutableStateOf(Prefs.sheetSecret(ctx)) }
    var device by remember { mutableStateOf(Prefs.deviceName(ctx)) }
    var testMsg by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }

    fun save() {
        val changed = url.trim() != Prefs.sheetUrl(ctx)
        Prefs.setSheet(ctx, url.trim(), secret.trim())
        Prefs.setDeviceName(ctx, device)
        onSaved()
        scope.launch {
            // Đổi sang Sheet khác thì đẩy lại toàn bộ dữ liệu trong máy
            if (changed) {
                AppDb.get(ctx).dao().unsyncAll()
                AppDb.get(ctx).dao().unsyncAllSlits()
            }
            scheduleSync(ctx)
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Cài đặt") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Google Sheet", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(url, { url = it }, singleLine = true, label = { Text("Link web app (…/exec)") })
                OutlinedTextField(secret, { secret = it }, singleLine = true, label = { Text("Mật khẩu (SECRET)") })
                OutlinedButton(enabled = !testing && url.isNotBlank(), onClick = {
                    testing = true
                    testMsg = null
                    scope.launch {
                        testMsg = try {
                            val n = Sheets.list(url.trim(), secret.trim()).size
                            "✓ Kết nối được. Sheet đang có $n cuộn."
                        } catch (e: Exception) {
                            "✗ ${e.message ?: "Không kết nối được"}"
                        }
                        testing = false
                    }
                }) { Text(if (testing) "Đang thử…" else "Kiểm tra kết nối") }
                testMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

                Spacer(Modifier.height(4.dp))
                Text("Tên máy này", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    device, { device = it.filter { c -> c.isLetterOrDigit() || c == '-' || c == '_' }.take(20) },
                    singleLine = true, label = { Text("Vd. may1, may2") }
                )

                Spacer(Modifier.height(4.dp))
                TextButton(onClick = { save(); onClose() }) { Text("Đồng bộ ngay") }
                TextButton(onClick = onShare) { Text("Chia sẻ file Excel hôm nay") }
                TextButton(onClick = onCheckUpdate) { Text("Kiểm tra cập nhật (v${Updater.currentVersion(ctx)})") }
            }
        },
        confirmButton = { Button(onClick = { save(); onClose() }) { Text("Lưu") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Đóng") } }
    )
}

@Composable
fun ReviewDialog(
    init: ParsedLabel,
    find: (String) -> Roll?,
    imp: (String) -> Import?,
    importsLoaded: Boolean,
    onCancel: () -> Unit,
    onSave: (Roll) -> Unit
) {
    var item by remember { mutableStateOf(init.item) }
    var lot by remember { mutableStateOf(init.lot) }
    var th by remember { mutableStateOf(init.thickness?.toString() ?: "") }
    var w by remember { mutableStateOf(init.width?.toString() ?: "") }
    var len by remember { mutableStateOf(init.length?.toString() ?: "") }
    var showRaw by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val fmt = remember { SimpleDateFormat("HH:mm dd/MM/yyyy", Locale.getDefault()) }

    val lotKey = lot.trim().uppercase()
    val lotOk = LabelParser.LOT.matches(lotKey)
    val valid = item.isNotBlank() && lotOk && th.toIntOrNull() != null &&
        w.toIntOrNull() != null && len.toIntOrNull() != null

    // Báo trùng: Lot này đã quét và lưu trước đó (ở máy này hoặc máy khác qua Google Sheet)
    val dup = if (lotOk) find(lotKey) else null
    val arrival = if (lotOk) imp(lotKey) else null
    val same = dup != null && dup.item == item.trim() && dup.thickness == th.toIntOrNull() &&
        dup.width == w.toIntOrNull() && dup.length == len.toIntOrNull()

    // Đối chiếu Rộng × Dài với diện tích in trên tem (tính lại khi người dùng sửa số)
    val wi = w.toIntOrNull()
    val li = len.toIntOrNull()
    val area = init.area
    val areaMatch = area != null && wi != null && li != null && abs(wi * li / 1000.0 - area) <= 0.6

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Kiểm tra trước khi lưu") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (dup != null) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "⚠ LOT NÀY ĐÃ QUÉT RỒI",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                "Lúc ${fmt.format(Date(dup.scannedAt))}" +
                                    (if (dup.device.isNotBlank()) " (máy ${dup.device})" else "") +
                                    "\n${dup.item} · ${dup.thickness} µm · ${dup.width} mm · ${dup.length} m",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                if (same) "Dữ liệu giống hệt, không cần lưu lại."
                                else "Nút bên dưới sẽ THAY bản cũ bằng dữ liệu mới.",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                if (arrival != null) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "Hàng về ngày ${showDate(arrival.date)}",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.titleSmall
                            )
                            val extra = listOf(arrival.maker, arrival.dest).filter { it.isNotBlank() }
                            if (extra.isNotEmpty()) {
                                Text(
                                    extra.joinToString(" → "),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                } else if (importsLoaded && lotOk) {
                    Text(
                        "Lot này không có trong danh sách nhập hàng",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                OutlinedTextField(item, { item = it.uppercase() }, label = { Text("Tên sản phẩm") }, singleLine = true)
                OutlinedTextField(
                    lot, { lot = it.uppercase() }, singleLine = true, isError = !lotOk,
                    label = { Text("Lot No") },
                    supportingText = {
                        Text(
                            when {
                                !lotOk -> "Sai định dạng – kiểm tra lại (8–24 ký tự, chữ/số/gạch ngang)"
                                init.lotFromQr -> "Lấy từ mã QR ✓"
                                else -> "Lấy từ OCR – hãy đối chiếu với tem"
                            }
                        )
                    }
                )
                val num = KeyboardOptions(keyboardType = KeyboardType.Number)
                OutlinedTextField(th, { th = it.filter(Char::isDigit) }, label = { Text("Độ dày (µm)") }, singleLine = true, keyboardOptions = num)
                OutlinedTextField(w, { w = it.filter(Char::isDigit) }, label = { Text("Chiều rộng (mm)") }, singleLine = true, keyboardOptions = num)
                OutlinedTextField(len, { len = it.filter(Char::isDigit) }, label = { Text("Chiều dài (m)") }, singleLine = true, keyboardOptions = num)

                when {
                    areaMatch -> Text(
                        "✓ Rộng × Dài khớp diện tích $area m² trên tem",
                        style = MaterialTheme.typography.bodySmall
                    )
                    area != null -> Text(
                        "⚠ Rộng × Dài KHÔNG khớp diện tích $area m² trên tem. Hãy so lại chiều rộng và chiều dài với tem.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                    init.specOk -> Text(
                        "✓ Độ dày / Rộng / Dài lấy từ dòng Spec của tem",
                        style = MaterialTheme.typography.bodySmall
                    )
                    else -> Text(
                        "ℹ Không có diện tích để đối chiếu – hãy so các số với tem.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                TextButton(onClick = { showRaw = !showRaw }) {
                    Text(if (showRaw) "Ẩn chữ OCR" else "Xem chữ OCR đọc được")
                }
                if (showRaw) {
                    Text(init.raw.ifBlank { "(không đọc được chữ nào)" }, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { clipboard.setText(AnnotatedString(init.raw)) }) { Text("Chép chữ OCR") }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = valid && !same,
                colors = if (dup != null) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                else ButtonDefaults.buttonColors(),
                onClick = {
                    onSave(
                        Roll(
                            item = item.trim(), lot = lotKey,
                            thickness = th.toInt(), width = w.toInt(), length = len.toInt()
                        )
                    )
                }
            ) { Text(if (dup != null) "Thay bản cũ" else "Lưu") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Huỷ") } }
    )
}

@Composable
fun CameraScreen(
    known: List<String>,
    existing: Set<String>,
    onResult: (ParsedLabel) -> Unit,
    onClose: () -> Unit
) {
    val owner = LocalLifecycleOwner.current
    val session = remember { ScanSession(known) }
    var live by remember { mutableStateOf<ParsedLabel?>(null) }
    var frames by remember { mutableStateOf(0) }

    val finished = remember { AtomicBoolean(false) }
    val busy = remember { AtomicBoolean(false) }
    val lastTs = remember { LongArray(1) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val camRef = remember { arrayOfNulls<Camera>(1) }
    val providerRef = remember { arrayOfNulls<ProcessCameraProvider>(1) }

    val analysis = remember {
        ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { a ->
                a.setAnalyzer(executor) { proxy ->
                    val now = System.currentTimeMillis()
                    // ~2 khung/giây, không chồng việc
                    if (finished.get() || now - lastTs[0] < 500 || !busy.compareAndSet(false, true)) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    lastTs[0] = now
                    Scanner.analyze(proxy) { p ->
                        busy.set(false)
                        if (p != null && !finished.get()) {
                            session.add(p)
                            live = session.best()
                            frames = session.frames
                            if (session.stable() && finished.compareAndSet(false, true)) {
                                onResult(session.best())
                            }
                        }
                    }
                }
            }
    }

    DisposableEffect(Unit) {
        onDispose {
            analysis.clearAnalyzer()
            providerRef[0]?.unbindAll()
            executor.shutdown()
        }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                PreviewView(c).also { pv ->
                    // Chạm vào màn hình để lấy nét
                    pv.setOnTouchListener { v, ev ->
                        if (ev.action == MotionEvent.ACTION_UP) {
                            val pt = pv.meteringPointFactory.createPoint(ev.x, ev.y)
                            camRef[0]?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                            v.performClick()
                        }
                        true
                    }
                    val fut = ProcessCameraProvider.getInstance(c)
                    fut.addListener({
                        val provider = fut.get()
                        providerRef[0] = provider
                        val preview = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                        provider.unbindAll()
                        camRef[0] = provider.bindToLifecycle(
                            owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                        )
                    }, ContextCompat.getMainExecutor(c))
                }
            }
        )

        // Kết quả đang đọc được
        Surface(
            modifier = Modifier.align(Alignment.TopCenter).padding(16.dp),
            color = Color(0xCC000000),
            shape = MaterialTheme.shapes.medium
        ) {
            Column(Modifier.padding(12.dp)) {
                val p = live
                Text(
                    "Giữ yên điện thoại, đưa cả tem vào khung (cách ~20–30 cm). Chạm để lấy nét.",
                    color = Color.White, style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(4.dp))
                Text("Sản phẩm: ${p?.item?.ifBlank { "…" } ?: "…"}", color = Color.White)
                Text("Lot: ${p?.lot?.ifBlank { "…" } ?: "…"}${if (p?.lotFromQr == true) " (QR)" else ""}", color = Color.White)
                if (p != null && p.lot.isNotBlank() && p.lot in existing) {
                    Text("⚠ LOT NÀY ĐÃ QUÉT RỒI", color = Color(0xFFFF8A80), style = MaterialTheme.typography.titleSmall)
                }
                Text(
                    "Dày ${p?.thickness ?: "…"} · Rộng ${p?.width ?: "…"} · Dài ${p?.length ?: "…"}" +
                        if (p?.areaOk == true) "  ✓" else "",
                    color = Color.White
                )
                Text("Đang đọc… $frames khung", color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
        }

        Row(
            Modifier.align(Alignment.BottomCenter).padding(24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(onClick = onClose) { Text("Đóng") }
            Button(enabled = frames > 0, onClick = {
                if (finished.compareAndSet(false, true)) onResult(session.best())
            }) { Text("Lấy kết quả ngay") }
        }
    }
}

@Composable
fun SlitCameraScreen(
    find: (String, Int, Int, String) -> Slit?,
    onResult: (SlitParsed) -> Unit,
    onClose: () -> Unit
) {
    val owner = LocalLifecycleOwner.current
    val session = remember { SlitSession() }
    var live by remember { mutableStateOf<SlitParsed?>(null) }
    var frames by remember { mutableStateOf(0) }

    val finished = remember { AtomicBoolean(false) }
    val busy = remember { AtomicBoolean(false) }
    val lastTs = remember { LongArray(1) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val camRef = remember { arrayOfNulls<Camera>(1) }
    val providerRef = remember { arrayOfNulls<ProcessCameraProvider>(1) }

    val analysis = remember {
        ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { a ->
                a.setAnalyzer(executor) { proxy ->
                    val now = System.currentTimeMillis()
                    // ~2 khung/giây, không chồng việc
                    if (finished.get() || now - lastTs[0] < 500 || !busy.compareAndSet(false, true)) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    lastTs[0] = now
                    Scanner.analyzeSlit(proxy) { p ->
                        busy.set(false)
                        if (p != null && !finished.get()) {
                            session.add(p)
                            live = session.best()
                            frames = session.frames
                            if (session.stable() && finished.compareAndSet(false, true)) {
                                onResult(session.best())
                            }
                        }
                    }
                }
            }
    }

    DisposableEffect(Unit) {
        onDispose {
            analysis.clearAnalyzer()
            providerRef[0]?.unbindAll()
            executor.shutdown()
        }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                PreviewView(c).also { pv ->
                    // Chạm vào màn hình để lấy nét
                    pv.setOnTouchListener { v, ev ->
                        if (ev.action == MotionEvent.ACTION_UP) {
                            val pt = pv.meteringPointFactory.createPoint(ev.x, ev.y)
                            camRef[0]?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                            v.performClick()
                        }
                        true
                    }
                    val fut = ProcessCameraProvider.getInstance(c)
                    fut.addListener({
                        val provider = fut.get()
                        providerRef[0] = provider
                        val preview = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                        provider.unbindAll()
                        camRef[0] = provider.bindToLifecycle(
                            owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                        )
                    }, ContextCompat.getMainExecutor(c))
                }
            }
        )

        // Kết quả đang đọc được
        Surface(
            modifier = Modifier.align(Alignment.TopCenter).padding(16.dp),
            color = Color(0xCC000000),
            shape = MaterialTheme.shapes.medium
        ) {
            Column(Modifier.padding(12.dp)) {
                val p = live
                Text(
                    "Giữ yên điện thoại, đưa cả tem vào khung (cách ~20–30 cm). Chạm để lấy nét.",
                    color = Color.White, style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(4.dp))
                Text("Tên: ${p?.item?.ifBlank { "…" } ?: "…"}", color = Color.White)
                Text("Lot jumbo: ${p?.lot?.ifBlank { "…" } ?: "…"}${if (p?.fromQr == true) " (QR)" else ""}", color = Color.White)
                Text("Rộng ${p?.width ?: "…"} mm · Dài ${p?.length ?: "…"} m", color = Color.White)
                val pw = p?.width
                val pl = p?.length
                val ex = if (p != null && pw != null && pl != null) find(p.item, pw, pl, p.lot) else null
                if (ex != null) {
                    Text("⚠ ĐÃ CÓ ${ex.qty} CUỘN GIỐNG HỆT", color = Color(0xFFFF8A80), style = MaterialTheme.typography.titleSmall)
                }
                Text("Đang đọc… $frames khung", color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
        }

        Row(
            Modifier.align(Alignment.BottomCenter).padding(24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(onClick = onClose) { Text("Đóng") }
            Button(enabled = frames > 0, onClick = {
                if (finished.compareAndSet(false, true)) onResult(session.best())
            }) { Text("Lấy kết quả ngay") }
        }
    }
}


@Composable
fun SlitRow(s: Slit, onMinus: () -> Unit, onPlus: () -> Unit, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${s.item}  ·  ${s.lot}")
            Text(
                (if (s.thickness > 0) "${s.thickness} µm · " else "") + "${s.width} mm × ${s.length} m",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Số lượng: ${s.qty}" + (if (s.synced) "  ✓" else "  (chờ đồng bộ)"),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        TextButton(onClick = onMinus) { Text("−") }
        TextButton(onClick = onPlus) { Text("+") }
        TextButton(onClick = onDelete) { Text("Xoá") }
    }
}

@Composable
fun SlitReviewDialog(
    init: SlitParsed,
    find: (String, Int, Int, String) -> Slit?,
    onCancel: () -> Unit,
    onSave: (Slit, Int) -> Unit
) {
    val ctx = LocalContext.current
    var item by remember { mutableStateOf(init.item) }
    var w by remember { mutableStateOf(init.width?.toString() ?: "") }
    var len by remember { mutableStateOf(init.length?.toString() ?: "") }
    var lot by remember { mutableStateOf(init.lot) }
    var qty by remember { mutableStateOf("1") }
    var showRaw by remember { mutableStateOf(false) }

    val itemKey = item.trim().uppercase()
    // Độ dày đã nhớ cho tên này (tối đa 2, lần gần nhất đứng đầu); tự điền sẵn độ dày lần trước
    val memory = remember(itemKey) { Prefs.slitThicks(ctx, itemKey) }
    var th by remember { mutableStateOf(Prefs.slitThicks(ctx, init.item.trim().uppercase()).firstOrNull()?.toString() ?: "") }

    val wi = w.toIntOrNull()
    val li = len.toIntOrNull()
    val q = qty.toIntOrNull()
    val ti = th.toIntOrNull()
    val thOk = th.isEmpty() || (ti != null && ti in 1..500)
    val lotKey = SlitParser.normalizeLot(lot)          // 261126-13 -> SJA261126-13
    val keyOk = itemKey.isNotEmpty() && lotKey.isNotEmpty() && wi != null && wi > 0 && li != null && li > 0
    val valid = keyOk && q != null && q >= 1 && thOk
    // Trùng hết (tên + rộng + dài + lot) -> hỏi cộng thêm vào số lượng
    val dup = if (keyOk) find(itemKey, wi!!, li!!, lotKey) else null

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Cuộn cắt (slit)") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (dup != null) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "⚠ ĐÃ CÓ ${dup.qty} CUỘN GIỐNG HỆT",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                "Số lượng nhập bên dưới sẽ được CỘNG THÊM vào dòng này (không tạo dòng mới).",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                OutlinedTextField(item, { item = it.uppercase() }, label = { Text("Tên") }, singleLine = true)
                OutlinedTextField(
                    lot, { lot = it.uppercase() }, label = { Text("Lot jumbo (BF/LOT hoặc JUMBO NO)") },
                    singleLine = true,
                    supportingText = {
                        Text(
                            when {
                                lotKey != lot.trim() -> "Sẽ lưu thành $lotKey"
                                init.fromQr -> "Lấy từ mã QR ✓"
                                else -> "Lấy từ OCR – hãy đối chiếu với tem"
                            }
                        )
                    }
                )
                OutlinedTextField(
                    w, { w = it.filter(Char::isDigit) }, label = { Text("Chiều rộng (mm)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                OutlinedTextField(
                    len, { len = it.filter(Char::isDigit) }, label = { Text("Chiều dài (m)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )

                // Độ dày: gợi ý dùng lại độ dày đã nhớ cho tên này
                if (memory.isNotEmpty()) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.padding(10.dp)) {
                            Text(
                                "Dùng lại độ dày đã nhớ cho $itemKey?",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.titleSmall
                            )
                            Row(
                                Modifier.padding(top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                memory.forEachIndexed { idx, t ->
                                    val label = "$t µm" + if (idx == 0) " · lần trước" else ""
                                    if (th == t.toString()) {
                                        Button(onClick = { th = t.toString() }, contentPadding = PaddingValues(horizontal = 10.dp)) {
                                            Text(label)
                                        }
                                    } else {
                                        OutlinedButton(onClick = { th = t.toString() }, contentPadding = PaddingValues(horizontal = 10.dp)) {
                                            Text(label)
                                        }
                                    }
                                }
                                OutlinedButton(onClick = { th = "" }, contentPadding = PaddingValues(horizontal = 10.dp)) {
                                    Text("Số khác")
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    th, { th = it.filter(Char::isDigit) }, label = { Text("Độ dày (µm) – không bắt buộc") },
                    singleLine = true, isError = !thOk,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = {
                        if (ti != null && ti in 1..500 && itemKey.isNotEmpty() && ti !in memory) {
                            Text("💾 Sẽ ghi nhớ $ti µm cho $itemKey (nhớ tối đa 2 độ dày mỗi tên)")
                        }
                    }
                )
                OutlinedTextField(
                    qty, { qty = it.filter(Char::isDigit) },
                    label = { Text(if (dup != null) "Số lượng thêm" else "Số lượng") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                TextButton(onClick = { showRaw = !showRaw }) {
                    Text(if (showRaw) "Ẩn chữ OCR" else "Xem chữ OCR đọc được")
                }
                if (showRaw) Text(init.raw.ifBlank { "(trống)" }, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = {
                val t = ti ?: 0
                if (t > 0) Prefs.rememberSlitThick(ctx, itemKey, t)
                onSave(
                    Slit(item = itemKey, width = wi!!, length = li!!, lot = lotKey, qty = q!!, thickness = t),
                    q!!
                )
            }) { Text(if (dup != null) "Cộng thêm" else "Lưu") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Huỷ") } }
    )
}
