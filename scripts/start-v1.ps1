[CmdletBinding()]
param(
    [ValidatePattern('^[a-z][a-z0-9-]{2,40}$')][string]$Project = 'pettravel-v1',
    [ValidateRange(1024,65535)][int]$Port = 18080,
    [switch]$Stop,
    [switch]$Seed
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$local = Join-Path $root '.local'
$configuration = Join-Path $local "$Project.env"
$artifact = Join-Path $root 'target\pettravel-0.0.1-SNAPSHOT.jar'
$compose = Join-Path $root 'compose.v1.yml'
$argsForCompose = @('compose', '--project-name', $Project, '--env-file', $configuration, '-f', $compose)

function Invoke-Compose {
    & docker @argsForCompose @args
    if ($LASTEXITCODE -ne 0) { throw 'Docker Compose 未完成当前操作。' }
}

function New-Secret {
    $bytes = [byte[]]::new(32)
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($bytes) } finally { $random.Dispose() }
    return ([BitConverter]::ToString($bytes)).Replace('-', '').ToLowerInvariant()
}

if ($Stop) {
    if (!(Test-Path -LiteralPath $configuration -PathType Leaf)) { throw '此演示项目尚未初始化。' }
    Invoke-Compose stop
    return
}

if ($Port -eq 18089) { throw '18089 是模拟收银台端口，请选择其他应用端口。' }
if (!(Test-Path -LiteralPath $configuration -PathType Leaf)) {
    [void][IO.Directory]::CreateDirectory($local)
    $settings = @(
        "PETTRAVEL_DEMO_PORT=$Port",
        'PETTRAVEL_DEMO_USERNAME=demo_admin',
        ('PETTRAVEL_DEMO_DB_PASSWORD=' + (New-Secret)),
        ('PETTRAVEL_DEMO_JWT_SECRET=' + (New-Secret)),
        ('PETTRAVEL_DEMO_PASSWORD=' + (New-Secret)),
        ('PETTRAVEL_DEMO_SIMULATOR_KEY=' + (New-Secret)),
        ('PETTRAVEL_DEMO_WEBHOOK_SECRET=' + (New-Secret))
    )
    $settings | Set-Content -Path $configuration -Encoding ascii
} else {
    $portLine = Get-Content -LiteralPath $configuration | Where-Object { $_ -match '^PETTRAVEL_DEMO_PORT=\d+$' }
    if ($portLine) { $Port = [int]($portLine -split '=',2)[1] }
}

if (!(Test-Path -LiteralPath $artifact -PathType Leaf)) {
    Push-Location $root
    try {
        .\mvnw.cmd -B -ntp package
        if ($LASTEXITCODE -ne 0) { throw 'Java 应用构建失败。' }
    } finally { Pop-Location }
}
Invoke-Compose up -d --wait --wait-timeout 160
if ($Seed) {
    & (Join-Path $PSScriptRoot 'seed-v1.ps1') -EnvironmentFile $configuration
}
Write-Output "打开 http://127.0.0.1:$Port/travel/index.html"
Write-Output "演示账号配置保存在 $configuration"
