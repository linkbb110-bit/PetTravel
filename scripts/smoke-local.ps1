[CmdletBinding()]
param([ValidateRange(1024, 65535)][int]$Port = 18080)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$compose = Join-Path $repo 'compose.dev.yml'
$local = Join-Path $repo '.local'
$base = "http://127.0.0.1:$Port"

function Invoke-Api {
    param([string]$Method, [string]$Path, $Data, [string]$Token, [int]$ExpectedStatus = 200)
    $request = @{ Method = $Method; Uri = "$base$Path"; TimeoutSec = 15; ErrorAction = 'Stop' }
    if ($Token) { $request.Headers = @{ Authorization = "Bearer $Token" } }
    if ($null -ne $Data) {
        $request.ContentType = 'application/json; charset=utf-8'
        $request.Body = [Text.Encoding]::UTF8.GetBytes(($Data | ConvertTo-Json -Depth 6 -Compress))
    }
    try {
        $response = Invoke-RestMethod @request
    } catch {
        if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -eq $ExpectedStatus -and $ExpectedStatus -ne 200) {
            return
        }
        $status = if ($_.Exception.Response) { [int]$_.Exception.Response.StatusCode } else { 'unavailable' }
        throw "$Method $Path returned $status (expected $ExpectedStatus)."
    }
    if ($ExpectedStatus -ne 200 -or $response.code -ne 0) {
        throw "$Method $Path did not return the expected API result."
    }
    return $response.data
}

function Invoke-DemoSql([string]$Statement) {
    $result = & docker compose --project-name pettravel-local -f $compose exec -T -e MYSQL_PWD=local-demo-only mysql mysql -N -B -upettravel_local -D pettravel_local -e $Statement
    if ($LASTEXITCODE -ne 0) { throw 'Demo MySQL verification failed.' }
    return $result
}

function Assert-Stock([long]$Route, [int]$Expected) {
    $dbStock = Invoke-DemoSql "SELECT available_stock FROM camp_route WHERE id=$Route"
    $cacheStock = & docker compose --project-name pettravel-local -f $compose exec -T redis redis-cli --raw GET "pettravel:inventory:{$Route}:stock"
    if ($LASTEXITCODE -ne 0 -or [string]$dbStock -ne [string]$Expected -or [string]$cacheStock -ne [string]$Expected) {
        throw "MySQL/Redis stock mismatch for the demo route. Expected $Expected."
    }
}

$container = & docker compose --project-name pettravel-local -f $compose ps -q mysql
if ($LASTEXITCODE -ne 0 -or -not $container) { throw 'Start the isolated PetTravel stack first.' }
$instanceFile = Join-Path $local "demo-instance-$Port.txt"
if (-not (Test-Path -LiteralPath $instanceFile -PathType Leaf)) { throw 'Start this demo using scripts/start-local.ps1 first.' }
$marker = (Get-Content -LiteralPath $instanceFile -Raw).Trim()
$docs = Invoke-WebRequest -UseBasicParsing -Uri "$base/doc.html" -TimeoutSec 15 -MaximumRedirection 0
if ($marker -cnotmatch '^pettravel-local-[0-9a-f]{32}$' -or [string]$docs.Headers['Server'] -cne $marker) {
    throw 'This port is not serving the demo instance started from this worktree.'
}
$web = Invoke-WebRequest -UseBasicParsing -Uri "$base/travel/index.html" -TimeoutSec 15
if ($web.Content -notmatch 'PetTravel' -or [int]$web.StatusCode -ne 200) { throw 'The PetTravel web entry is unavailable.' }
$api = Invoke-RestMethod -Uri "$base/v3/api-docs" -TimeoutSec 15
if (-not $api.paths.PSObject.Properties['/api/ai/knowledge/ask']) { throw 'This is not the delivery baseline API.' }
Write-Host 'PASS OpenAPI and interactive documentation'

$suffix = [Guid]::NewGuid().ToString('N').Substring(0,12)
$user = @{ username = "demo_user_$suffix"; password = [Guid]::NewGuid().ToString('N') }
$admin = @{ username = "demo_admin_$suffix"; password = [Guid]::NewGuid().ToString('N') }
$null = Invoke-Api POST /api/user/register $user
$null = Invoke-Api POST /api/user/register $admin
$userJwt = Invoke-Api POST /api/user/login $user
$oldAdminJwt = Invoke-Api POST /api/user/login $admin
$null = Invoke-Api GET /api/user/me -Token $userJwt
Invoke-Api GET /api/user/me -ExpectedStatus 401
$routeInput = @{ title = "Demo walk $suffix"; price = 20; totalStock = 3; status = 1 }
Invoke-Api POST /api/route $routeInput $userJwt 403

# Promote only the account just created for this isolated local exercise.
$updated = Invoke-DemoSql "UPDATE sys_user SET role_type=1,auth_version=auth_version+1 WHERE username='$($admin.username)' AND role_type=0; SELECT ROW_COUNT();"
if ([string]$updated -ne '1') { throw 'The app must use the isolated demo MySQL container.' }
Invoke-Api GET /api/user/me -Token $oldAdminJwt -ExpectedStatus 401
$adminJwt = Invoke-Api POST /api/user/login $admin
Write-Host 'PASS authentication, admin boundary, and old-token revocation'

$routeId = [long](Invoke-Api POST /api/route $routeInput $adminJwt)
$petId = [long](Invoke-Api POST /api/pets @{ name = 'Mochi'; breed = 'Corgi'; age = 24; vaccineStatus = 1 } $userJwt)
$listed = @(Invoke-Api GET /api/pets -Token $userJwt)
if (-not ($listed | Where-Object { [long]$_.id -eq $petId })) { throw 'Pet is missing from the owner list.' }
$routes = @(Invoke-Api GET /api/route/hot -Token $userJwt)
if (-not ($routes | Where-Object { [long]$_.id -eq $routeId })) { throw 'Demo route is missing from the hot route list.' }
Assert-Stock $routeId 3

$socket = [Net.WebSockets.ClientWebSocket]::new()
$timeLimit = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(20))
try {
    $socket.Options.SetRequestHeader('Authorization', "Bearer $adminJwt")
    [void]$socket.ConnectAsync([uri]"ws://127.0.0.1:$Port/ws/admin", $timeLimit.Token).GetAwaiter().GetResult()
    $booked = Invoke-Api POST "/api/route/book/$routeId" @{ petId = $petId } $userJwt
    $orderId = [long]$booked.orderId
    $buffer = New-Object byte[] 256
    $message = $socket.ReceiveAsync([ArraySegment[byte]]::new($buffer), $timeLimit.Token).GetAwaiter().GetResult()
    if (-not $message.EndOfMessage -or [Text.Encoding]::UTF8.GetString($buffer, 0, $message.Count) -ne "NEW_ORDER:$orderId") {
        throw 'Missing admin WebSocket notification for the demo order.'
    }
} finally {
    $socket.Dispose()
    $timeLimit.Dispose()
}

Assert-Stock $routeId 2
Invoke-Api POST "/api/route/book/$routeId" @{ petId = $petId } $userJwt 409
$null = Invoke-Api POST "/api/order/$orderId/cancel" -Token $userJwt
Assert-Stock $routeId 3
$renewed = Invoke-Api POST "/api/route/book/$routeId" @{ petId = $petId } $userJwt
$paidId = [long]$renewed.orderId
$null = Invoke-Api POST "/api/order/$paidId/pay" -Token $userJwt
$null = Invoke-Api POST "/api/order/$paidId/complete" -Token $adminJwt
$status = Invoke-DemoSql "SELECT order_status FROM appointment_order WHERE id=$paidId"
if ([string]$status -ne '3') { throw 'Paid order did not reach COMPLETED.' }
$mine = Invoke-Api GET /api/order/mine -Token $userJwt
$adminOrders = Invoke-Api GET /api/order/mine -Token $adminJwt
Invoke-Api GET /api/order/mine -ExpectedStatus 401
if (-not ($mine.orders | Where-Object { $_.id -eq [string]$paidId -and $_.orderStatus -eq 3 }) -or
    ($adminOrders.orders | Where-Object { $_.id -eq [string]$paidId })) {
    throw 'The completed order is missing or visible outside its owner account.'
}
Assert-Stock $routeId 2
Write-Host 'PASS pet, route, booking, WebSocket, duplicate guard, cancel, pay, complete, MySQL/Redis stock'

$recommend = @{ budget = 100; petId = $petId; requirements = 'A short dog walk' }
foreach ($path in @('/api/ai/routes/recommend', '/api/ai/routes/recommend/tools')) {
    $result = Invoke-Api POST $path $recommend $userJwt
    if ($result.mode -ne 'RULE_FALLBACK' -or $result.fallbackReason -ne 'NOT_CONFIGURED' -or -not $result.routes) {
        throw "Expected the local no-model fallback at $path."
    }
}
$answer = Invoke-Api POST /api/ai/knowledge/ask @{ question = 'What should I pack?' } $userJwt
if ($answer.mode -ne 'NOT_CONFIGURED') { throw 'Expected the local knowledge endpoint to report NOT_CONFIGURED.' }
Write-Host 'PASS AI fallback and model configuration status'

$loginFile = Join-Path $local 'demo-login.json'
@{ user = $user; admin = $admin; petId = [string]$petId; routeId = [string]$routeId } |
    ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $loginFile -Encoding utf8
Write-Host "Demo login details (local only): $loginFile"
