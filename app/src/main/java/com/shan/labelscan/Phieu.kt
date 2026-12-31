package com.shan.labelscan

import android.content.Context
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Phiếu "KIỂM TỒN KHU VỰC ĐỂ HÀNG OCA, GIÁ TREO": điền dữ liệu vào file mẫu
 * (assets/phieu_kiem_ton.xlsx, 50 dòng) và giữ nguyên định dạng, khung kẻ, khổ in.
 */
object Phieu {
    const val ROWS = 50
    private const val FIRST_ROW = 5

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun put(xml: String, col: String, row: Int, text: String?, num: Int?): String {
        val ref = "$col$row"
        val re = Regex("""<c r="$ref" s="(\d+)"(?: t="n")?\s*(?:/>|></c>)""")
        return re.replace(xml) { m ->
            val s = m.groupValues[1]
            when {
                text != null -> "<c r=\"$ref\" s=\"$s\" t=\"inlineStr\"><is><t>${esc(text)}</t></is></c>"
                num != null -> "<c r=\"$ref\" s=\"$s\"><v>$num</v></c>"
                else -> m.value
            }
        }
    }

    private fun fill(xml: String, rolls: List<Roll>, dateText: String): String {
        var s = xml.replace("{DATE}", esc(dateText))
        rolls.take(ROWS).forEachIndexed { i, r ->
            val row = FIRST_ROW + i
            s = put(s, "B", row, r.item, null)
            s = put(s, "C", row, null, r.thickness)
            s = put(s, "D", row, null, r.width)
            s = put(s, "E", row, null, r.length)
            s = put(s, "F", row, r.lot, null)
        }
        return s
    }

    /** Ghi tối đa [ROWS] cuộn (các cuộn thừa phải xuất sang file khác). */
    fun build(ctx: Context, rolls: List<Roll>, dateText: String, out: OutputStream) {
        ZipInputStream(ctx.assets.open("phieu_kiem_ton.xlsx")).use { zin ->
            ZipOutputStream(out).use { zout ->
                var e = zin.nextEntry
                while (e != null) {
                    val bytes = zin.readBytes()
                    val data = if (e.name == "xl/worksheets/sheet1.xml")
                        fill(String(bytes, Charsets.UTF_8), rolls, dateText).toByteArray(Charsets.UTF_8)
                    else bytes
                    zout.putNextEntry(ZipEntry(e.name))
                    zout.write(data)
                    zout.closeEntry()
                    e = zin.nextEntry
                }
            }
        }
    }
}
