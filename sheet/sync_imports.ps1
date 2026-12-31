# ===== LabelScan: day danh sach nhap hang tu file IQC Report len Google Sheet =====
# Chay tren may van phong (Windows, co cai Excel, vao duoc \\192.168.1.254).
# Chi DOC file tren server (copy ban sao ve may roi doc ban sao), khong ghi gi len server.
# Luu file nay dang .ps1 (Notepad la duoc). Chay thu: chuot phai > Run with PowerShell.

# ---------- CAU HINH: sua 2 dong nay ----------
$Url    = "https://script.google.com/macros/s/DAN_LINK_EXEC_VAO_DAY/exec"
$Secret = "DAN_SECRET_VAO_DAY"
# ----------------------------------------------

$Root     = "\\192.168.1.254\d"      # goc chia se tren server
$FolderLike = "(5-0)*"               # ten thu muc bat dau bang (5-0)
$Year     = (Get-Date).Year.ToString()   # thu muc nam, vd 2026
$FileLike = "*SNJ IQC Report*.xlsx"  # ten file

# Cot trong file Excel (theo anh chup): B=2 ... O=15
$cMaker = 8    # H  Nha san xuat
$cDest  = 7    # G  Dich den
$cItem  = 10   # J  Ten san pham
$cLot   = 11   # K  Lot No
$cThick = 12   # L  Do day
$cWidth = 13   # M  Chieu rong
$cLen   = 14   # N  Chieu dai
$cYear  = 3    # C  Nam nhan (vd 2026)
$cMonth = 4    # D  Thang nhan (vd 12)
$cDay   = 5    # E  Ngay nhan (vd 12/01)
$firstCol = 2  # doc tu cot B
$lastCol  = 15 # den cot O

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function CellText($v) { if ($null -eq $v) { return "" }; return ([string]$v).Trim() }

# 1) Tim file tren server va copy ban sao
$dir = Get-ChildItem -LiteralPath $Root -Directory | Where-Object { $_.Name -like $FolderLike } | Select-Object -First 1
if (-not $dir) { throw "Khong thay thu muc $FolderLike trong $Root" }
$yearDir = Join-Path $dir.FullName $Year
$file = Get-ChildItem -LiteralPath $yearDir -File -Filter $FileLike |
        Where-Object { $_.Name -notlike '~$*' } | Select-Object -First 1
if (-not $file) { throw "Khong thay file $FileLike trong $yearDir" }
$tmp = Join-Path $env:TEMP "labelscan_iqc_copy.xlsx"
Copy-Item -LiteralPath $file.FullName -Destination $tmp -Force
Write-Host "Da copy: $($file.Name)"

# 2) Doc file bang Excel
$rows = @{}   # key = lot, giu dong cuoi cung neu trung
$xl = New-Object -ComObject Excel.Application
$xl.Visible = $false
$xl.DisplayAlerts = $false
$wb = $null
try {
    $wb = $xl.Workbooks.Open($tmp, 0, $true)
    foreach ($ws in $wb.Worksheets) {
        $last = $ws.Cells.Item($ws.Rows.Count, $cLot).End(-4162).Row   # dong cuoi co du lieu o cot Lot
        if ($last -lt 2) { continue }
        $v = $ws.Range($ws.Cells.Item(1, $firstCol), $ws.Cells.Item($last, $lastCol)).Value2
        if ($v -isnot [object[,]]) { continue }
        $off = 1 - $firstCol    # chi so mang = cot + $off

        # tim dong tieu de (co chu "Lot No" o cot Lot, trong 40 dong dau)
        $hdr = 0
        for ($i = 1; $i -le [Math]::Min(40, $last); $i++) {
            if ((CellText ($v[$i, ($cLot + $off)])) -match '(?i)lot\s*no') { $hdr = $i; break }
        }
        if ($hdr -eq 0) { continue }

        $n = 0
        for ($i = $hdr + 1; $i -le $last; $i++) {
            $lot = CellText ($v[$i, ($cLot + $off)])
            if ($lot -eq "" -or $lot -match '(?i)lot\s*no') { continue }

            # --- ngay nhap: nam (cot C) + thang/ngay (cot E, co doi chieu cot D) ---
            $yy = [int]$Year
            if ((CellText ($v[$i, ($cYear + $off)])) -match '(\d{4})') { $yy = [int]$Matches[1] }
            $mmCol = 0
            if ((CellText ($v[$i, ($cMonth + $off)])) -match '(\d{1,2})') { $mmCol = [int]$Matches[1] }

            $e = $v[$i, ($cDay + $off)]
            $mm = 0; $dd = 0
            if ($e -is [double]) {
                $dt = [DateTime]::FromOADate($e)
                $mm = $dt.Month; $dd = $dt.Day
                if ($mmCol -ge 1 -and $mmCol -le 12 -and $mm -ne $mmCol -and $dd -eq $mmCol) {
                    $t = $mm; $mm = $dd; $dd = $t     # o Excel bi doc nguoc dd/MM thanh MM/dd
                }
            } elseif ((CellText $e) -match '(\d{1,2})\D+(\d{1,2})') {
                $a = [int]$Matches[1]; $b = [int]$Matches[2]
                if ($mmCol -ge 1 -and $mmCol -le 12 -and $a -ne $mmCol -and $b -eq $mmCol) {
                    $mm = $b; $dd = $a
                } else {
                    $mm = $a; $dd = $b
                }
            }
            if ($mm -lt 1 -or $mm -gt 12 -or $dd -lt 1 -or $dd -gt 31) { continue }

            $rows[$lot] = @{
                lot       = $lot
                date      = ("{0:0000}-{1:00}-{2:00}" -f $yy, $mm, $dd)
                maker     = CellText ($v[$i, ($cMaker + $off)])
                dest      = CellText ($v[$i, ($cDest + $off)])
                item      = CellText ($v[$i, ($cItem + $off)])
                thickness = CellText ($v[$i, ($cThick + $off)])
                width     = CellText ($v[$i, ($cWidth + $off)])
                length    = CellText ($v[$i, ($cLen + $off)])
            }
            $n++
        }
        Write-Host "Sheet '$($ws.Name)': $n dong"
    }
}
finally {
    if ($wb) { $wb.Close($false) }
    $xl.Quit()
    [void][Runtime.InteropServices.Marshal]::ReleaseComObject($xl)
    Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
}

if ($rows.Count -eq 0) { throw "Khong doc duoc dong nao - khong gui gi len Google Sheet." }

# 3) Gui len Google Sheet
$payload = @{ secret = $Secret; action = "import"; rows = @($rows.Values) }
$json = ConvertTo-Json -InputObject $payload -Depth 5 -Compress
$res = Invoke-RestMethod -Uri $Url -Method Post -ContentType "text/plain; charset=utf-8" `
        -Body ([Text.Encoding]::UTF8.GetBytes($json))
if ($res.ok) { Write-Host "XONG: da gui $($res.count) lot len Google Sheet." }
else { throw "Google Sheet bao loi: $($res.error)" }
