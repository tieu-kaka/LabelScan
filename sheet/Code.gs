// ===== Google Apps Script cho Label Scan =====
// Cách dùng: mở Google Sheet -> Tiện ích mở rộng (Extensions) -> Apps Script -> dán toàn bộ file này,
// đổi SECRET bên dưới, rồi Triển khai (Deploy) -> Web app -> Execute as: Me, Who has access: Anyone.

const SECRET = 'DOI_MAT_KHAU_NAY';   // đặt một chuỗi bí mật; dán đúng chuỗi này vào app (Cài đặt)
const SHEET_NAME = 'Rolls';
const IMPORT_SHEET = 'Imports';
const IMPORT_HEADERS = ['Lot No', 'Ngày nhập (yyyy-MM-dd)', 'Nhà sản xuất', 'Đích đến', 'Tên sản phẩm', 'Độ dày', 'Chiều rộng', 'Chiều dài'];
const SLIT_SHEET = 'Slit';
const SLIT_HEADERS = ['Tên sản phẩm', 'Chiều rộng (mm)', 'Chiều dài (m)', 'Lot jumbo', 'Số lượng', 'Thời gian quét', 'Máy', 'Độ dày (µm)'];
const HEADERS = ['Tên sản phẩm', 'Lot No', 'Độ dày (µm)', 'Chiều rộng (mm)', 'Chiều dài (m)', 'Thời gian quét', 'Máy'];

function sheet_() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  let sh = ss.getSheetByName(SHEET_NAME);
  if (!sh) sh = ss.insertSheet(SHEET_NAME);
  if (sh.getLastRow() === 0) {
    sh.appendRow(HEADERS);
    sh.setFrozenRows(1);
    sh.getRange('B:B').setNumberFormat('@');                    // Lot No luôn là chữ
    sh.getRange('F:F').setNumberFormat('dd/MM/yyyy HH:mm:ss');
  }
  return sh;
}

function slitSheet_() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  let sh = ss.getSheetByName(SLIT_SHEET);
  if (!sh) {
    sh = ss.insertSheet(SLIT_SHEET);
    sh.appendRow(SLIT_HEADERS);
    sh.setFrozenRows(1);
    sh.getRange('D:D').setNumberFormat('@');                    // Lot jumbo luôn là chữ
    sh.getRange('F:F').setNumberFormat('dd/MM/yyyy HH:mm:ss');
  }
  if (String(sh.getRange(1, 8).getValue()) === '') sh.getRange(1, 8).setValue(SLIT_HEADERS[7]);   // sheet cũ chưa có cột Độ dày
  return sh;
}

function slitKey_(item, w, l, lot) {
  return String(item).trim() + '|' + Number(w) + '|' + Number(l) + '|' + String(lot).trim();
}

function importSheet_() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  let sh = ss.getSheetByName(IMPORT_SHEET);
  if (!sh) {
    sh = ss.insertSheet(IMPORT_SHEET);
    sh.appendRow(IMPORT_HEADERS);
    sh.setFrozenRows(1);
    sh.getRange('A:B').setNumberFormat('@');
  }
  return sh;
}

// Ngày có thể là chữ yyyy-MM-dd (do máy tính đẩy lên) hoặc ngày thật (khi dán tay vào Sheet)
function dateText_(v) {
  if (v instanceof Date) return Utilities.formatDate(v, Session.getScriptTimeZone(), 'yyyy-MM-dd');
  return String(v).trim();
}

function json_(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}

// App lấy toàn bộ danh sách (để biết cuộn nào đã quét ở máy khác)
function doGet(e) {
  if (!e || !e.parameter || e.parameter.secret !== SECRET) return json_({ ok: false, error: 'Sai mật khẩu (SECRET)' });
  if (e.parameter.action === 'imports') {
    const ish = importSheet_();
    const m = ish.getLastRow() - 1;
    const iv = m > 0 ? ish.getRange(2, 1, m, 4).getValues() : [];
    const irows = iv
      .filter(function (r) { return String(r[0]).trim() !== ''; })
      .map(function (r) {
        return { lot: String(r[0]).trim(), date: dateText_(r[1]), maker: String(r[2]), dest: String(r[3]) };
      });
    return json_({ ok: true, rows: irows });
  }
  if (e.parameter.action === 'slits') {
    const ssh = slitSheet_();
    const k = ssh.getLastRow() - 1;
    const sv = k > 0 ? ssh.getRange(2, 1, k, 8).getValues() : [];
    const srows = sv
      .filter(function (r) { return String(r[0]).trim() !== '' && String(r[3]).trim() !== ''; })
      .map(function (r) {
        return {
          item: String(r[0]).trim(), width: Number(r[1]) || 0, length: Number(r[2]) || 0,
          lot: String(r[3]).trim(), qty: Number(r[4]) || 0,
          scannedAt: r[5] instanceof Date ? r[5].getTime() : (Number(r[5]) || 0),
          device: String(r[6]), thickness: Number(r[7]) || 0
        };
      });
    return json_({ ok: true, rows: srows });
  }
  const sh = sheet_();
  const n = sh.getLastRow() - 1;
  const values = n > 0 ? sh.getRange(2, 1, n, 7).getValues() : [];
  const rows = values
    .filter(function (r) { return String(r[1]) !== ''; })
    .map(function (r) {
      return {
        item: String(r[0]), lot: String(r[1]),
        thickness: Number(r[2]) || 0, width: Number(r[3]) || 0, length: Number(r[4]) || 0,
        scannedAt: r[5] instanceof Date ? r[5].getTime() : (Number(r[5]) || 0),
        device: String(r[6])
      };
    });
  return json_({ ok: true, rows: rows });
}

// App gửi các thao tác: upsert (thêm/ghi đè theo Lot No) và delete
function doPost(e) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const body = JSON.parse(e.postData.contents);
    if (body.secret !== SECRET) return json_({ ok: false, error: 'Sai mật khẩu (SECRET)' });
    if (body.action === 'import') {
      // Máy tính văn phòng gửi toàn bộ danh sách nhập hàng: thay thế hẳn nội dung tab Imports
      const ish = importSheet_();
      const rows = body.rows || [];
      ish.clearContents();
      const out = [IMPORT_HEADERS].concat(rows.map(function (r) {
        return [r.lot, r.date, r.maker || '', r.dest || '', r.item || '', r.thickness || '', r.width || '', r.length || ''];
      }));
      ish.getRange(1, 1, out.length, 8).setNumberFormat('@').setValues(out);
      ish.setFrozenRows(1);
      return json_({ ok: true, count: rows.length });
    }
    if (body.slitOps) {
      // Cuộn cắt (slit): khoá = tên | rộng | dài | lot jumbo
      const ssh = slitSheet_();
      const k = ssh.getLastRow() - 1;
      const keys = k > 0
        ? ssh.getRange(2, 1, k, 4).getValues().map(function (r) { return slitKey_(r[0], r[1], r[2], r[3]); })
        : [];
      let cnt = 0;
      body.slitOps.forEach(function (op) {
        const key = slitKey_(op.item, op.width, op.length, op.lot);
        const idx = keys.indexOf(key);
        if (op.op === 'delete') {
          if (idx >= 0) { ssh.deleteRow(idx + 2); keys.splice(idx, 1); cnt++; }
        } else {
          const row = [op.item, op.width, op.length, op.lot, op.qty, new Date(op.scannedAt), op.device, op.thickness || ''];
          if (idx >= 0) {
            ssh.getRange(idx + 2, 1, 1, 8).setValues([row]);
          } else {
            ssh.appendRow(row);
            keys.push(key);
          }
          cnt++;
        }
      });
      return json_({ ok: true, count: cnt });
    }
    const sh = sheet_();
    const n = sh.getLastRow() - 1;
    const lots = n > 0 ? sh.getRange(2, 2, n, 1).getValues().map(function (r) { return String(r[0]); }) : [];
    let count = 0;
    body.ops.forEach(function (op) {
      const idx = lots.indexOf(op.lot);
      if (op.op === 'delete') {
        if (idx >= 0) { sh.deleteRow(idx + 2); lots.splice(idx, 1); count++; }
      } else {
        const row = [op.item, op.lot, op.thickness, op.width, op.length, new Date(op.scannedAt), op.device];
        if (idx >= 0) {
          sh.getRange(idx + 2, 1, 1, 7).setValues([row]);
        } else {
          sh.appendRow(row);
          lots.push(op.lot);
        }
        count++;
      }
    });
    return json_({ ok: true, count: count });
  } catch (err) {
    return json_({ ok: false, error: String(err) });
  } finally {
    lock.releaseLock();
  }
}
