package com.shan.labelscan

import com.google.mlkit.vision.text.Text

/** Kết quả đọc tem cuộn cắt (slit). */
data class SlitParsed(
    val item: String = "",
    val width: Int? = null,     // mm
    val length: Int? = null,    // m
    val lot: String = "",       // BF/LOT hoặc JUMBO NO, đúng như in trên tem
    val fromQr: Boolean = false,
    val raw: String = ""
)

/**
 * Hai mẫu tem:
 *  - BF/LOT:   TÊN SNJ-ASRW4-08A · SIZE 68MM*1450M · BF/LOT SJA261126-14 (bỏ qua SLITTING LOT NO)
 *  - JUMBO NO: NAME SNJ-ASRW4-08A · SIZE 185mm * 1.500m · JUMBO NO 261126-13 (bỏ qua SLIT NO),
 *              QR DATA: SNJ-ASRW4-08A_261126-13-261230S13D03
 */
object SlitParser {
    private val IC = RegexOption.IGNORE_CASE

    // 68MM*1450M, 185mm * 1.500m (dấu chấm/phẩy là phân cách hàng nghìn)
    private val SIZE = Regex(
        "(?<![\\d.,])(\\d{2,4})[ \\t]*[mM][mM][ \\t]*[*xX×][ \\t]*(\\d{1,3}(?:[.,]\\d{3})+|\\d{3,6})[ \\t]*[mM](?![a-zA-Z²³\\d])"
    )

    // Lot jumbo: SJA261126-14 hoặc 261126-13 (6 số, gạch ngang, 1-3 số). Không khớp SLIT NO (261230S13D03).
    private val LOT = Regex("(?<![A-Z0-9])([A-Z]{0,4}\\d{6}-\\d{1,3})(?![0-9A-Z-])")

    // QR: TÊN_JUMBO-SLIT
    private val QR = Regex("^([A-Z][A-Z0-9-]*[A-Z0-9])_(\\d{6}-\\d{1,3})-")

    private val ITEM = Regex("^[A-Z][A-Z0-9]{1,5}(?:-[A-Z0-9]{1,8}){1,3}$")
    private val NAME_LABEL = Regex("T[ÊE]N\\s*\\)|\\bNAME\\b", IC)

    /** Lot không có chữ đứng đầu (261126-13) thì thêm SJA -> SJA261126-13; để hai kiểu tem gộp đúng một lot. */
    fun normalizeLot(lot: String): String {
        val l = lot.trim().uppercase()
        return if (Regex("^\\d{6}-\\d{1,3}$").matches(l)) "SJA$l" else l
    }

    private fun cleanItem(s: String?): String? = s?.uppercase()
        ?.split(Regex("[\\s_]+"))
        ?.map { tok -> tok.filter { it.isLetterOrDigit() || it == '-' }.trim('-') }
        ?.firstOrNull { ITEM.matches(it) && it.any(Char::isDigit) && !LOT.containsMatchIn(it) }

    fun parse(text: Text, qrValues: List<String>): SlitParsed {
        val lines = text.textBlocks.flatMap { it.lines }
        val raw = lines.joinToString("\n") { it.text }
        val flat = raw.replace(Regex("(?<=\\d)[Oo](?=\\d)"), "0")   // 1O90 -> 1090

        // QR (tem có mã QR): chính xác tuyệt đối
        var qItem = ""
        var qLot = ""
        for (q in qrValues) {
            val m = QR.find(q.uppercase().filter { !it.isWhitespace() })
            if (m != null) {
                qItem = m.groupValues[1]
                qLot = m.groupValues[2]
                break
            }
        }

        val sm = SIZE.find(flat)
        val width = sm?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 5..3000 }
        val length = sm?.groupValues?.get(2)?.filter { it.isDigit() }?.toIntOrNull()?.takeIf { it in 50..100000 }

        val itemOcr = cleanItem(LabelParser.valueRight(lines, NAME_LABEL))
            ?: lines.firstNotNullOfOrNull { cleanItem(it.text) }
            ?: ""
        val lotOcr = LOT.find(flat.uppercase())?.groupValues?.get(1) ?: ""

        return SlitParsed(
            item = qItem.ifEmpty { itemOcr },
            width = width,
            length = length,
            lot = normalizeLot(qLot.ifEmpty { lotOcr }),
            fromQr = qLot.isNotEmpty(),
            raw = raw
        )
    }
}

/** Gom nhiều khung hình, mỗi trường lấy giá trị được bỏ phiếu nhiều nhất. */
class SlitSession {
    private val votes = HashMap<String, HashMap<String, Int>>()
    var frames = 0
        private set
    var raw = ""
        private set

    private fun vote(field: String, value: Any?, weight: Int = 1) {
        val s = value?.toString()?.takeIf { it.isNotBlank() } ?: return
        val m = votes.getOrPut(field) { HashMap() }
        m[s] = (m[s] ?: 0) + weight
    }

    private fun top(field: String): Pair<String, Int>? =
        votes[field]?.maxByOrNull { it.value }?.let { it.key to it.value }

    private fun count(field: String) = top(field)?.second ?: 0

    fun add(p: SlitParsed) {
        frames++
        raw = p.raw
        val w = if (p.fromQr) 2 else 1
        vote("item", p.item, w)
        vote("lot", p.lot, w)
        vote("width", p.width)
        vote("length", p.length)
    }

    fun stable(): Boolean =
        count("item") >= 2 && count("lot") >= 2 && count("width") >= 2 && count("length") >= 2

    fun best() = SlitParsed(
        item = top("item")?.first ?: "",
        width = top("width")?.first?.toIntOrNull(),
        length = top("length")?.first?.toIntOrNull(),
        lot = top("lot")?.first ?: "",
        fromQr = false,
        raw = raw
    )
}
