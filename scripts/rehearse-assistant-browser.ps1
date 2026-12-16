[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Jar,
    [Parameter(Mandatory)][string]$EvidenceDirectory,
    [Parameter(Mandatory)][string]$BrowserRuntime,
    [switch]$Agent,
    [string]$ChromePath = (Join-Path $env:ProgramFiles 'Google\Chrome\Application\chrome.exe')
)

$ErrorActionPreference = 'Stop'
$mysql = 'pet-ai007-' + [Guid]::NewGuid().ToString('N').Substring(0, 12)
$redis = "$mysql-cache"
$label = "pettravel.ai007=$mysql"
$children = [Collections.Generic.List[string]]::new()
$app = $null
$ownerPassword = [Guid]::NewGuid().ToString('N')
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$evidence = (Resolve-Path -LiteralPath $EvidenceDirectory).Path

function Invoke-Docker {
    $output = & docker.exe @args
    if ($LASTEXITCODE -ne 0) { throw 'An isolated Docker operation failed.' }
    $output
}

function Get-PortBinding([string]$Container, [int]$Port) {
    $mapping = Invoke-Docker port $Container "$Port/tcp"
    if ($mapping -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Expected a loopback Docker port.' }
    [int]$Matches[1]
}

try {
    $null = Invoke-Docker image inspect 'mysql:8.4' 'redis:7.4-alpine'
    $null = Invoke-Docker run --pull never -d --rm --label $label --name $mysql -p '127.0.0.1::3306' -e 'MYSQL_DATABASE=pettravel_ai007' -e 'MYSQL_USER=rehearsal' -e 'MYSQL_PASSWORD=pet006-local-fixture' -e 'MYSQL_RANDOM_ROOT_PASSWORD=yes' 'mysql:8.4'
    $children.Add($mysql)
    $null = Invoke-Docker run --pull never -d --rm --label $label --name $redis -p '127.0.0.1::6379' 'redis:7.4-alpine'
    $children.Add($redis)
    $dbPort = Get-PortBinding $mysql 3306
    $redisPort = Get-PortBinding $redis 6379
    $until = [DateTime]::UtcNow.AddSeconds(75)
    do {
        $null = & docker.exe exec -e MYSQL_PWD=pet006-local-fixture $mysql mysql -h 127.0.0.1 -u rehearsal -D pettravel_ai007 -e 'SELECT 1' 2>$null
        if ($LASTEXITCODE -eq 0) { break }
        if ([DateTime]::UtcNow -ge $until) { throw 'The rehearsal database did not become ready.' }
        Start-Sleep -Seconds 1
    } while ($true)

    $httpListener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $gatewayListener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try {
        $httpListener.Start()
        $gatewayListener.Start()
        $httpPort = $httpListener.LocalEndpoint.Port
        $gatewayPort = $gatewayListener.LocalEndpoint.Port
    } finally {
        $httpListener.Stop()
        $gatewayListener.Stop()
    }

    $origin = "http://127.0.0.1:$httpPort"
    $gateway = "http://127.0.0.1:$gatewayPort"
    $proxyToken = [Guid]::NewGuid().ToString('N')
    $secret = [byte[]]::new(32)
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($secret) } finally { $random.Dispose() }
    $configuration = @{
        server = @{ address = '127.0.0.1'; port = $httpPort; 'server-header' = $mysql }
        spring = @{
            datasource = @{
                url = "jdbc:mysql://127.0.0.1:$dbPort/pettravel_ai007?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=UTC"
                username = 'rehearsal'; password = 'pet006-local-fixture'
            }
            data = @{ redis = @{ url = "redis://127.0.0.1:$redisPort" } }
            flyway = @{ enabled = $true; locations = @('classpath:db/migration', 'classpath:db/session-cutover') }
        }
        pettravel = @{
            jwt = @{ secret = [Convert]::ToBase64String($secret) }
            sessions = @{ 'booking-mode' = 'SESSION' }
            trade = @{ mode = 'DEMO' }
            ai = @{
                enabled = $true; provider = 'openai-compatible'; 'base-url' = $gateway
                model = 'qwen-plus-2025-12-01'; 'completions-path' = '/v1/chat/completions'
                knowledge = @{
                    enabled = $true; warmup = $false; 'similarity-threshold' = 0.65
                    'embedding-model' = 'text-embedding-v4'; 'embedding-base-url' = $gateway
                    'embeddings-path' = '/v1/embeddings'; 'embedding-batch-size' = 10; dimensions = 1024
                    'index-file' = Join-Path $evidence "$mysql-index.json"
                }
            }
        }
        aliyun = @{ oss = @{ endpoint = 'http://127.0.0.1:9'; 'access-key-id' = 'local-fake'
            'access-key-secret' = 'local-fake'; 'bucket-name' = 'local-fake' } }
    } | ConvertTo-Json -Depth 8 -Compress

    $appLog = Join-Path $evidence 'rehearsal-app.log'
    $launch = @{
        FilePath = Join-Path $env:JAVA_HOME 'bin/java.exe'
        ArgumentList = @('-jar', ('"' + $jarPath + '"'))
        WindowStyle = 'Hidden'; PassThru = $true; RedirectStandardOutput = $appLog
        RedirectStandardError = Join-Path $evidence 'rehearsal-app-errors.log'
        Environment = @{
            SPRING_APPLICATION_JSON = $configuration; PETTRAVEL_AI_API_KEY = $proxyToken
            PETTRAVEL_AI_EMBEDDING_API_KEY = $proxyToken
        }
    }
    function Start-AssistantApp {
    $script:app = Start-Process @launch
    $until = [DateTime]::UtcNow.AddSeconds(70)
    do {
        if ($app.HasExited) { throw 'The rehearsal application exited during startup.' }
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri "$origin/travel/index.html" -TimeoutSec 3
            $ready = $response.Headers['Server'] -eq $mysql -and (Select-String -Path $appLog -Pattern 'Started PetTravelApplication' -Quiet)
        } catch { $ready = $false }
        if ($ready) { break }
        if ([DateTime]::UtcNow -ge $until) { throw 'The rehearsal application did not become ready.' }
        Start-Sleep -Milliseconds 350
    } while ($true)
    }
    Start-AssistantApp
    $driverName = if ($Agent) { 'agent-browser.cjs' } else { 'assistant-browser.cjs' }
    $drive = @{
        FilePath = (Get-Command node.exe).Source
        ArgumentList = @(('"' + (Join-Path $PSScriptRoot $driverName) + '"'), $origin, $gatewayPort, $mysql)
        WindowStyle = 'Hidden'; PassThru = $true; Wait = $true
        Environment = @{ PETTRAVEL_EVAL_PROXY_TOKEN = $proxyToken; PETTRAVEL_ASSISTANT_OWNER_PASSWORD = $ownerPassword; PETTRAVEL_BROWSER_RUNTIME = (Resolve-Path -LiteralPath $BrowserRuntime).Path; PETTRAVEL_ASSISTANT_EVIDENCE = $evidence; PETTRAVEL_CHROME_PATH = (Resolve-Path -LiteralPath $ChromePath).Path }
        RedirectStandardOutput = Join-Path $evidence 'browser.log'
        RedirectStandardError = Join-Path $evidence 'browser-errors.log'
    }
    $driver = Start-Process @drive
    if ($driver.ExitCode -ne 0) { throw 'The browser rehearsal failed.' }
    $app.Kill()
    $app.WaitForExit()
    $launch.RedirectStandardOutput = Join-Path $evidence 'restart-app.log'
    $launch.RedirectStandardError = Join-Path $evidence 'restart-app-errors.log'
    $appLog = $launch.RedirectStandardOutput
    Start-AssistantApp
    $drive.ArgumentList += 'restart'
    $drive.RedirectStandardOutput = Join-Path $evidence 'restart.log'
    $drive.RedirectStandardError = Join-Path $evidence 'restart-errors.log'
    $driver = Start-Process @drive
    if ($driver.ExitCode -ne 0) { throw 'The persistence restart rehearsal failed.' }
} finally {
    if ($null -ne $app -and -not $app.HasExited) { $app.Kill(); $app.WaitForExit() }
    foreach ($container in $children) {
        $json = & docker.exe inspect --format '{{json .Config.Labels}}' $container 2>$null
        if ($LASTEXITCODE -eq 0 -and ($json | ConvertFrom-Json).'pettravel.ai007' -eq $mysql) {
            & docker.exe stop $container | Out-Null
        }
    }
}
