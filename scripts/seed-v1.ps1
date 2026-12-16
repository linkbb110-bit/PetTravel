[CmdletBinding()]
param([Parameter(Mandatory)][string]$EnvironmentFile)

$ErrorActionPreference = 'Stop'
$settings = @{}
foreach ($row in (Get-Content -LiteralPath $EnvironmentFile)) {
    if ($row -match '^([A-Z0-9_]+)=(.*)$') { $settings[$Matches[1]] = $Matches[2] }
}
$port = [int]$settings['PETTRAVEL_DEMO_PORT']
$origin = "http://127.0.0.1:$port"
$auth = Invoke-RestMethod -Uri "$origin/api/user/login" -Method Post -ContentType 'application/json' -Body (
    @{ username = $settings['PETTRAVEL_DEMO_USERNAME']; password = $settings['PETTRAVEL_DEMO_PASSWORD'] } | ConvertTo-Json)
if ($auth.code -ne 0) { throw '演示账号认证未完成。' }
$headers = @{ Authorization = 'Bearer ' + $auth.data }

function Invoke-DemoApi([string]$Path, [string]$Method = 'Get', $Body) {
    $call = @{ Uri = "$origin/api/$Path"; Method = $Method; Headers = $headers }
    if ($null -ne $Body) {
        $call['ContentType'] = 'application/json; charset=utf-8'
        $call['Body'] = $Body | ConvertTo-Json -Compress -Depth 4
    }
    $result = Invoke-RestMethod @call
    if ($result.code -ne 0) { throw '演示数据操作没有成功。' }
    return $result.data
}

$label = '竹林公园轻徒步（演示）'
$found = Invoke-DemoApi 'admin/operations/routes' | Where-Object { $_.title -eq $label } | Select-Object -First 1
if (!$found) {
    $route = Invoke-DemoApi 'route' 'Post' @{ title = $label; price = 58; totalStock = 0; status = 1 }
} else {
    $route = $found.id
}
$scheduled = @(Invoke-DemoApi "admin/routes/$route/sessions")
$fresh = $scheduled | Where-Object { $_.status -eq 1 -and ([DateTimeOffset]$_.startsAt) -gt [DateTimeOffset]::UtcNow }
if (!$fresh) {
    foreach ($offset in @(1, 2)) {
        $start = [DateTimeOffset]::new([DateTime]::UtcNow.Date.AddDays($offset).AddHours(2), [TimeSpan]::Zero)
        $session = Invoke-DemoApi "admin/routes/$route/sessions" 'Post' @{
            startsAt = $start.ToString('yyyy-MM-ddTHH:mm:ssZ')
            endsAt = $start.AddHours(2).ToString('yyyy-MM-ddTHH:mm:ssZ')
            bookingDeadlineAt = $start.AddHours(-2).ToString('yyyy-MM-ddTHH:mm:ssZ')
            price = 58
            totalStock = 12
        }
        $null = Invoke-DemoApi "admin/sessions/$($session.sessionId)/publish" 'Post' @{}
    }
}
Write-Output '演示路线和可售场次已就绪。'
