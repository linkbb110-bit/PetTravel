[CmdletBinding()]
param([ValidateRange(1024, 65535)][int]$Port = 18080)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot

$secretBytes = New-Object byte[] 32
$random = [Security.Cryptography.RandomNumberGenerator]::Create()
try { $random.GetBytes($secretBytes) } finally { $random.Dispose() }
$marker = "pettravel-local-$([Guid]::NewGuid().ToString('N'))"
$database = @{
    url = 'jdbc:mysql://127.0.0.1:13318/pettravel_local?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=Asia/Shanghai'
    username = 'pettravel_local'
    password = 'local-demo-only'
}

# Explicit Spring Boot settings for this process override inherited environment settings.
$env:SPRING_APPLICATION_JSON = @{
    spring = @{
        datasource = $database
        data = @{ redis = @{ url = 'redis://127.0.0.1:16389' } }
        flyway = @{ enabled = $true; url = $database.url; user = $database.username; password = $database.password }
    }
    pettravel = @{
        ai = @{ enabled = $false; knowledge = @{ enabled = $false; warmup = $false } }
        jwt = @{ secret = [Convert]::ToBase64String($secretBytes) }
    }
    aliyun = @{ oss = @{
        endpoint = 'http://127.0.0.1:9'
        'access-key-id' = 'local-placeholder'
        'access-key-secret' = 'local-placeholder'
        'bucket-name' = 'local-placeholder'
    } }
    server = @{ address = '127.0.0.1'; port = $Port; 'server-header' = $marker }
} | ConvertTo-Json -Depth 7 -Compress

Push-Location $repo
try {
    docker compose --project-name pettravel-local -f compose.dev.yml up -d --wait --wait-timeout 150
    if ($LASTEXITCODE -ne 0) { throw 'Local MySQL or Redis failed to start. See docs/development.md.' }
    $local = Join-Path $repo '.local'
    New-Item -ItemType Directory -Path $local -Force | Out-Null
    Set-Content -LiteralPath (Join-Path $local "demo-instance-$Port.txt") -Value $marker -Encoding ascii
    Write-Host "Open http://127.0.0.1:$Port/doc.html after Spring Boot finishes starting."
    & .\mvnw.cmd spring-boot:run
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
