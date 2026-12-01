# DayFlow 打包脚本：交叉编译延河 DDL 内核 → 调用 WSL 里的 android/build.sh 出 APK。
#
# 为什么分两段：
#   · Go 工具链装在 Windows 上，内核要按 ABI 交叉编译；
#   · aapt2 / d8 / apksigner / JDK 是 WSL 里的 Linux 版（与 DayFlow 既有流程一致）。
#
# 用法（PowerShell 7）：
#   $env:DAYFLOW_STORE_PASS = '你的签名密码'
#   $env:DAYFLOW_KEY_PASS   = '你的 key 密码'
#   pwsh -File android/build-apk.ps1                      # 用仓库里的正式签名
#   pwsh -File android/build-apk.ps1 -Keystore .\android\keystore\test.jks -Dist .\test.apk
#   pwsh -File android/build-apk.ps1 -SkipCore            # 不带内核（DDL 回退到网络数据源）

param(
    [string]$DdlRepo,
    [string]$Version = '1.28.0',
    [string]$VersionCode = '69',
    [string[]]$Abis = @('arm64-v8a', 'x86_64'),
    [string]$Keystore,
    [string]$Dist,
    [switch]$SkipCore
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot                 # DayFlow/android
$app  = Split-Path $root -Parent      # DayFlow

if (-not $DdlRepo) {
    $DdlRepo = Join-Path $app '..\yanhektddl-android'
}
if (-not (Test-Path $DdlRepo)) {
    throw "找不到内核仓库：$DdlRepo（可用 -DdlRepo 指定）"
}
$DdlRepo = (Resolve-Path $DdlRepo).Path

$abiMap = @{
    'arm64-v8a'   = @('android', 'arm64')
    # Go 的 android/amd64 需要 CGO；模拟器用静态 linux/amd64 即可（内核运行时会
    # 自己识别出 Android 并接上 DNS / 系统 CA）
    'x86_64'      = @('linux', 'amd64')
    'armeabi-v7a' = @('linux', 'arm')
}

if (-not $SkipCore) {
    if (-not (Get-Command go -ErrorAction SilentlyContinue)) {
        throw '找不到 go 命令（需要 Go 1.24+ 交叉编译内核）'
    }
    $oldGoos = $env:GOOS
    $oldGoarch = $env:GOARCH
    $oldCgo = $env:CGO_ENABLED
    try {
        $env:CGO_ENABLED = '0'
        foreach ($abi in $Abis) {
            if (-not $abiMap.ContainsKey($abi)) {
                throw "不认识的 ABI：$abi"
            }
            $goos, $goarch = $abiMap[$abi]
            $out = Join-Path $root "lib\$abi\libktdld.so"
            New-Item -ItemType Directory -Force -Path (Split-Path $out) | Out-Null
            Write-Host "→ 编译内核 $abi ($goos/$goarch)"
            $env:GOOS = $goos
            $env:GOARCH = $goarch
            Push-Location $DdlRepo
            try {
                & go build -trimpath -ldflags "-s -w -X main.version=$Version" -o $out ./cmd/ktdld
                if ($LASTEXITCODE -ne 0) {
                    throw "go build 失败（$abi）"
                }
            }
            finally {
                Pop-Location
            }
        }
    }
    finally {
        $env:GOOS = $oldGoos
        $env:GOARCH = $oldGoarch
        $env:CGO_ENABLED = $oldCgo
    }
}

# ---------------- 交给 WSL 打包（aapt2 / d8 / apksigner 都在那边）

function To-WslPath([string]$p) {
    if (-not $p) { return '' }
    $full = [System.IO.Path]::GetFullPath($p)
    if ($full -match '^([A-Za-z]):\\?(.*)$') {
        $drive = $Matches[1].ToLower()
        $rest = $Matches[2].Replace('\', '/')
        return "/mnt/$drive/$rest"
    }
    return $full
}

if (-not $env:DAYFLOW_STORE_PASS -or -not $env:DAYFLOW_KEY_PASS) {
    throw "先设置签名密码：`$env:DAYFLOW_STORE_PASS / `$env:DAYFLOW_KEY_PASS（不写进仓库）"
}

# wsl.exe 生成命令行时会按本地代码页转换参数，含中文的目录会被切碎
# （表现为 `cd: too many arguments`）。给 App 根目录建一个纯 ASCII 的目录联接，
# 全程用联接路径，产物仍然落到真实目录里。
$link = $null
$appForWsl = To-WslPath $app
$hasNonAscii = @($app.ToCharArray() | Where-Object { [int]$_ -gt 127 }).Count -gt 0
if ($hasNonAscii) {
    $link = Join-Path $env:TEMP ('df-build-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
    New-Item -ItemType Junction -Path $link -Target $app | Out-Null
    $appForWsl = To-WslPath $link
}
$wslRoot = "$appForWsl/android"

$distName = if ($Dist) { Split-Path $Dist -Leaf } else { "DayFlow-$Version-ddl.apk" }
$wslDist = "$appForWsl/$distName"

if ($Keystore -and -not [System.IO.Path]::IsPathRooted($Keystore)) {
    $wslKeystore = "$appForWsl/" + $Keystore.Replace([char]92, '/')
} elseif ($Keystore) {
    $wslKeystore = To-WslPath $Keystore
} else {
    $wslKeystore = ''
}

$parts = @(
    "VERSION_NAME='$Version'",
    "VERSION_CODE='$VersionCode'",
    "DIST='$wslDist'",
    "DAYFLOW_STORE_PASS='$($env:DAYFLOW_STORE_PASS)'",
    "DAYFLOW_KEY_PASS='$($env:DAYFLOW_KEY_PASS)'"
)
if ($wslKeystore) { $parts += "KEYSTORE='$wslKeystore'" }
$cmd = "cd '$wslRoot' && " + ($parts -join ' ') + ' bash build.sh'

Write-Host "→ 调用 WSL 打包"
try {
    & wsl -e bash -lc $cmd
    if ($LASTEXITCODE -ne 0) {
        throw "打包失败（exit $LASTEXITCODE）"
    }
}
finally {
    if ($link -and (Test-Path $link)) {
        # 只删联接本身，不递归进真实目录
        [System.IO.Directory]::Delete($link)
    }
}

Write-Host "APK: $(Join-Path $app $distName)"
