[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Jar,
    [Parameter(Mandatory)][string]$EvidenceDirectory,
    [Parameter(Mandatory)][string]$BrowserRuntime,
    [string]$ChromePath = (Join-Path $env:ProgramFiles 'Google\Chrome\Application\chrome.exe')
)

$ErrorActionPreference = 'Stop'
$mysql = 'pet-ai008-' + [Guid]::NewGuid().ToString('N').Substring(0, 12)
$redis = "$mysql-cache"
$qdrant = "$mysql-vector"
$label = "pettravel.ai008=$mysql"
$children = [Collections.Generic.List[string]]::new()
$app = $null
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$evidence = (Resolve-Path -LiteralPath $EvidenceDirectory).Path
$password = [Guid]::NewGuid().ToString('N')

function Invoke-Docker {
    $result = & docker.exe @args
    if ($LASTEXITCODE -ne 0) { throw 'Isolated Docker command failed.' }
    $result
}

function Port([string]$Container, [int]$Internal) {
    $binding = Invoke-Docker port $Container "$Internal/tcp"
    if ($binding -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Expected the isolated loopback port.' }
    [int]$Matches[1]
}

function Start-KnowledgeApp($launch, $origin, $appLog) {
    $script:app = Start-Process @launch
    $until = [DateTime]::UtcNow.AddSeconds(80)
    while ([DateTime]::UtcNow -lt $until) {
        if ($script:app.HasExited) { throw "Isolated application failed to start. See $appLog." }
        try {
            $response = Invoke-WebRequest -Uri "$origin/travel/index.html" -TimeoutSec 3
            if (($response.Headers['Server'] -eq $mysql) -and (Select-String -LiteralPath $appLog -Pattern 'Started PetTravelApplication' -Quiet)) { return }
        } catch { }
        Start-Sleep -Milliseconds 400
    }
    throw 'Isolated application did not become ready.'
}

try {
    $null = Invoke-Docker image inspect 'mysql:8.4' 'redis:7.4-alpine' 'qdrant/qdrant:v1.16.3'
    $null = Invoke-Docker run --pull never -d --rm --label $label --name $mysql -p '127.0.0.1::3306' -e 'MYSQL_DATABASE=pettravel_ai008' -e 'MYSQL_USER=rehearsal' -e 'MYSQL_PASSWORD=pet006-local-fixture' -e 'MYSQL_RANDOM_ROOT_PASSWORD=yes' 'mysql:8.4'
    $children.Add($mysql)
    $null = Invoke-Docker run --pull never -d --rm --label $label --name $redis -p '127.0.0.1::6379' 'redis:7.4-alpine'
    $children.Add($redis)
    $null = Invoke-Docker run --pull never -d --rm --label $label --name $qdrant -p '127.0.0.1::6333' -e 'QDRANT__TELEMETRY_DISABLED=true' 'qdrant/qdrant:v1.16.3'
    $children.Add($qdrant)
    $dbPort = Port $mysql 3306
    $cachePort = Port $redis 6379
    $vectorPort = Port $qdrant 6333
    $until = [DateTime]::UtcNow.AddSeconds(75)
    do {
        $null = & docker.exe exec -e MYSQL_PWD=pet006-local-fixture $mysql mysql -h 127.0.0.1 -u rehearsal -D pettravel_ai008 -e 'SELECT 1' 2>$null
        if ($LASTEXITCODE -eq 0) { break }
        if ([DateTime]::UtcNow -ge $until) { throw 'MySQL readiness failed.' }
        Start-Sleep -Seconds 1
    } while ($true)
    if ((Invoke-Docker exec $redis redis-cli ping) -ne 'PONG') { throw 'Redis readiness failed.' }
    $null = Invoke-WebRequest -Uri "http://127.0.0.1:$vectorPort/readyz" -TimeoutSec 5

    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try { $listener.Start(); $port = $listener.LocalEndpoint.Port } finally { $listener.Stop() }
    $origin = "http://127.0.0.1:$port"
    $jwtSecret = [byte[]]::new(32)
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($jwtSecret) } finally { $random.Dispose() }
    $configuration = @{
        server = @{ address = '127.0.0.1'; port = $port; 'server-header' = $mysql }
        spring = @{
            datasource = @{
                url = "jdbc:mysql://127.0.0.1:$dbPort/pettravel_ai008?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=UTC"
                username = 'rehearsal'; password = 'pet006-local-fixture'
            }
            data = @{ redis = @{ url = "redis://127.0.0.1:$cachePort" } }
            flyway = @{ enabled = $true; locations = @('classpath:db/migration', 'classpath:db/session-cutover') }
        }
        pettravel = @{
            jwt = @{ secret = [Convert]::ToBase64String($jwtSecret) }
            sessions = @{ 'booking-mode' = 'SESSION' }
            trade = @{ mode = 'DEMO' }
            ai = @{ enabled = $false; knowledge = @{
                enabled = $false; managed = @{
                    enabled = $true; deterministic = $true; 'qdrant-url' = "http://127.0.0.1:$vectorPort"
                    directory = (Join-Path $evidence "$mysql-files")
                }
            } }
        }
        aliyun = @{ oss = @{ endpoint = 'http://127.0.0.1:9'; 'access-key-id' = 'local-fake'
            'access-key-secret' = 'local-fake'; 'bucket-name' = 'local-fake' } }
    } | ConvertTo-Json -Depth 10 -Compress
    $appLog = Join-Path $evidence 'knowledge-app.log'
    $launch = @{
        FilePath = Join-Path $env:JAVA_HOME 'bin/java.exe'
        ArgumentList = @('-jar', ('"' + $jarPath + '"'))
        WindowStyle = 'Hidden'; PassThru = $true
        RedirectStandardOutput = $appLog; RedirectStandardError = Join-Path $evidence 'knowledge-app-errors.log'
        Environment = @{ SPRING_APPLICATION_JSON = $configuration; PETTRAVEL_KB_QDRANT_API_KEY = '' }
    }
    Start-KnowledgeApp $launch $origin $appLog
    $driver = @{
        FilePath = (Get-Command node.exe).Source
        ArgumentList = @(('"' + (Join-Path $PSScriptRoot 'knowledge-browser.cjs') + '"'), $origin, $mysql)
        WindowStyle = 'Hidden'; PassThru = $true; Wait = $true
        Environment = @{ PETTRAVEL_KB_OWNER_PASSWORD = $password; PETTRAVEL_KB_EVIDENCE = $evidence
            PETTRAVEL_BROWSER_RUNTIME = (Resolve-Path -LiteralPath $BrowserRuntime).Path
            PETTRAVEL_CHROME_PATH = (Resolve-Path -LiteralPath $ChromePath).Path }
        RedirectStandardOutput = Join-Path $evidence 'knowledge-browser.log'
        RedirectStandardError = Join-Path $evidence 'knowledge-browser-errors.log'
    }
    if ((Start-Process @driver).ExitCode -ne 0) { throw 'Browser knowledge scenario failed.' }
    $app.Kill()
    $app.WaitForExit()
    # 在应用进程离线期间重新登记测试任务，启动后必须从 MySQL 巡检恢复。
    $requeue = "UPDATE kb_job j JOIN kb_version v ON v.id=j.version_id JOIN kb_document d ON d.id=v.document_id SET j.state='PENDING',j.attempts=0,j.generation=NULL,j.lease_until=NULL,j.available_at=UTC_TIMESTAMP(6),j.error_code=NULL WHERE d.name='重启恢复任务'; SELECT ROW_COUNT()"
    if ((Invoke-Docker exec -e MYSQL_PWD=pet006-local-fixture $mysql mysql -N -B --default-character-set=utf8mb4 -urehearsal -Dpettravel_ai008 -e $requeue) -ne '1') {
        throw 'Expected one isolated restart fixture task.'
    }
    $appLog = Join-Path $evidence 'knowledge-restart-app.log'
    $launch.RedirectStandardOutput = $appLog
    $launch.RedirectStandardError = Join-Path $evidence 'knowledge-restart-app-errors.log'
    Start-KnowledgeApp $launch $origin $appLog
    $driver.ArgumentList += 'restart'
    $driver.RedirectStandardOutput = Join-Path $evidence 'knowledge-restart.log'
    $driver.RedirectStandardError = Join-Path $evidence 'knowledge-restart-errors.log'
    if ((Start-Process @driver).ExitCode -ne 0) { throw 'Application restart verification failed.' }
} finally {
    if ($null -ne $app -and -not $app.HasExited) { $app.Kill(); $app.WaitForExit() }
    foreach ($container in $children) {
        $json = & docker.exe inspect --format '{{json .Config.Labels}}' $container 2>$null
        if ($LASTEXITCODE -eq 0 -and ($json | ConvertFrom-Json).'pettravel.ai008' -eq $mysql) {
            & docker.exe stop $container | Out-Null
        }
    }
}
