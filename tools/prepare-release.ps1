#requires -Version 7.0
<#
  Validate one clean, signed ASIS APK. The only write to GitHub is a new DRAFT.
  Run with -CheckOnly to validate without making any network requests.
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Mandatory)][string]$Apk,
    [Parameter(Mandatory)][string]$Notes,
    [string]$Gh = 'gh',
    [switch]$CheckOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$Owner = 'texnic-customs'
$Repo = "$Owner/ASIS"
$Package = 'ru.texnic.music'
$Signer = 'eca3fb3d010f436d0cc15d565c10fd47097fb2f4c9f9422be71fa6c073142169'
$VersionPattern = '[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}'
$CodePattern = '(?m)^<!-- asis:ru\.texnic\.music:([1-9][0-9]{0,8}) -->[ \t]*\r?$'

function Get-AsisFile([string]$Path) {
    $item = Get-Item -LiteralPath $Path
    if ($item -isnot [IO.FileInfo] -or $item.LinkType -eq 'SymbolicLink') {
        throw "Expected a regular file: $Path"
    }
    return $item
}

function Test-AsisArchive([string]$Path) {
    $expected = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($asset in @('catalog.tsv','fc.json','tune.json','pins.tsv',
        'fonts/Onest-OFL.txt','fonts/Unbounded-OFL.txt',
        'dexopt/baseline.prof','dexopt/baseline.profm')) {
        [void]$expected.Add("assets/$asset")
    }
    $zip = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        foreach ($entry in $zip.Entries) {
            $name = $entry.FullName
            if ($name -match '(^/|\\|(^|/)\.\.?(/|$)|\.(mp3|wav|flac|m4a|ogg|aac|opus|jks|keystore|p12|pfx|pem|key|dpapi|sqlite|db)$)') {
                throw "Unexpected private or invalid entry: $name"
            }
            if ($name -like 'assets/*' -and (!$expected.Remove($name) -or $entry.Length -eq 0)) {
                throw "Unexpected, duplicate or empty asset: $name"
            }
        }
        if ($expected.Count) { throw "Missing release assets: $($expected -join ', ')" }
    } finally { $zip.Dispose() }
}

function Invoke-AsisGh {
    $response = & $GhExe @args
    if ($LASTEXITCODE -ne 0) { throw "GitHub CLI failed (exit $LASTEXITCODE). Check drafts before retrying." }
    return ($response -join "`n")
}

function Get-AsisApi([string]$Path) {
    $json = Invoke-AsisGh api --hostname github.com --method GET $Path
    if (!$json) { throw "Empty GitHub response for $Path" }
    ConvertFrom-Json -InputObject $json
}

function Get-AsisReleases {
    for ($page = 1; ; $page++) {
        $items = @(Get-AsisApi "repos/$Repo/releases?per_page=100&page=$page")
        $items
        if ($items.Count -lt 100) { break }
    }
}

$file = Get-AsisFile $Apk
if ($file.Name -cnotmatch "^ASIS-($VersionPattern)\.apk$" -or $file.Length -lt 1 -or $file.Length -gt 128MB) {
    throw 'Expected a signed release named ASIS-X.Y.Z.apk, up to 128 MiB.'
}
$version = $Matches[1]
$tag = "v$version"
if ($file.FullName.IndexOfAny([char[]]'#*?[]') -ge 0) {
    throw 'Use an APK path without GitHub CLI label or wildcard characters.'
}
$notesFile = Get-AsisFile $Notes
if ($notesFile.Length -gt 32768 -or $notesFile.Extension -notin '.md','.txt') {
    throw 'Use a UTF-8 Markdown or text file up to 32 KiB for the release notes.'
}
$notesText = [IO.File]::ReadAllText($notesFile.FullName, [Text.UTF8Encoding]::new($false,$true)).Trim()
if (!$notesText -or $notesText -match '\x00|-----BEGIN [^\r\n]*PRIVATE KEY-----|github_pat_|gh[pousr]_[A-Za-z0-9]{20,}|[A-Za-z]:[\\/]+Users[\\/]') {
    throw 'Review empty, invalid or potentially private release notes.'
}
if (!$env:ANDROID_HOME -or !$env:JAVA_HOME) { throw 'Set ANDROID_HOME and JAVA_HOME first.' }
$tools = Join-Path $env:ANDROID_HOME 'build-tools/35.0.0'
$suffix = if ($IsWindows) { '.exe' } else { '' }
$java = Join-Path $env:JAVA_HOME "bin/java$suffix"
$aapt = Join-Path $tools "aapt$suffix"
$jar = Join-Path $tools 'lib/apksigner.jar'

# Keep the exact file open for reading until gh has finished with it.
$guard = [IO.File]::Open($file.FullName, 'Open', 'Read', 'Read')
try {
    Test-AsisArchive $file.FullName
    $verify = & $java -jar $jar verify --print-certs $file.FullName
    if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
    $certs = @($verify | Where-Object { $_ -match '^Signer #\d+ certificate SHA-256 digest:' })
    if ($certs.Count -ne 1 -or $certs[0] -ne "Signer #1 certificate SHA-256 digest: $Signer") {
        throw 'Unexpected signing certificate.'
    }
    $badging = & $aapt dump badging $file.FullName
    if ($LASTEXITCODE -ne 0 -or ($badging -match '^application-debuggable').Count -ne 0) {
        throw 'Invalid or debuggable APK.'
    }
    $pkg = @($badging | Where-Object { $_ -match '^package:' })
    if ($pkg.Count -ne 1 -or $pkg[0] -cnotmatch "^package: name='([^']+)' versionCode='([1-9][0-9]{0,8})' versionName='([^']+)'") {
        throw 'Invalid Android package metadata.'
    }
    $code = [int]$Matches[2]
    if ($Matches[1] -cne $Package -or $Matches[3] -cne $version) { throw 'APK package or version mismatch.' }
    $gradle = Get-Content -LiteralPath (Join-Path $PSScriptRoot '../app/build.gradle.kts') -Raw
    if ($gradle -cnotmatch "(?m)^\s*versionCode\s*=\s*$code\s*$" -or
        $gradle -cnotmatch ('(?m)^\s*versionName\s*=\s*"' + [regex]::Escape($version) + '"\s*$')) {
        throw 'The checked-out Android project and APK must have the same version.'
    }
    $marker = "<!-- asis:${Package}:$code -->"
    if ($notesText -match '<!--\s*asis:') {
        $found = [regex]::Matches($notesText, $CodePattern)
        if ($found.Count -ne 1 -or $found[0].Value.Trim() -cne $marker -or
            [regex]::Matches($notesText, '(?i)<!--\s*asis:').Count -ne 1) {
            throw 'Conflicting or malformed update marker in the release notes.'
        }
        $notesText = [regex]::Replace($notesText,$CodePattern,'').Trim()
    }
    if (!$notesText) { throw 'Missing release notes.' }
    $body = "$notesText`n`n$marker`n"
    $hash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Host "$Repo | $tag | $Package ($code) | $($file.Length) bytes"
    Write-Host "SHA-256 $hash"
    Write-Host $marker
    if ($CheckOnly) { Write-Host 'Local checks passed. No GitHub requests.'; return }

    & (Join-Path $PSScriptRoot 'check-page.ps1') -Page (Join-Path $PSScriptRoot '../../asis-releases')
    $GhExe = (Get-Command -Name $Gh -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    if ((Get-AsisApi 'user').login -cne $Owner) { throw "Sign in to GitHub CLI as $Owner." }
    $repository = Get-AsisApi "repos/$Repo"
    if ($repository.full_name -cne $Repo -or $repository.owner.login -cne $Owner -or
        $repository.visibility -ne 'public' -or !$repository.permissions.push -or $repository.archived) {
        throw "Expected a writable public release repository at $Repo."
    }
    $branch = Get-AsisApi "repos/$Repo/branches/main"
    if ($branch.name -cne 'main' -or $branch.commit.sha -cnotmatch '^[a-f0-9]{40}$') {
        throw 'A main branch with an initial commit is required.'
    }
    foreach ($release in Get-AsisReleases) {
        if ($release.tag_name -eq $tag) { throw "A release or draft already uses $tag." }
        if ($release.draft -or $release.prerelease) { continue }
        if ($release.tag_name -cmatch "^v($VersionPattern)$" -and [version]$Matches[1] -ge [version]$version) {
            throw 'Increment versionName beyond all published stable versions.'
        }
        $previous = [regex]::Matches([string]$release.body, $CodePattern)
        if ($previous.Count -ne 1 -or [int]$previous[0].Groups[1].Value -ge $code) {
            throw "Check the versionCode of release $($release.tag_name) before proceeding."
        }
    }
    $tempNotes = [IO.Path]::GetTempFileName()
    try {
        [IO.File]::WriteAllText($tempNotes, $body, [Text.UTF8Encoding]::new($false))
        $url = Invoke-AsisGh release create $tag $file.FullName --repo "github.com/$Repo" --draft --target $branch.commit.sha --title "ASIS $version" --notes-file $tempNotes
        Write-Host $url
    } finally { [IO.File]::Delete($tempNotes) }

    # Draft assets can briefly have a null digest. Retry reads only, never re-upload.
    for ($attempt = 0; $attempt -lt 5; $attempt++) {
        $drafts = @(Get-AsisReleases | Where-Object { $_.tag_name -ceq $tag })
        if ($drafts.Count -eq 1) {
            $draft = $drafts[0]
            if (!$draft.draft -or $draft.prerelease -or $draft.assets.Count -ne 1 -or
                $draft.body.Replace("`r`n","`n").Trim() -cne $body.Replace("`r`n","`n").Trim()) {
                throw 'Unexpected draft state, notes or asset list. Inspect the release in GitHub.'
            }
            $asset = $draft.assets[0]
            if ($asset.name -cne $file.Name -or $asset.size -ne $file.Length) {
                throw 'Remote APK name or length mismatch. Do not publish.'
            }
            if ($asset.state -eq 'uploaded' -and $asset.digest) {
                if ($asset.digest -cne "sha256:$hash") { throw 'Remote SHA-256 mismatch. Do not publish.' }
                Write-Host "Verified GitHub draft $tag. It is not published."
                return
            }
        }
        Start-Sleep -Seconds 2
    }
    throw 'Could not verify the draft or its SHA-256. Inspect GitHub before retrying.'
} finally { $guard.Dispose() }
