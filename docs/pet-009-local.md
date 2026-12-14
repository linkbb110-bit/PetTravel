# PET-009 本地交易演示

用仓库里的 `scripts/start-local.ps1` 可直接查看原有网页和演示支付。模拟网关、场次及退款流程使用下面的独立演示环境。准备 JDK 17、Docker Desktop Linux Engine 和支持 `fetch` 的 Node.js 18 或更高版本。 [通用开发指南](development.md)

## 启动应用和模拟器

从 `codex/pet-009-payments` 的工作树根目录执行。命令使用全新临时 MySQL/Redis 容器和环回端口 13319、16390、18081、18089。若名字或端口已被使用，先确认当前资源的用途，再为此环境选用其他名称和端口。已有数据的发布与回退边界见切换演练。 [场次切换演练](pet-009-cutover-rehearsal.md)

```powershell
$ErrorActionPreference = 'Stop'
java -version
docker info --format '{{.ServerVersion}}'
node --version

docker run -d --rm --name pettravel-trade-demo-mysql --label pettravel.trade-demo=true -p 127.0.0.1:13319:3306 -e MYSQL_RANDOM_ROOT_PASSWORD=yes -e MYSQL_DATABASE=pettravel_trade_demo -e MYSQL_USER=trade_demo -e MYSQL_PASSWORD=local-trade-only mysql:8.4
if ($LASTEXITCODE -ne 0) { throw '未能创建本次演示 MySQL' }
docker run -d --rm --name pettravel-trade-demo-redis --label pettravel.trade-demo=true -p 127.0.0.1:16390:6379 redis:7.4-alpine
if ($LASTEXITCODE -ne 0) { throw '未能创建本次演示 Redis' }

$until = (Get-Date).AddSeconds(90)
do {
    docker exec -e MYSQL_PWD=local-trade-only pettravel-trade-demo-mysql mysql -h 127.0.0.1 -u trade_demo -D pettravel_trade_demo -e 'SELECT 1' 2>$null
    if ($LASTEXITCODE -eq 0) { break }
    Start-Sleep -Seconds 2
} while ((Get-Date) -lt $until)
if ($LASTEXITCODE -ne 0) { throw '演示 MySQL 尚未就绪' }

$env:PETTRAVEL_TRADE_PROVIDER_ACCOUNT = 'pettravel-trade-demo'
$env:PETTRAVEL_TRADE_SIMULATOR_KEY = [Guid]::NewGuid().ToString('N')
$env:PETTRAVEL_TRADE_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
$env:PETTRAVEL_TRADE_SIMULATOR_PORT = '18089'
$env:PETTRAVEL_TRADE_CALLBACK_URL = 'http://127.0.0.1:18081/api/payments/webhooks/simulator'
New-Item -ItemType Directory -Path '.local' -Force | Out-Null
$env:PETTRAVEL_TRADE_SIMULATOR_STATE = Join-Path (Get-Location) ('.local/trade-demo-' + [Guid]::NewGuid().ToString('N') + '.json')
$jwtKey = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
$env:SPRING_APPLICATION_JSON = @{
    server = @{ address = '127.0.0.1'; port = 18081 }
    spring = @{
        datasource = @{
            url = 'jdbc:mysql://127.0.0.1:13319/pettravel_trade_demo?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=UTC'
            username = 'trade_demo'; password = 'local-trade-only'
        }
        data = @{ redis = @{ url = 'redis://127.0.0.1:16390' } }
        flyway = @{ enabled = $true; locations = @('classpath:db/migration', 'classpath:db/session-cutover') }
    }
    pettravel = @{
        sessions = @{ 'booking-mode' = 'SESSION' }
        trade = @{
            mode = 'GATEWAY'; 'simulator-url' = 'http://127.0.0.1:18089'
            'provider-account' = $env:PETTRAVEL_TRADE_PROVIDER_ACCOUNT
        }
        jwt = @{ secret = $jwtKey }
        ai = @{ enabled = $false; knowledge = @{ enabled = $false; warmup = $false } }
    }
    aliyun = @{ oss = @{
        endpoint = 'http://127.0.0.1:9'; 'access-key-id' = 'local-placeholder'
        'access-key-secret' = 'local-placeholder'; 'bucket-name' = 'local-placeholder'
    } }
} | ConvertTo-Json -Depth 8 -Compress

$simulator = Start-Process -FilePath (Get-Command node.exe).Source -ArgumentList 'scripts/payment-simulator.cjs' -PassThru -WindowStyle Hidden
try {
    .\mvnw.cmd spring-boot:run
} finally {
    if (!$simulator.HasExited) { $simulator.Kill(); $simulator.WaitForExit() }
}
```

等待 `Started PetTravelApplication` 后打开 [交易演示网页](http://127.0.0.1:18081/travel/index.html)。开发者可在 [接口调试页](http://127.0.0.1:18081/doc.html) 调用路线和场次管理接口。

## 浏览器验收

1. 在网页注册普通用户和演示管理员 `trade_demo_admin`。只在上面的临时数据库将演示管理员授予本地角色，然后重新登录该账号。
2. 用管理员创建已上架路线 `POST /api/route`，通过 `POST /api/admin/routes/{routeId}/sessions` 建场次并调用 `POST /api/admin/sessions/{sessionId}/publish`。场次时间使用带时区的秒精度 ISO 8601。预约截止和出发之间留足应用的完整支付窗口，例如预约截止四小时后、出发一天后。
3. 用普通用户在「我的宠物」建立演示宠物，回到「探索路线」选场次预约。进入「我的订单」，打开「查看支付详情」发起模拟支付。刷新到可用后打开模拟收银台并确认。返回原网页刷新支付状态。
4. 打开「查看退款详情」，选择原因并提交。切换管理员打开「交易管理」的「退款流水」，审核通过。返回普通用户账户刷新退款进度，并核对原订单取消和场次名额恢复。

仅本地演示库授权命令如下。

```powershell
docker exec -e MYSQL_PWD=local-trade-only pettravel-trade-demo-mysql mysql -u trade_demo -D pettravel_trade_demo -e "UPDATE sys_user SET role_type=1,auth_version=auth_version+1 WHERE username='trade_demo_admin'; SELECT ROW_COUNT();"
```

演示结束后先停止 Spring Boot。以下命令会结束这一节创建的临时容器并抛弃该次演示数据。

```powershell
docker stop pettravel-trade-demo-mysql pettravel-trade-demo-redis
```

## 全量测试

```powershell
.\mvnw.cmd clean test
python scripts/verify-surefire.py
```

部分 Windows Docker Desktop 环境可用 `$env:JAVA_TOOL_OPTIONS='-Dapi.version=1.44'` 对齐 docker-java 的 API 版本。浏览器、真实容器及重启恢复证据见 [PET-009 交付记录](pet-009-delivery.md)。
