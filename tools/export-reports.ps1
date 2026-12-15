#requires -Version 7.0
<# Read only. No account tokens, profiles, comments or audio are exported.
   Example: ./tools/export-reports.ps1 -OutputFile ../reports.json
   For an offline check pass the result of "gh api --paginate --slurp ...". #>
[CmdletBinding()]
param([string]$OutputFile = 'asis-reports.json', [string]$InputFile, [string]$Gh = 'gh')
$ErrorActionPreference = 'Stop'
if ($InputFile) {
    $data = Get-Content -LiteralPath $InputFile -Raw -Encoding utf8
} else {
    $data = & $Gh api --paginate --slurp 'repos/texnic-customs/ASIS/issues?state=open&per_page=100'
    if ($LASTEXITCODE -ne 0) { throw 'GitHub request failed' }
    $data = $data -join [Environment]::NewLine
}
function Read-ReportValue([string]$name,[string]$text) {
    $match = [regex]::Match($text,'(?m)^[ \t]*'+[regex]::Escape($name)+':[ \t]*([^\r\n]{1,250})')
    return $match.Groups[1].Value.Trim()
}
$pages = ConvertFrom-Json -InputObject $data -NoEnumerate -Depth 48
$records = foreach ($page in $pages) {
    foreach ($item in $page) {
        if ($item.pull_request -or $item.state -ne 'open' -or [int]$item.number -le 0) {continue}
        $labels = @($item.labels | ForEach-Object {$_.name})
        $category = if ($labels -contains 'текст' -or $item.title -match '^\[Текст\]') { 'текст' }
          elseif ($labels -contains 'цензура' -or $item.title -match '^\[Цензура\]') { 'цензура' } else {continue}
        $track = Read-ReportValue 'ID трека' $item.body
        $album = Read-ReportValue 'ID альбома' $item.body
        if ($track -notmatch '^[1-9]\d{0,9}$') {$track = ''}
        if ($album -notmatch '^[1-9]\d{0,8}$') {$album = ''}
        $edition = if ($track) {"$category/T$($track)A$($album)"} else {"$category/issue-$($item.number)"}
        $time = Read-ReportValue 'Момент' $item.body
        $seconds = if ($time -match '^(\d{1,4}):([0-5]\d)$') { [int]$Matches[1] * 60 + [int]$Matches[2] }
        [pscustomobject]@{
            edition=$edition; category=$category; trackId=$track; albumId=$album
            title=(Read-ReportValue 'Трек' $item.body); artist=(Read-ReportValue 'Исполнитель' $item.body)
            seconds=$seconds; problem=(Read-ReportValue 'Проблема' $item.body)
            comment=(Read-ReportValue 'Комментарий' $item.body)
            issue="https://github.com/texnic-customs/ASIS/issues/$([int]$item.number)"
        }
    }
}
$groups = @($records | Group-Object edition | Sort-Object Name | ForEach-Object {
    [pscustomobject]@{edition=$_.Name; reports=@($_.Group | Sort-Object seconds)}
})
ConvertTo-Json -InputObject $groups -Depth 6 | Set-Content -LiteralPath $OutputFile -Encoding utf8NoBOM
Write-Host "ASIS | $($groups.Count) groups | $OutputFile"
