[CmdletBinding()]
param(
    [string]$ApiBaseUrl = 'http://127.0.0.1:8080',
    [string]$PetId = $env:PETTRAVEL_SMOKE_PET_ID,
    [decimal]$Budget = 100,
    [string]$CandidateSnapshotPath,
    [switch]$IsolatedDatabase
)

$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($env:PETTRAVEL_AI_API_KEY)) {
    Write-Output '{"status":"SKIPPED","reason":"PETTRAVEL_AI_API_KEY is absent; no requests sent"}'
    exit 0
}

$step = 'configuration'
$client = $null
try {
    if (-not $IsolatedDatabase) { throw 'An isolated database must be confirmed' }
    if ([string]::IsNullOrWhiteSpace($env:PETTRAVEL_SMOKE_JWT)) { throw 'JWT environment variable is required' }
    if ([string]::IsNullOrWhiteSpace($env:PETTRAVEL_AI_MODEL)) { throw 'Model name is required' }
    if ($env:PETTRAVEL_AI_PROVIDER -and $env:PETTRAVEL_AI_PROVIDER -ne 'openai-compatible') { throw 'Unsupported provider' }
    $petNumber = 0L
    if (-not [long]::TryParse($PetId, [ref]$petNumber) -or $petNumber -le 0) { throw 'Positive pet ID is required' }
    if ($Budget -lt 0 -or $Budget -gt 1000000 -or [decimal]::Round($Budget, 2) -ne $Budget) { throw 'Invalid budget' }
    $local = [uri]$ApiBaseUrl
    if (-not $local.IsLoopback -or $local.Scheme -notin 'http','https' -or $local.UserInfo -or $local.Query -or $local.Fragment) {
        throw 'Recommendation API must be a loopback development endpoint'
    }
    $base = if ($env:PETTRAVEL_AI_BASE_URL) { $env:PETTRAVEL_AI_BASE_URL } else { 'https://api.openai.com' }
    $provider = [uri]$base
    if (($provider.Scheme -ne 'https' -and -not ($provider.IsLoopback -and $provider.Scheme -eq 'http')) -or
        $provider.UserInfo -or $provider.Query -or $provider.Fragment) { throw 'Provider requires HTTPS or loopback HTTP' }
    $path = if ($env:PETTRAVEL_AI_COMPLETIONS_PATH) { $env:PETTRAVEL_AI_COMPLETIONS_PATH } else { '/v1/chat/completions' }
    if (-not $path.StartsWith('/') -or $path.StartsWith('//') -or $path.Contains('?') -or $path.Contains('#')) { throw 'Invalid completion path' }
    $snapshot = @(Get-Content -LiteralPath $CandidateSnapshotPath -Raw -Encoding UTF8 | ConvertFrom-Json)
    if ($snapshot.Count -lt 1 -or $snapshot.Count -gt 20) { throw 'Expected 1..20 real candidate records' }
    $known = @{}
    foreach ($route in $snapshot) {
        $routeId = [string]$route.routeId
        $routeNumber = 0L
        if (-not [long]::TryParse($routeId, [ref]$routeNumber) -or $routeNumber -le 0 -or $known.ContainsKey($routeId) -or
            [string]::IsNullOrWhiteSpace($route.title) -or $null -eq $route.price -or
            [decimal]$route.price -lt 0 -or [decimal]$route.price -gt $Budget) { throw 'Invalid candidate snapshot' }
        $known[$routeId] = $route
    }

    Add-Type -AssemblyName System.Net.Http
    $handler = [Net.Http.HttpClientHandler]::new()
    $handler.AllowAutoRedirect = $false
    $client = [Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(15)

    function Send-Json([string]$Url, [object]$Payload, [string]$Bearer) {
        $request = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::Post, $Url)
        $request.Headers.Authorization = [Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $Bearer)
        $request.Content = [Net.Http.StringContent]::new(($Payload | ConvertTo-Json -Depth 8 -Compress), [Text.Encoding]::UTF8, 'application/json')
        $watch = [Diagnostics.Stopwatch]::StartNew()
        $response = $null
        try {
            $response = $client.SendAsync($request).GetAwaiter().GetResult()
            $text = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            $watch.Stop()
            if (-not $response.IsSuccessStatusCode) {
                Write-Output ([pscustomobject]@{ ok=$false; status=[int]$response.StatusCode; elapsedMs=$watch.ElapsedMilliseconds })
            } else {
                Write-Output ([pscustomobject]@{ ok=$true; status=[int]$response.StatusCode; elapsedMs=$watch.ElapsedMilliseconds; data=($text | ConvertFrom-Json) })
            }
        } finally {
            if ($response) { $response.Dispose() }
            $request.Dispose()
        }
    }

    $step = 'minimal-provider-request'
    $minimal = Send-Json ($base.TrimEnd('/') + $path) @{
        model=$env:PETTRAVEL_AI_MODEL; max_tokens=32; temperature=0
        messages=@(@{role='user';content='Reply with a JSON object containing ok=true. No explanation.'})
    } $env:PETTRAVEL_AI_API_KEY
    if (-not $minimal.ok) {
        Write-Output ([pscustomobject]@{status='FAILED';step=$step;httpStatus=$minimal.status;elapsedMs=$minimal.elapsedMs} | ConvertTo-Json -Compress)
        exit 1
    }
    $answer = $minimal.data.choices[0].message.content | ConvertFrom-Json
    if ($answer.ok -ne $true) { throw 'Minimal structured response did not match' }
    Write-Output ([pscustomobject]@{status='PASSED';step=$step;model=$env:PETTRAVEL_AI_MODEL;elapsedMs=$minimal.elapsedMs
        promptTokens=$minimal.data.usage.prompt_tokens;completionTokens=$minimal.data.usage.completion_tokens;totalTokens=$minimal.data.usage.total_tokens} | ConvertTo-Json -Compress)

    $step = 'recommendation-endpoint'
    $result = Send-Json ($ApiBaseUrl.TrimEnd('/') + '/api/ai/routes/recommend') @{
        budget=$Budget;petId=$PetId;requirements='Prefer an affordable relaxed outing. Rank only the supplied routes.'
    } $env:PETTRAVEL_SMOKE_JWT
    if (-not $result.ok -or $result.data.code -ne 0 -or $result.data.data.mode -ne 'MODEL') { throw 'Endpoint did not return a model recommendation' }
    $routes = @($result.data.data.routes)
    if ($routes.Count -lt 1 -or $routes.Count -gt 3) { throw 'Unexpected result count' }
    $seen = @{}
    foreach ($route in $routes) {
        $id = [string]$route.routeId
        if (-not $known.ContainsKey($id) -or $seen.ContainsKey($id)) { throw 'Returned ID is not a distinct candidate' }
        if ($route.title -cne $known[$id].title -or [decimal]$route.price -ne [decimal]$known[$id].price) { throw 'Database fields do not match snapshot' }
        $seen[$id] = $true
    }
    Write-Output ([pscustomobject]@{status='PASSED';step=$step;model=$env:PETTRAVEL_AI_MODEL;elapsedMs=$result.elapsedMs;routeCount=$routes.Count
        usage='See safe AI model call telemetry in application logs'} | ConvertTo-Json -Compress)
} catch {
    # Exception messages and HTTP bodies can contain credentials or private data: never print them.
    Write-Output ([pscustomobject]@{status='FAILED';step=$step;reason='Check configuration or provider compatibility; raw diagnostics suppressed'} | ConvertTo-Json -Compress)
    exit 1
} finally {
    if ($client) { $client.Dispose() }
}
