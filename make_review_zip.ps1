#Requires -Version 5.1
<#
.SYNOPSIS
    Android-toolkits2 のコードレビュー用ソースZIPを作成する。

.DESCRIPTION
    Git の追跡ファイルを対象に、ビルド生成物・巨大バイナリ・秘密情報を除外して
    ZIP 化し、Google Drive の同期フォルダへ上書き出力する。
    git のフック（post-commit / post-merge）から自動実行される想定のため、
    Read-Host などの対話処理は一切行わない。

.PARAMETER RepoDir
    対象リポジトリ。省略時はこのスクリプトの場所（リポジトリ直下）。

.PARAMETER OutZip
    出力先ZIP。省略時は Google Drive 同期フォルダ。

.PARAMETER MaxMb
    警告を出すサイズ上限(MB)。出力自体は継続する。

.PARAMETER Quiet
    コンソール出力を抑制する（フック実行用）。ログは %TEMP% に残る。

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\make_review_zip.ps1
#>
[CmdletBinding()]
param(
    [string]$RepoDir,
    [string]$OutZip,
    [int]$MaxMb = 10,
    [switch]$Quiet,
    [switch]$Force
)

if (-not $Force) {
    # 無効化済み: git hook 等からの自動実行時は何もせず正常終了する
    exit 0
}

$ErrorActionPreference = 'Stop'
$ProgressPreference    = 'SilentlyContinue'
Add-Type -AssemblyName System.IO.Compression.FileSystem | Out-Null

# --- パラメータ既定値 -------------------------------------------------------
if ([string]::IsNullOrWhiteSpace($RepoDir)) {
    $RepoDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
}
if ([string]::IsNullOrWhiteSpace($OutZip)) {
    $OutZip = 'D:\Drive\software\github\Android-toolkits2-src.zip'
}

# --- 除外ルール ---------------------------------------------------------------
# ディレクトリ名（パス中のどこにあっても除外）
$ExcludeDirsRegex = '(^|/)(\.git|\.gradle|\.idea|\.kotlin|\.artifacts|build|captures|node_modules|\.cxx)(/|$)'
# ファイル名・拡張子
$ExcludeExts = @(
    '.apk', '.aab', '.so', '.jar', '.zip', '.7z', '.tar', '.gz',
    '.ogg', '.mp3', '.wav', '.flac', '.m4a', '.mp4', '.mov', '.webm',
    '.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp', '.ico',
    '.ttf', '.otf', '.woff', '.woff2',
    '.task', '.tflite', '.bin', '.gguf', '.onnx', '.moc3', '.model3',
    '.jks', '.keystore'                      # 署名鍵は絶対に同梱しない
)
$ExcludeFileNames = @('local.properties', '.env')   # 秘密情報を含みうる
$MaxFileBytes = 1MB                                 # 1ファイルの上限

$LogPath = Join-Path $env:TEMP 'android-toolkits2-zip.log'
$TempDir = Join-Path $env:TEMP ('android_toolkits2_export_' + [guid]::NewGuid().ToString('N'))
$OutDir  = $null
$StagingZip = $null

function Write-Log {
    param(
        [string]$Message,
        [System.ConsoleColor]$Color = 'Gray'
    )
    $line = '{0:yyyy-MM-dd HH:mm:ss}  {1}' -f (Get-Date), $Message
    try { Add-Content -LiteralPath $LogPath -Value $line -Encoding UTF8 } catch { }
    if (-not $Quiet) { Write-Host $Message -ForegroundColor $Color }
}

function Test-ExcludedPath {
    param([string]$RelativePath)

    if ($RelativePath -match $ExcludeDirsRegex) { return $true }
    if ([System.IO.Path]::GetFileName($RelativePath) -eq 'make_review_zip.ps1') { return $true }
    if ($RelativePath -like '*-src.zip') { return $true }

    $name = [System.IO.Path]::GetFileName($RelativePath)
    if ($ExcludeFileNames -contains $name) { return $true }
    if ($name -like '.env.*') { return $true }

    $ext = [System.IO.Path]::GetExtension($RelativePath).ToLowerInvariant()
    if ($ExcludeExts -contains $ext) { return $true }

    return $false
}

try {
    # --- 前提チェック ---------------------------------------------------------
    if (-not (Test-Path -LiteralPath $RepoDir)) { throw "リポジトリが見つかりません: $RepoDir" }
    $RepoDir = (Resolve-Path -LiteralPath $RepoDir).Path
    if (-not (Test-Path -LiteralPath (Join-Path $RepoDir '.git'))) {
        throw "Git リポジトリではありません: $RepoDir"
    }

    $OutDir = Split-Path -Parent $OutZip
    if (-not (Test-Path -LiteralPath $OutDir)) {
        # D: が未接続などで Drive フォルダが無い場合は、git 操作を止めずに終了する
        Write-Log "出力先が存在しないためスキップしました: $OutDir" 'Yellow'
        exit 0
    }

    # --- 対象ファイルの列挙（git 追跡ファイル優先） ---------------------------
    $candidates = New-Object System.Collections.Generic.List[string]
    $usedGit = $false

    try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
    $OutputEncoding = [System.Text.Encoding]::UTF8

    if (Get-Command git -ErrorAction SilentlyContinue) {
        $raw = & git -C $RepoDir -c core.quotepath=false ls-files -z 2>$null
        if ($LASTEXITCODE -eq 0 -and $raw) {
            $joined = [string]::Join('', $raw)
            foreach ($p in ($joined -split "`0")) {
                if (-not [string]::IsNullOrWhiteSpace($p)) {
                    $candidates.Add($p.Replace('\', '/'))
                }
            }
            $usedGit = $candidates.Count -gt 0
        }
    }

    if (-not $usedGit) {
        # フォールバック: ファイルシステムを走査（-Force で隠しファイルも対象）
        Write-Log 'git を利用できないため、ファイル走査で列挙します。' 'Yellow'
        foreach ($f in (Get-ChildItem -LiteralPath $RepoDir -Recurse -File -Force)) {
            $rel = $f.FullName.Substring($RepoDir.Length).TrimStart('\', '/').Replace('\', '/')
            $candidates.Add($rel)
        }
    }

    # --- フィルタ -------------------------------------------------------------
    $picked = New-Object System.Collections.Generic.List[object]
    $skippedSize = 0
    foreach ($rel in $candidates) {
        if (Test-ExcludedPath -RelativePath $rel) { continue }

        $full = Join-Path $RepoDir $rel
        if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { continue }

        $len = (Get-Item -LiteralPath $full -Force).Length
        if ($len -ge $MaxFileBytes) { $skippedSize++; continue }

        $picked.Add([pscustomobject]@{ Relative = $rel; FullName = $full; Length = $len })
    }

    if ($picked.Count -eq 0) { throw '同梱対象のファイルが1件もありませんでした。' }

    # --- 一時フォルダへコピー（ディレクトリ構造を維持） ------------------------
    New-Item -ItemType Directory -Path $TempDir -Force | Out-Null
    foreach ($item in $picked) {
        $dest    = Join-Path $TempDir ($item.Relative -replace '/', '\')
        $destDir = Split-Path -Parent $dest
        if (-not (Test-Path -LiteralPath $destDir)) {
            New-Item -ItemType Directory -Path $destDir -Force | Out-Null
        }
        Copy-Item -LiteralPath $item.FullName -Destination $dest -Force
    }

    # --- 直近のコミット履歴を同梱 --------------------------------------------
    if (Get-Command git -ErrorAction SilentlyContinue) {
        $log = & git -C $RepoDir --no-pager log -n 20 --stat --no-color --date=short 2>$null
        if ($LASTEXITCODE -eq 0 -and $log) {
            $log | Out-File -LiteralPath (Join-Path $TempDir 'git_recent_log.txt') -Encoding UTF8
        }
    }

    # --- ZIP 作成（同一ボリューム内に作ってから置換） -------------------------
    $baseName    = [System.IO.Path]::GetFileNameWithoutExtension($OutZip)
    $stagingZip  = Join-Path $OutDir ('.' + $baseName + '.partial.zip')
    $StagingZip  = $stagingZip
    if (Test-Path -LiteralPath $stagingZip) { Remove-Item -LiteralPath $stagingZip -Force }

    [System.IO.Compression.ZipFile]::CreateFromDirectory(
        $TempDir, $stagingZip, [System.IO.Compression.CompressionLevel]::Optimal, $false)

    # --- サイズ検査 -----------------------------------------------------------
    $zipBytes = (Get-Item -LiteralPath $stagingZip -Force).Length
    $sizeMb   = [math]::Round($zipBytes / 1MB, 2)
    $overLimit = $zipBytes -gt ($MaxMb * 1MB)

    if ($overLimit) {
        Write-Log ("警告: ZIP サイズ {0} MB が上限 {1} MB を超えています。" -f $sizeMb, $MaxMb) 'Yellow'
        Write-Log '同梱サイズ上位10件:' 'Yellow'
        foreach ($big in ($picked | Sort-Object Length -Descending | Select-Object -First 10)) {
            Write-Log ('  {0,8:N0} KB  {1}' -f ($big.Length / 1KB), $big.Relative) 'Yellow'
        }
    }

    # --- 出力先へ反映（既存ZIPは上書き） -------------------------------------
    Move-Item -LiteralPath $stagingZip -Destination $OutZip -Force

    Write-Log ("完了: {0}" -f $OutZip) 'Green'
    Write-Log ("同梱 {0} 件 / 除外(サイズ超過) {1} 件 / ZIP {2} MB" -f $picked.Count, $skippedSize, $sizeMb) 'Green'

    if ($overLimit) { exit 2 }
    exit 0
}
catch {
    Write-Log ("失敗: {0}" -f $_.Exception.Message) 'Red'
    exit 1
}
finally {
    if ($StagingZip -and (Test-Path -LiteralPath $StagingZip)) {
        Remove-Item -LiteralPath $StagingZip -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $TempDir) {
        Remove-Item -LiteralPath $TempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
