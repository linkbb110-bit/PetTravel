const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { execFileSync } = require('node:child_process');
const { createServer } = require('node:http');
const { once } = require('node:events');
const { join } = require('node:path');
const { chromium } = require(process.env.PETTRAVEL_BROWSER_RUNTIME);

const [app, modelPort, mysql, phase] = process.argv.slice(2);
assert.match(app, /^http:\/\/127\.0\.0\.1:\d+$/);
assert.match(mysql, /^pet-ai007-[0-9a-f]{12}$/);
const owner = { username: 'agent_browser', password: process.env.PETTRAVEL_ASSISTANT_OWNER_PASSWORD };
const admin = { username: 'agent_operator', password: randomUUID() };
const home = app + '/travel/index.html#assistant';
const evidence = process.env.PETTRAVEL_ASSISTANT_EVIDENCE;
let modelRequests = 0;

async function api(path, { body, jwt, status = 200 } = {}) {
    const response = await fetch(app + '/api/' + path, { method: body === undefined ? 'GET' : 'POST',
        headers: { 'Content-Type': 'application/json', ...(jwt ? { Authorization: 'Bearer ' + jwt } : {}) },
        body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(10000) });
    const tokens = /"(?:[^"\\]|\\[\s\S])*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g;
    const result = JSON.parse((await response.text()).replace(tokens,
        token => /^-?\d{16,}$/.test(token) ? JSON.stringify(token) : token));
    assert.equal(response.status, status, path + ' (' + result.code + ')');
    if (status === 200) assert.equal(result.code, 0);
    return result.data;
}

function sql(query) {
    return execFileSync('docker', ['exec', '-e', 'MYSQL_PWD=pet006-local-fixture', mysql, 'mysql',
        '-N', '-B', '-urehearsal', '-Dpettravel_ai007', '-e', query], { encoding: 'utf8' }).trim();
}

function stock(sessionId, bookings, remaining) {
    assert.match(sessionId, /^[1-9]\d{0,18}$/);
    assert.deepEqual(sql('SELECT COUNT(*) FROM appointment_order; SELECT available_stock FROM route_session WHERE id='
        + sessionId).split(/\r?\n/), [String(bookings), String(remaining)]);
    assert.equal(execFileSync('docker', ['exec', mysql + '-cache', 'redis-cli', '--raw',
        'GET', 'pettravel:session-inventory:{' + sessionId + '}:stock'], { encoding: 'utf8' }).trim(), String(remaining));
}

async function seed() {
    for (const account of [owner, admin]) await api('user/register', { body: account });
    assert.equal(sql("UPDATE sys_user SET role_type=1, auth_version=auth_version+1 WHERE username='agent_operator'; SELECT ROW_COUNT();"), '1');
    const ownerJwt = await api('user/login', { body: owner });
    const adminJwt = await api('user/login', { body: admin });
    for (const name of ['豆包', '麦芽']) {
        await api('pets', { jwt: ownerJwt, body: { name, breed: '犬', age: 20, vaccineStatus: 1 } });
    }
    const route = await api('route', { jwt: adminJwt, body: { title: '青禾公园短线', price: 58, totalStock: 5, status: 1 } });
    const now = new Date();
    const start = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate() + 5, 1));
    const session = await api('admin/routes/' + route + '/sessions', { jwt: adminJwt, body: {
        startsAt: start, endsAt: new Date(+start + 7200000), bookingDeadlineAt: new Date(+start - 3600000), price: 58, totalStock: 3
    } });
    await api('admin/sessions/' + session.sessionId + '/publish', { jwt: adminJwt, body: {} });
    return { date: start.toISOString().slice(0, 10), sessionId: session.sessionId };
}

async function provider() {
    const server = createServer(async (request, response) => {
        try {
            assert.equal(request.headers.authorization, 'Bearer ' + process.env.PETTRAVEL_EVAL_PROXY_TOKEN);
            const parts = [];
            for await (const chunk of request) parts.push(chunk);
            const payload = JSON.parse(Buffer.concat(parts).toString('utf8'));
            if (request.url === '/v1/embeddings') {
                response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({
                    object: 'list', model: 'text-embedding-v4', data: payload.input.map((text, index) => {
                        const embedding = Array(1024).fill(0);
                        embedding[/装备|准备|饮水/.test(text) ? 0 : 1] = 1;
                        return { index, embedding, object: 'embedding' };
                    })
                }));
                return;
            }
            assert.equal(request.url, '/v1/chat/completions');
            assert.equal(Boolean(payload.stream), false);
            assert.equal(payload.tools?.length || 0, 0);
            modelRequests++;
            const input = JSON.parse(payload.messages.find(message => message.role === 'user').content);
            await new Promise(resolve => setTimeout(resolve, 450));
            const result = input.passages
                ? { chunkIds: [input.passages[0].chunkId] }
                : { sessions: [{ routeId: '999998', sessionId: '999999' }] };
            response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({
                id: 'agent-loopback', object: 'chat.completion', created: 0, model: 'qwen-plus-2025-12-01',
                choices: [{ index: 0, finish_reason: 'stop',
                    message: { role: 'assistant', content: JSON.stringify(result) } }],
                usage: { prompt_tokens: 120, completion_tokens: 20, total_tokens: 140 }
            }));
        } catch (error) {
            console.error('PROVIDER_PROTOCOL', error.name);
            response.writeHead(500).end('{}');
        }
    });
    server.listen(Number(modelPort), '127.0.0.1');
    await once(server, 'listening');
    return server;
}

async function login(page) {
    await page.goto(home);
    await page.getByRole('button', { name: '登录 / 注册' }).first().click();
    const modal = page.getByRole('dialog');
    await modal.getByLabel('用户名').fill(owner.username);
    await modal.getByLabel('密码').fill(owner.password);
    await modal.getByRole('button', { name: '登录', exact: true }).click();
    await page.getByRole('button', { name: '新建对话' }).waitFor();
}

async function run(browser, fixture, size, pet, bookings) {
    const page = await browser.newPage({ viewport: size });
    page.setDefaultTimeout(14000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.name));
    await login(page);
    assert.match(await page.title(), /AI 出行助手/);
    const priorChats = await page.locator('.assistant-session').count();
    await page.getByRole('button', { name: '新建对话' }).click();
    await page.waitForFunction(count => document.querySelectorAll('.assistant-session').length === count, priorChats + 1);
    const panel = page.locator('.agent-panel');
    if (!(await panel.getByLabel('出行需求').isVisible())) {
        await panel.locator('summary').first().click();
    }
    await panel.getByLabel('出行需求').fill('带' + pet + '出行，预算 60 元，' + fixture.date
        + ' 09:00-12:00，地区：青禾公园，偏好：散步，知识：第一次带宠物出门要准备哪些装备？');
    const sseResult = page.waitForResponse(response => response.url().endsWith('/events') && response.ok())
        .then(response => ({ response }), error => ({ error }));
    const [started] = await Promise.all([
        page.waitForResponse(response => response.url().endsWith('/agent/tasks') && response.request().method() === 'POST'),
        panel.getByRole('button', { name: '生成出行方案' }).click()
    ]);
    assert.equal(started.status(), 200, 'Agent task creation');
    const sse = await sseResult;
    assert.ok(sse.response, 'Agent SSE connection; UI status: ' + await panel.locator('.assistant-status').textContent());
    assert.match(sse.response.headers()['content-type'], /text\/event-stream/);
    await panel.getByRole('heading', { name: '青禾公园短线' }).waitFor();
    await panel.getByText('查询时校验通过').waitFor();
    await panel.getByText('出行知识来源').waitFor();
    await panel.getByText(/候选排序.*已核对候选白名单/).waitFor();
    stock(fixture.sessionId, bookings, 3 - bookings);
    const name = size.width > 500 ? 'desktop' : 'mobile';
    await panel.locator('.agent-card').scrollIntoViewIfNeeded();
    await page.screenshot({ path: join(evidence, 'agent-' + name + '-proposal.png') });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true);
    await panel.getByRole('button', { name: '核对并预约' }).click();
    const modal = page.getByRole('dialog');
    await modal.getByText(/青禾公园短线/).waitFor();
    stock(fixture.sessionId, bookings, 3 - bookings);
    await modal.getByRole('button', { name: '确认预约', exact: true }).click();
    await panel.getByText('已创建预约单', { exact: true }).waitFor();
    stock(fixture.sessionId, bookings + 1, 2 - bookings);
    await panel.getByRole('button', { name: '查看订单详情' }).click();
    await modal.getByText(/订单 #\d+/).waitFor();
    await page.screenshot({ path: join(evidence, 'agent-' + name + '-order.png') });
    await modal.getByRole('link', { name: '前往我的订单' }).click();
    await page.getByRole('heading', { name: '我的订单', exact: true }).waitFor();
    assert.deepEqual(errors, []);
    console.log(name + ' proposal, SSE, explicit confirmation, order detail, MySQL/Redis stock passed');
    await page.context().close();
}

async function main() {
    const server = await provider();
    const browser = await chromium.launch({ executablePath: process.env.PETTRAVEL_CHROME_PATH,
        headless: true, args: ['--disable-background-networking'] });
    try {
        if (phase === 'restart') {
            const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
            await login(page);
            const panel = page.locator('.agent-panel');
            await panel.getByRole('button', { name: '查看订单详情' }).waitFor();
            assert.equal(sql('SELECT COUNT(*) FROM appointment_order'), '2');
            console.log('application restart restored booked Agent task and both orders');
            return;
        }
        const fixture = await seed();
        await run(browser, fixture, { width: 1440, height: 900 }, '豆包', 0);
        await run(browser, fixture, { width: 390, height: 844 }, '麦芽', 1);
        assert.ok(modelRequests >= 4);
        console.log('loopback Chat requests ' + modelRequests + '; fabricated session rejected by server whitelist');
    } finally {
        await browser.close();
        server.closeAllConnections();
        await new Promise(resolve => server.close(resolve));
    }
}

main().catch(error => {
    console.error(error.stack);
    process.exitCode = 1;
});
