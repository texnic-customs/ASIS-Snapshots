#requires -Version 7.0
<# Validate the public release page against the local project. No network or Git operations. #>
[CmdletBinding(PositionalBinding = $false)]
param([Parameter(Mandatory)][string]$Page)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$gradle = Get-Content -LiteralPath (Join-Path $PSScriptRoot '../app/build.gradle.kts') -Raw
$versionPattern = '(?m)^[ \t]*versionName[ \t]*=[ \t]*"(\d+\.\d+\.\d+)"'
$versions = [regex]::Matches($gradle, $versionPattern)
if ($versions.Count -ne 1) { throw 'Expected a single versionName X.Y.Z in app/build.gradle.kts.' }
$version = $versions[0].Groups[1].Value
$watchGradle = Get-Content -LiteralPath (Join-Path $PSScriptRoot '../watch/build.gradle.kts') -Raw
$watchVersions = [regex]::Matches($watchGradle, $versionPattern)
if ($watchVersions.Count -ne 1 -or $watchVersions[0].Groups[1].Value -cne $version) {
    throw "Expected watch/build.gradle.kts to declare versionName $version."
}
$codePattern = '(?m)^[ \t]*versionCode[ \t]*=[ \t]*([1-9]\d*)[ \t]*\r?$'
$codes = [regex]::Matches($gradle, $codePattern)
$watchCodes = [regex]::Matches($watchGradle, $codePattern)
if ($codes.Count -ne 1 -or $watchCodes.Count -ne 1 -or $codes[0].Groups[1].Value -cne $watchCodes[0].Groups[1].Value) {
    throw 'Expected the same single versionCode in app and watch.'
}
$buildCode = $codes[0].Groups[1].Value
$releaseUrl = 'https://github.com/texnic-customs/ASIS/releases'
$downloadUrl = "$releaseUrl/download/v$version"
$downloads = @("$downloadUrl/ASIS-$version.apk", "$downloadUrl/ASIS-Watch-$version.apk",
    "$downloadUrl/ASIS-$version-Windows-x64.exe")
$snapshotUrl = 'https://github.com/texnic-customs/ASIS-Snapshots/tree'
$snapshots = @("$snapshotUrl/v$version", "$snapshotUrl/windows-v$version")
$documents = @('README.md', 'PRIVACY.md', 'CHANGELOG.md')
$media = @('docs/banner.png', 'docs/guide.pdf',
    'docs/home.jpg', 'docs/player.jpg', 'docs/lyrics.jpg',
    'docs/feed.jpg', 'docs/trends.jpg', 'docs/calibration.jpg',
    'docs/collection.jpg', 'docs/likes.jpg', 'docs/artist.jpg',
    'docs/widgets-akane.png', 'docs/widgets-eclipse.png', 'docs/widgets-winter.png',
    'docs/watch-player.png', 'docs/watch-volume.png', 'docs/watch-colors.png', 'docs/watch-ribbon.png',
    'docs/windows-home.jpg', 'docs/windows-player.jpg', 'docs/windows-report.jpg',
    'docs/windows-lyrics-118.png', 'docs/windows-winter-118.png',
    'docs/windows-lyrics-119.png', 'docs/windows-settings-119.png',
    'docs/windows-lyrics-1110.png', 'docs/android-lyrics-1110.png',
    'docs/windows-editor-1113.png', 'docs/windows-import-1113.png', 'docs/windows-copies-1113.png', 'docs/windows-zip-1113.png',
    'docs/windows-grid-1115.png', 'docs/windows-all-1115.png',
    'docs/android-settings-1116.png', 'docs/android-preview-1116.png', 'docs/windows-lyrics-1116.png',
    'docs/android-quick-1117.png', 'docs/android-wave-1117.png', 'docs/android-songs-1117.png',
    'docs/windows-quick-1117.png', 'docs/windows-songs-1117.png',
    'docs/android-car-inline-1118.png', 'docs/android-car-studio-1118.png')
$templates = @{'.github/ISSUE_TEMPLATE/censorship.md'='цензура'; '.github/ISSUE_TEMPLATE/lyrics.md'='текст'}
$allowed = $documents + $media + 'docs/asis.svg' + @($templates.Keys)
$utf8 = [Text.UTF8Encoding]::new($false, $true)

function Test-AsisMedia([IO.FileInfo]$File) {
    if ($File.Extension -ceq '.svg') {
        if ([IO.File]::ReadAllText($File.FullName, $utf8) -cnotmatch '<svg[\s>]') {
            throw "Invalid SVG in $($File.Name)"
        }
        return
    }
    $stream = $File.OpenRead()
    try {
        $head = [byte[]]::new(24)
        if ($stream.Read($head, 0, $head.Length) -ne $head.Length) { throw "Truncated file $($File.Name)" }
        $tail = [byte[]]::new([Math]::Min(1024L, $stream.Length))
        $stream.Position = $stream.Length - $tail.Length
        if ($stream.Read($tail, 0, $tail.Length) -ne $tail.Length) { throw "Unreadable file $($File.Name)" }
        if ($File.Extension -ceq '.png') {
            if ([BitConverter]::ToString($head, 0, 16) -cne '89-50-4E-47-0D-0A-1A-0A-00-00-00-0D-49-48-44-52' -or
                [BitConverter]::ToUInt32($head, 16) -eq 0 -or [BitConverter]::ToUInt32($head, 20) -eq 0 -or
                [BitConverter]::ToString($tail, $tail.Length - 12) -cne '00-00-00-00-49-45-4E-44-AE-42-60-82') {
                throw "Invalid PNG header, dimensions or end marker in $($File.Name)"
            }
        } elseif ($File.Extension -ceq '.jpg') {
            if ([BitConverter]::ToString($head, 0, 3) -cne 'FF-D8-FF' -or
                [BitConverter]::ToString($tail, $tail.Length - 2) -cne 'FF-D9') {
                throw "Invalid JPEG header or end marker in $($File.Name)"
            }
        } elseif ([Text.Encoding]::ASCII.GetString($head, 0, 5) -cne '%PDF-' -or
            [Text.Encoding]::ASCII.GetString($tail) -cnotmatch '%%EOF\s*$') {
            throw "Invalid PDF header or end marker in $($File.Name)"
        }
    } finally { $stream.Dispose() }
}

function Test-AsisDocument([string]$Name, [string]$Text) {
    $visible = [regex]::Replace($Text, '(?s)<!--.*?-->', '')
    # Do not let a link shown only as a code sample satisfy the README checks.
    $visible = [regex]::Replace($visible, '(?ms)^[ \t]*(```|~~~)[^\r\n]*\r?\n.*?^[ \t]*\1[ \t]*\r?$', '')
    if ($visible -cnotmatch ('(?<![\d.])' + [regex]::Escape($version) + '(?!\d|\.\d)')) {
        throw "$Name does not mention ASIS $version."
    }
    if ($Name -ceq 'CHANGELOG.md') {
        # A previous release elsewhere in the history must not satisfy the current checks.
        $entries = [regex]::Split($visible, '(?m)(?=^##[ \t]+\d+\.\d+\.\d+\b)')
        if ($entries.Count -lt 2 -or $entries[1] -cnotmatch ('^##[ \t]+' + [regex]::Escape($version) + '\b')) {
            throw "Expected ASIS $version at the top of CHANGELOG.md."
        }
        foreach ($target in (@("$releaseUrl/tag/v$version") + $snapshots)) {
            if (!$entries[1].Contains("]($target)")) { throw "Missing latest CHANGELOG link to $target" }
        }
        $current = $entries[1]
    } else {
        $current = $visible
        if (!$visible.Contains('https://asis-music.pages.dev/t/')) {
            throw "Missing the current ASIS track URL in $Name."
        }
    }
    if (!$current.Contains("Android и Galaxy Watch, сборка $buildCode]($snapshotUrl/v$version)")) {
        throw "Expected the Android and Galaxy Watch source link for build $buildCode in $Name."
    }
    if ($Name -ceq 'PRIVACY.md' -and !$current.Contains("Телефон $buildCode · Galaxy Watch $buildCode · Windows x64 $version")) {
        throw "Unexpected platform versions in $Name."
    }
    $found = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $hasRelease = $false
    # Markdown inline destinations, reference definitions, HTML links/images and GitHub autolinks.
    $linkPattern = @'
(?im)(?:\]\(\s*|^[ \t]{0,3}\[[^\]\r\n]+\]:[ \t]*)<?(?<url>[^\s)>]+)|<(?:img|a|source)\b[^>]*?\s(?:href|src)\s*=\s*["'](?<url>[^"']+)["']|(?<url>https?://[^\s<>"')]+)
'@
    foreach ($match in [regex]::Matches($visible, $linkPattern)) {
        $url = $match.Groups['url'].Value.Trim()
        if ($url -match '^https?://') {
            $remote = $url.TrimEnd('.', ',', ';', '!')
            if ($remote -cmatch ('^' + [regex]::Escape($releaseUrl) + '([/?#]|$)')) {
                $hasRelease = $true
                if ($Name -cne 'CHANGELOG.md' -and
                    $remote -cmatch '/releases/(?:tag|download)/v(\d+\.\d+\.\d+)(?:[/?#]|$)' -and $Matches[1] -cne $version) {
                    throw "Release tag in $Name differs from v$version."
                }
                if ($Name -cne 'CHANGELOG.md' -and $remote -match '\.(?:apk|exe)(?:[?#]|$)' -and $remote -cnotin $downloads) {
                    throw "Unexpected ASIS download in $Name -> $remote"
                }
            }
            if ($remote -cin $downloads -or $remote -cin $snapshots) { [void]$found.Add($remote) }
            continue
        }
        if ($url.StartsWith('#') -or $url.StartsWith('mailto:')) { continue }
        $target = [Uri]::UnescapeDataString(($url -split '[?#]', 2)[0]) -creplace '^\./', ''
        if ($target -cnotin $allowed) { throw "Broken or unexpected link in $Name -> $url" }
        [void]$found.Add($target)
    }
    if ($Name -cne 'CHANGELOG.md') {
        $required = $downloads + $snapshots
        if ($Name -ceq 'README.md') { $required += $media + 'PRIVACY.md' + 'CHANGELOG.md' }
        foreach ($target in $required) {
            if (!$found.Contains($target)) { throw "Missing $Name link to $target" }
        }
        if (!$hasRelease) { throw "$Name must link to $releaseUrl" }
    }
}

$root = Get-Item -LiteralPath $Page -Force
if (!$root.PSIsContainer -or ($root.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    throw 'Page must be a regular directory.'
}
$files = [Collections.Generic.Dictionary[string, IO.FileInfo]]::new([StringComparer]::Ordinal)
foreach ($prefix in @('', 'docs/', '.github/', '.github/ISSUE_TEMPLATE/')) {
    $folder = if ($prefix) { Join-Path $root.FullName $prefix } else { $root.FullName }
    foreach ($item in Get-ChildItem -LiteralPath $folder -Force) {
        $name = $prefix + $item.Name
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Links are forbidden in release pages ($name)." }
        # A Git worktree can have a gitdir pointer in place of its metadata directory.
        if ($name -ceq '.git' -and ($item.PSIsContainer -or ($item.Length -lt 4096 -and
            [IO.File]::ReadAllText($item.FullName) -cmatch '^gitdir: [^\r\n]+\r?\n?\z'))) { continue }
        if ($name -cin @('docs', '.github', '.github/ISSUE_TEMPLATE') -and $item.PSIsContainer) { continue }
        if ($item.PSIsContainer -or $name -cnotin $allowed -or $item.Length -eq 0) {
            throw "Unexpected directory, unapproved or empty public file ($name)."
        }
        $files.Add($name, $item)
    }
}
foreach ($name in ($documents + $media + @($templates.Keys))) {
    if (!$files.ContainsKey($name)) { throw "Missing public file $name" }
}
foreach ($name in $files.Keys) {
    if ($name -cin $templates.Keys) {
        $text = [IO.File]::ReadAllText($files[$name].FullName, $utf8)
        if (!$text.Contains('labels: "' + $templates[$name] + '"') -or $text -cnotmatch '(?m)^name: .+') {
            throw 'Invalid ASIS issue template.'
        }
    } elseif ($name -cin $documents) {
        Test-AsisDocument $name ([IO.File]::ReadAllText($files[$name].FullName, $utf8))
    } else {
        Test-AsisMedia $files[$name]
    }
}
Write-Host "ASIS $version | build $buildCode | $($files.Count) public files | local page checks passed."
