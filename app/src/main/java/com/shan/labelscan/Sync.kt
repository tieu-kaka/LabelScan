package com.shan.labelscan

import android.content.Context
import androidx.room.withTransaction
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dhatim.fastexcel.Workbook
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("labelscan", Context.MODE_PRIVATE)

    fun sheetUrl(c: Context): String = sp(c).getString("sheet_url", "") ?: ""
    fun sheetSecret(c: Context): String = sp(c).getString("sheet_secret", "") ?: ""
    fun setSheet(c: Context, url: String, secret: String) =
        sp(c).edit().putString("sheet_url", url).putString("sheet_secret", secret).apply()

    /** Tên máy, ghi vào cột "Máy" trên Sheet. */
    fun deviceName(c: Context): String = sp(c).getString("device", null) ?: run {
        val base = android.os.Build.MODEL.filter { it.isLetterOrDigit() }.take(12).ifEmpty { "may" }
        val n = "$base-${(1000..9999).random()}"
        sp(c).edit().putString("device", n).apply()
        n
    }

    fun setDeviceName(c: Context, name: String) {
        val clean = name.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(20)
        if (clean.isNotEmpty()) sp(c).edit().putString("device", clean).apply()
    }

    /** Độ dày đã nhập cho từng tên sản phẩm của tab Cắt (nhớ tối đa 2, mới nhất đứng đầu). */
    fun slitThicks(c: Context, item: String): List<Int> =
        (sp(c).getString("slit_th_$item", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }

    fun rememberSlitThick(c: Context, item: String, t: Int) {
        if (t <= 0 || item.isBlank()) return
        val list = (listOf(t) + slitThicks(c, item).filter { it != t }).take(2)
        sp(c).edit().putString("slit_th_$item", list.joinToString(",")).apply()
    }

    fun lastSync(c: Context): Long = sp(c).getLong("last_sync", 0)
    fun lastError(c: Context): String? = sp(c).getString("last_error", null)
    fun setSyncResult(c: Context, error: String?) {
        val e = sp(c).edit().putString("last_error", error)
        if (error == null) e.putLong("last_sync", System.currentTimeMillis())
        e.apply()
    }
}

/** Xuất .xlsx (dùng cho nút "Chia sẻ Excel"). */
object Exporter {
    private val HEADERS = listOf("Tên sản phẩm", "Lot No", "Độ dày (µm)", "Chiều rộng (mm)", "Chiều dài (m)")

    fun build(rolls: List<Roll>, out: OutputStream) {
        val wb = Workbook(out, "LabelScan", "1.0")
        val ws = wb.newWorksheet("Rolls")
        HEADERS.forEachIndexed { c, h -> ws.value(0, c, h); ws.style(0, c).bold().set() }
        rolls.forEachIndexed { i, r ->
            val row = i + 1
            ws.value(row, 0, r.item)
            ws.value(row, 1, r.lot)
            ws.value(row, 2, r.thickness)
            ws.value(row, 3, r.width)
            ws.value(row, 4, r.length)
        }
        listOf(18.0, 22.0, 14.0, 16.0, 14.0).forEachIndexed { c, w -> ws.width(c, w) }
        wb.finish()
    }
}

/** Nói chuyện với Google Apps Script (xem sheet/Code.gs). */
object Sheets {
    /** Lỗi cấu hình (sai link, sai mật khẩu…): thử lại cũng không hết. */
    class SheetError(msg: String) : Exception(msg)

    data class Remote(
        val item: String, val lot: String,
        val thickness: Int, val width: Int, val length: Int,
        val scannedAt: Long, val device: String
    )

    private fun call(url: String, method: String, body: String?): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true // Apps Script trả kết quả qua một lần chuyển hướng
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        val j = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw SheetError("Link không đúng, hoặc chưa triển khai với quyền \"Anyone\" (mã $code)")
        }
        if (!j.optBoolean("ok")) throw SheetError(j.optString("error", "Google Sheet báo lỗi"))
        return j
    }

    data class SlitRemote(
        val item: String, val width: Int, val length: Int, val lot: String,
        val qty: Int, val scannedAt: Long, val device: String, val thickness: Int = 0
    )

    data class ImportRow(val lot: String, val date: String, val maker: String, val dest: String)

    private fun num(o: JSONObject, key: String): Int {
        val v = o.opt(key)
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toDoubleOrNull()?.toInt() ?: 0
            else -> 0
        }
    }

    suspend fun list(url: String, secret: String): List<Remote> = withContext(Dispatchers.IO) {
        val sep = if ('?' in url) '&' else '?'
        val j = call("$url${sep}action=list&secret=${URLEncoder.encode(secret, "UTF-8")}", "GET", null)
        val arr = j.optJSONArray("rows") ?: JSONArray()
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Remote(
                o.optString("item"), o.optString("lot"),
                num(o, "thickness"), num(o, "width"), num(o, "length"),
                (o.opt("scannedAt") as? Number)?.toLong() ?: 0L,
                o.optString("device")
            )
        }.filter { it.lot.isNotBlank() }
    }

    /** Cuộn cắt (tab "Slit"). */
    suspend fun slits(url: String, secret: String): List<SlitRemote> = withContext(Dispatchers.IO) {
        val sep = if ('?' in url) '&' else '?'
        val j = call("$url${sep}action=slits&secret=${URLEncoder.encode(secret, "UTF-8")}", "GET", null)
        val arr = j.optJSONArray("rows") ?: JSONArray()
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SlitRemote(
                o.optString("item"), num(o, "width"), num(o, "length"), o.optString("lot"),
                num(o, "qty"), (o.opt("scannedAt") as? Number)?.toLong() ?: 0L, o.optString("device"),
                num(o, "thickness")
            )
        }.filter { it.item.isNotBlank() && it.lot.isNotBlank() && it.width > 0 && it.length > 0 && it.qty > 0 }
    }

    suspend fun pushSlits(url: String, secret: String, list: List<Slit>) = withContext(Dispatchers.IO) {
        val ops = JSONArray()
        for (s in list) {
            val o = JSONObject()
            o.put("op", if (s.deleted) "delete" else "upsert")
                .put("item", s.item).put("width", s.width).put("length", s.length).put("lot", s.lot)
            if (!s.deleted) {
                o.put("qty", s.qty).put("thickness", s.thickness)
                    .put("scannedAt", s.scannedAt).put("device", s.device)
            }
            ops.put(o)
        }
        call(url, "POST", JSONObject().put("secret", secret).put("slitOps", ops).toString())
    }

    /** Danh sách nhập hàng (tab "Imports"). */
    suspend fun imports(url: String, secret: String): List<ImportRow> = withContext(Dispatchers.IO) {
        val sep = if ('?' in url) '&' else '?'
        val j = call("$url${sep}action=imports&secret=${URLEncoder.encode(secret, "UTF-8")}", "GET", null)
        val arr = j.optJSONArray("rows") ?: JSONArray()
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ImportRow(o.optString("lot"), o.optString("date"), o.optString("maker"), o.optString("dest"))
        }.filter { it.lot.isNotBlank() && Regex("\\d{4}-\\d{2}-\\d{2}").matches(it.date) }
    }

    suspend fun push(url: String, secret: String, rolls: List<Roll>) = withContext(Dispatchers.IO) {
        val ops = JSONArray()
        for (r in rolls) {
            val o = JSONObject()
            if (r.deleted) {
                o.put("op", "delete").put("lot", r.lot)
            } else {
                o.put("op", "upsert").put("item", r.item).put("lot", r.lot)
                    .put("thickness", r.thickness).put("width", r.width).put("length", r.length)
                    .put("scannedAt", r.scannedAt).put("device", r.device)
            }
            ops.put(o)
        }
        call(url, "POST", JSONObject().put("secret", secret).put("ops", ops).toString())
    }
}

/** Đẩy các cuộn chưa đồng bộ lên Sheet, rồi kéo danh sách từ Sheet về (để thấy cuộn quét ở máy khác). */
object SheetSync {
    suspend fun run(c: Context) {
        val url = Prefs.sheetUrl(c)
        val secret = Prefs.sheetSecret(c)
        val dao = AppDb.get(c).dao()

        // 1) Đẩy lên
        val pending = dao.unsynced()
        if (pending.isNotEmpty()) {
            Sheets.push(url, secret, pending)
            dao.markSynced(pending.filter { !it.deleted }.map { it.id })
            dao.deleteIds(pending.filter { it.deleted }.map { it.id })
        }

        // 2) Kéo về
        val remote = Sheets.list(url, secret)
        val local = dao.everything()
        val byLot = local.associateBy { it.lot }
        for (r in remote) {
            val l = byLot[r.lot]
            if (l == null) {
                dao.insertIgnore(
                    Roll(
                        item = r.item, lot = r.lot, thickness = r.thickness, width = r.width, length = r.length,
                        scannedAt = if (r.scannedAt > 0) r.scannedAt else System.currentTimeMillis(),
                        synced = true, device = r.device
                    )
                )
            } else if (l.synced && !l.deleted &&
                (l.item != r.item || l.thickness != r.thickness || l.width != r.width || l.length != r.length)
            ) {
                dao.update(l.copy(item = r.item, thickness = r.thickness, width = r.width, length = r.length, device = r.device))
            }
        }
        // 3) Danh sách nhập hàng (không bắt buộc: lỗi ở đây không làm hỏng lần đồng bộ)
        try {
            val imp = Sheets.imports(url, secret)
            if (imp.isNotEmpty()) {
                val list = imp.map { Import(normLot(it.lot), it.lot, it.date, it.maker, it.dest) }
                    .filter { it.key.isNotEmpty() }
                AppDb.get(c).withTransaction {
                    dao.clearImports()
                    dao.insertImports(list)
                }
            }
        } catch (_: Exception) {
        }

        // 4) Cuộn cắt (slit)
        try {
            syncSlits(c, url, secret)
        } catch (e: Sheets.SheetError) {
            throw Sheets.SheetError(
                "Tab Cắt (slit) chưa đồng bộ được: ${e.message}. Hãy dán lại Code.gs mới vào Apps Script " +
                    "và triển khai phiên bản mới."
            )
        }

        // Cuộn đã đồng bộ mà không còn trên Sheet (bị xoá ở máy khác) -> xoá khỏi máy này.
        // Bỏ qua khi Sheet trống để tránh mất dữ liệu nếu có lỗi.
        if (remote.isNotEmpty()) {
            val lots = remote.map { it.lot }.toSet()
            val gone = local.filter { it.synced && !it.deleted && it.lot !in lots }.map { it.id }
            if (gone.isNotEmpty()) dao.deleteIds(gone)
        }
    }
}

private suspend fun syncSlits(c: Context, url: String, secret: String) {
    val dao = AppDb.get(c).dao()
    val pending = dao.unsyncedSlits()
    if (pending.isNotEmpty()) {
        Sheets.pushSlits(url, secret, pending)
        dao.markSlitsSynced(pending.filter { !it.deleted }.map { it.id })
        dao.deleteSlitIds(pending.filter { it.deleted }.map { it.id })
    }
    val remote = Sheets.slits(url, secret)
    val local = dao.everythingSlits()
    val byKey = local.associateBy { slitKey(it.item, it.width, it.length, it.lot) }
    for (r in remote) {
        val l = byKey[slitKey(r.item, r.width, r.length, r.lot)]
        if (l == null) {
            dao.insertSlit(
                Slit(
                    item = r.item, width = r.width, length = r.length, lot = r.lot, qty = r.qty,
                    thickness = r.thickness,
                    scannedAt = if (r.scannedAt > 0) r.scannedAt else System.currentTimeMillis(),
                    synced = true, device = r.device
                )
            )
        } else if (l.synced && !l.deleted && (l.qty != r.qty || l.thickness != r.thickness)) {
            dao.updateSlit(l.copy(qty = r.qty, thickness = r.thickness, device = r.device))
        }
    }
    // Dòng đã đồng bộ mà không còn trên Sheet (xoá ở máy khác) -> xoá ở máy này. Bỏ qua khi Sheet trống.
    if (remote.isNotEmpty()) {
        val keys = remote.map { slitKey(it.item, it.width, it.length, it.lot) }.toSet()
        val gone = local.filter { it.synced && !it.deleted && slitKey(it.item, it.width, it.length, it.lot) !in keys }
            .map { it.id }
        if (gone.isNotEmpty()) dao.deleteSlitIds(gone)
    }
}

class SyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (Prefs.sheetUrl(c).isBlank()) return Result.success()
        return try {
            SheetSync.run(c)
            Prefs.setSyncResult(c, null)
            Result.success()
        } catch (e: Sheets.SheetError) {
            Prefs.setSyncResult(c, e.message)
            Result.success() // lỗi cấu hình: người dùng phải sửa trong Cài đặt
        } catch (e: Exception) {
            Prefs.setSyncResult(c, "Chưa đồng bộ được: ${e.message ?: "lỗi mạng"}")
            Result.retry()
        }
    }
}

/** Chỉ chạy khi có mạng; chưa có mạng thì để dành và tự chạy khi có mạng lại. */
fun scheduleSync(ctx: Context) {
    val req = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    WorkManager.getInstance(ctx).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, req)
}
