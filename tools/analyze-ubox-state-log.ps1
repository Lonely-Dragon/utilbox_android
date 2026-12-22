param(
    [Parameter(Mandatory = $true)]
    [string]$Path
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Path)) { throw "日志文件不存在: $Path" }
$lines = Get-Content -LiteralPath $Path -Encoding UTF8

$events = @()
foreach ($line in $lines) {
    if ($line -match '^(?<date>\d{2}-\d{2}) (?<time>\d{2}:\d{2}:\d{2})\.\d{3} (?<event>.+)$') {
        $events += [pscustomobject]@{ Date = $Matches['date']; Time = $Matches['time']; Event = $Matches['event'] }
    }
}

function Get-Median($vals) {
    if (-not $vals -or $vals.Count -eq 0) { return $null }
    $s = @($vals | Sort-Object)
    $n = $s.Count
    if ($n % 2 -eq 1) { return $s[[int]($n / 2)] }
    return [math]::Round(($s[$n / 2 - 1] + $s[$n / 2]) / 2, 1)
}

$finish = @()
foreach ($e in $events) {
    if ($e.Event -notmatch '^完播处理：') { continue }
    $txt = $e.Event
    $rec = [ordered]@{ Date = $e.Date; Time = $e.Time; Type = 'other'; Path = ''; Elapsed = $null; Period = $null; Detail = ''; Flag = '' }
    if ($txt -match '已播\s*(\d+)s') { $rec.Elapsed = [int]$Matches[1] }

    if ($txt -match '检测到视频重播') {
        $rec.Type = 'LOOP'
        if ($txt -match '周期扫描(（宽松）)?：周期(\d+)s，(\d+)对证据，距离(\d+)-(\d+)') {
            $rec.Path = if ($Matches[1]) { 'periodic-relaxed' } else { 'periodic' }
            $rec.Detail = "period=$($Matches[2])s pairs=$($Matches[3]) dist=$($Matches[4])-$($Matches[5])"
        }
        elseif ($txt -match '距离(\d+)/256，(强匹配|常规匹配)，锚点龄(\d+)s') {
            $rec.Path = if ($Matches[2] -eq '强匹配') { 'strong' } else { 'normal' }
            $rec.Detail = "dist=$($Matches[1]) anchorAge=$($Matches[3])s"
        }
        if ($txt -match '循环周期约\s*(\d+)s') { $rec.Period = [int]$Matches[1] }
        if ($rec.Period -and $rec.Elapsed) {
            if ($rec.Elapsed -lt $rec.Period) { $rec.Flag = '切早?(elapsed<period)' }
            elseif ($rec.Elapsed -gt $rec.Period * 2.5 + 3) { $rec.Flag = '切晚?(elapsed>2.5xperiod)' }
        }
    }
    elseif ($txt -match '画面连续静止') {
        $rec.Type = 'STATIC'; $rec.Path = 'static'
    }
    elseif ($txt -match '已取满\s*\d+\s*帧') {
        $rec.Type = 'FALLBACK'
        if ($txt -match '周期(\d+)s，(\d+)对证据，距离(\d+)-(\d+)/256，指纹漂移漏判') {
            $rec.Path = 'rescue-cluster'
            $rec.Detail = "period=$($Matches[1])s pairs=$($Matches[2]) dist=$($Matches[3])-$($Matches[4])"
            $rec.Flag = '有循环证据未判(调参依据)'
        }
        elseif ($txt -match '距离(\d+)/256，间隔(\d+)s，弱证据') {
            $rec.Path = 'rescue-weak'
            $rec.Detail = "dist=$($Matches[1]) gap=$($Matches[2])s"
            $rec.Flag = '有循环证据未判(调参依据)'
        }
        elseif ($txt -match '疑似循环（距离(\d+)/256，间隔(\d+)s）') {
            $rec.Path = 'rescue-old'
            $rec.Detail = "dist=$($Matches[1]) gap=$($Matches[2])s"
            $rec.Flag = '有循环证据未判(调参依据)'
        }
        elseif ($txt -match '窗口内无循环证据') {
            $rec.Path = 'no-evidence'
        }
    }
    $finish += [pscustomobject]$rec
}

$loops = @($finish | Where-Object { $_.Type -eq 'LOOP' })
$falls = @($finish | Where-Object { $_.Type -eq 'FALLBACK' })
$stats = @($finish | Where-Object { $_.Type -eq 'STATIC' })
$taskStarts = @($events | Where-Object { $_.Event -match '自动滑动任务启动' }).Count

Write-Output "=== 总览 ==="
Write-Output ("自动滑动任务启动次数: {0}" -f $taskStarts)
Write-Output ("完播事件总数: {0}（LOOP={1}, FALLBACK={2}, STATIC={3}）" -f $finish.Count, $loops.Count, $falls.Count, $stats.Count)
Write-Output ""
Write-Output "=== LOOP 路径分布与已播时长 ==="
foreach ($g in ($loops | Group-Object Path)) {
    $el = @($g.Group | Where-Object { $_.Elapsed } | ForEach-Object { $_.Elapsed })
    Write-Output ("{0,-10} n={1,-3} 已播时长 中位={2}s 均值={3}s 范围={4}-{5}s" -f $g.Name, $g.Count, (Get-Median $el), [math]::Round((($el | Measure-Object -Average).Average), 1), ($el | Measure-Object -Minimum).Minimum, ($el | Measure-Object -Maximum).Maximum)
}
Write-Output ""
Write-Output "=== FALLBACK 分类 ==="
foreach ($g in ($falls | Group-Object Path | Sort-Object Count -Descending)) {
    Write-Output ("{0,-16} n={1}" -f $g.Name, $g.Count)
}
Write-Output ""
Write-Output "=== 异常事件（切早?/切晚?/有证据未判） ==="
$flagged = @($finish | Where-Object { $_.Flag })
if ($flagged.Count -eq 0) { Write-Output "（无）" }
else { $flagged | Format-Table Date, Time, Type, Path, Elapsed, Period, Detail, Flag -AutoSize | Out-String -Width 220 }
Write-Output "=== 全部完播事件明细 ==="
$finish | Format-Table Date, Time, Type, Path, Elapsed, Period, Detail -AutoSize | Out-String -Width 200