'use strict';
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { readFileSync, writeFileSync } = require('node:fs');
const { join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { chromium } = require(process.env.PETTRAVEL_BROWSER_RUNTIME);

const [configuration, evidence, mode] = process.argv.slice(2);
const settings = new Map(readFileSync(configuration, 'utf8').split(/\r?\n/)
    .filter(line => /^[A-Z_0-9]+=/.test(line)).map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]));
const origin = 'http://127.0.0.1:' + Number(settings.get('PETTRAVEL_DEMO_PORT'));
const checkpoint = join(evidence, 'v1-browser-facts.json');
const suffix = randomUUID().slice(0, 7);
const actor = { username: 'v1_user_' + suffix, password: randomUUID() };
const other = { username: 'v1_other_' + suffix, password: randomUUID() };
const admin = { username: settings.get('PETTRAVEL_DEMO_USERNAME'), password: settings.get('PETTRAVEL_DEMO_PASSWORD') };
const title = '青禾体验路线' + suffix;
const fixture = join(__dirname, '../src/main/resources/static/travel/favicon.png');
const china = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' });

async function api(path, { body, method = body === undefined ? 'GET' : 'POST', token, status = 200 } = {}) {
    const response = await fetch(origin + '/api/' + path, { method, redirect: 'error',
        headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: 'Bearer ' + token } : {}) },
        body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(8000) });
    const raw = await response.text();
    const tokens = /"(?:[^"\\]|\\[\s\S])*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g;
    const data = JSON.parse(raw.replace(tokens, value => /^-?\d{16,}$/.test(value) ? JSON.stringify(value) : value));
    assert.equal(response.status, status, method + ' ' + path + ' returned business code ' + data.code);
    if (status === 200) assert.equal(data.code, 0, path);
    return data.data;
}

function loginApi(person) { return api('user/login', { body: person }); }

async function eventually(read, predicate, label) {
    for (let i = 0; i < 30; i++) {
        const value = await read();
        if (predicate(value)) return value;
        await delay(350);
    }
    throw new Error('Persistent state did not reach ' + label);
}

async function pageAt(page, hash, heading) {
    const opened = page.locator('#dialog[open] #close-dialog');
    if (await opened.count()) await opened.click();
    await page.goto(origin + '/travel/index.html#' + hash);
    if (heading) await page.getByRole('heading', { name: heading, exact: true }).waitFor();
}

async function loginBrowser(page, person, register = false) {
    await pageAt(page, 'routes');
    await page.getByRole('button', { name: '登录 / 注册' }).first().click();
    const dialog = page.getByRole('dialog');
    if (register) await dialog.getByRole('button', { name: '创建账号' }).click();
    await dialog.getByLabel('用户名').fill(person.username);
    await dialog.getByLabel('密码').fill(person.password);
    await dialog.getByRole('button', { name: register ? '注册并登录' : '登录', exact: true }).click();
    await page.getByRole('button', { name: '退出', exact: true }).waitFor();
}

async function createRoute(page, token) {
    await pageAt(page, 'operations', '运营工作台');
    await page.getByLabel('工作台模块').selectOption('routes');
    await page.getByRole('button', { name: '新建路线', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByLabel('路线标题').fill(title);
    await dialog.getByLabel('路线参考价（元）').fill('58');
    await dialog.getByLabel('发布状态').selectOption('1');
    await dialog.getByRole('button', { name: '保存路线' }).click();
    const row = page.locator('article').filter({ has: page.getByRole('heading', { name: title, exact: true }) });
    await row.getByRole('button', { name: '管理场次' }).click();
    await dialog.getByRole('button', { name: '新建场次' }).waitFor();
    const route = (await api('admin/operations/routes', { token })).find(item => item.title === title);
    assert.ok(route);
    const soon = new Date(Date.now() + 46 * 60_000);
    const later = new Date(Date.now() + 48 * 3600_000);
    for (const time of [soon, later]) {
        await dialog.getByRole('button', { name: '新建场次' }).click();
        const local = value => china.format(new Date(value)).replace(' ', 'T');
        await dialog.getByLabel('开始时间（北京时间）').fill(local(+time));
        await dialog.getByLabel('结束时间（北京时间）').fill(local(+time + 2 * 3600_000));
        await dialog.getByLabel('预约截止（北京时间）').fill(local(+time - 24 * 60_000));
        await dialog.getByLabel('场次容量').fill('2');
        await dialog.getByRole('button', { name: '保存场次' }).click();
        await dialog.getByRole('button', { name: '发布场次' }).click();
        await dialog.getByText(/已发布 · 可用 2/).first().waitFor();
        await eventually(() => api('admin/routes/' + route.id + '/sessions', { token }),
            rows => rows.filter(slot => slot.status === 1).length === (time === soon ? 1 : 2), 'published sessions');
    }
    const slots = (await api('admin/routes/' + route.id + '/sessions', { token }))
        .sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt));
    assert.equal(slots.length, 2);
    return { route, slots };
}

async function createPet(page, token, name) {
    await pageAt(page, 'pets', '我的宠物');
    await page.getByRole('button', { name: '添加宠物', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByLabel('昵称').fill(name);
    await dialog.getByLabel('品种').fill('犬');
    await dialog.getByLabel('年龄（月）').fill('18');
    await dialog.getByRole('button', { name: '保存档案' }).click();
    const row = page.locator('article').filter({ has: page.getByRole('heading', { name, exact: true }) });
    await row.getByRole('button', { name: '疫苗资质' }).click();
    const pet = (await api('pets', { token })).find(entry => entry.name === name);
    assert.equal(pet.vaccineStatus, 0);
    await dialog.getByLabel('资质说明').fill('浏览器验收用资质照片');
    await dialog.locator('input[type=file]').setInputFiles(fixture);
    await dialog.getByRole('button', { name: '提交资质' }).click();
    await page.getByText('资质已提交，等待管理员审核。').waitFor();
    return { pet, request: await api('pets/' + pet.id + '/qualification', { token }) };
}

async function approve(page, entry) {
    await pageAt(page, 'operations', '运营工作台');
    await page.getByLabel('工作台模块').selectOption('qualifications');
    const row = page.locator('article').filter({ has: page.getByRole('heading', { name: entry.pet.name, exact: true }) });
    await row.getByRole('button', { name: '审核资质' }).click();
    await page.getByRole('dialog').getByLabel('审核说明').fill('已核对隔离验收材料');
    await page.getByRole('dialog').getByRole('button', { name: '提交审核' }).click();
    await row.waitFor({ state: 'hidden' });
}

async function bookTraditional(page, token, route, slot, pet) {
    await pageAt(page, 'routes', '探索路线');
    const card = page.locator('.route-card').filter({ has: page.getByRole('heading', { name: route.title, exact: true }) });
    await card.getByRole('button', { name: '收藏路线' }).click();
    await page.getByText('已收藏，可在「我的收藏」查看。').waitFor();
    await pageAt(page, 'favorites', '我的收藏');
    await page.getByRole('heading', { name: route.title, exact: true }).waitFor();
    await pageAt(page, 'routes', '探索路线');
    await card.getByRole('button', { name: '查看路线' }).click();
    const dialog = page.getByRole('dialog');
    const date = china.format(new Date(slot.startsAt)).slice(0, 10);
    await dialog.getByLabel('出行日期（北京时间）').fill(date);
    await dialog.getByLabel('出行场次').selectOption(slot.sessionId);
    await dialog.getByLabel('出游宠物').selectOption(String(pet.id));
    await dialog.getByRole('button', { name: '确认预约', exact: true }).click();
    await page.getByRole('heading', { name: '我的订单', exact: true }).waitFor();
    const row = (await api('order/mine', { token })).orders.find(order => order.sessionId === slot.sessionId);
    assert.ok(row);
    return row;
}

async function bookAgent(page, token, route, slot, pet) {
    await pageAt(page, 'assistant', 'AI 出行助手');
    await page.getByRole('button', { name: '新建对话' }).click();
    const area = page.locator('.agent-panel');
    await area.locator('summary').first().click();
    const date = china.format(new Date(slot.startsAt)).slice(0, 10);
    await area.getByLabel('出行需求').fill('带' + pet.name + '出行，预算 70 元，' + date + '，地区：' + route.title);
    await area.getByRole('button', { name: '生成出行方案' }).click();
    await area.getByRole('button', { name: '核对并预约' }).waitFor();
    assert.equal((await api('order/mine', { token })).orders.some(order => order.sessionId === slot.sessionId), false);
    await area.locator('.agent-card').scrollIntoViewIfNeeded();
    await page.screenshot({ path: join(evidence, 'v1-mobile-agent.png') });
    await area.getByRole('button', { name: '核对并预约' }).click();
    await page.getByRole('dialog').getByRole('button', { name: '确认预约', exact: true }).click();
    await area.getByRole('button', { name: '查看订单详情' }).waitFor();
    const row = (await api('order/mine', { token })).orders.find(order => order.sessionId === slot.sessionId);
    assert.ok(row);
    return row;
}

function orderCard(page, id) {
    return page.locator('article.data-row').filter({ has: page.getByText('订单 #' + id, { exact: true }) });
}

async function pay(page, token, order) {
    await pageAt(page, 'orders', '我的订单');
    await orderCard(page, order.id).getByRole('button', { name: '查看支付详情' }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByRole('button', { name: '发起模拟支付', exact: true }).click();
    const checkout = await eventually(() => api('orders/' + order.id + '/payments', { token }),
        rows => rows[0]?.status === 'OPEN', 'OPEN payment');
    if (await dialog.getByRole('link', { name: '前往模拟收银台' }).count() === 0) {
        await dialog.getByRole('button', { name: '刷新支付状态' }).click();
    }
    const newPage = page.context().waitForEvent('page');
    await dialog.getByRole('link', { name: '前往模拟收银台' }).click();
    const cashier = await newPage;
    await cashier.getByRole('heading', { name: 'PetTravel 模拟收银台' }).waitFor();
    await cashier.getByRole('button', { name: '确认模拟付款' }).click();
    await eventually(() => api('order/' + order.id, { token }), row => row.orderStatus === 1, 'paid order after Webhook');
    await cashier.close();
    await page.locator('#close-dialog').click();
    return checkout[0].merchantPaymentNo;
}

async function checkinAndReview(user, adminPage, token, order) {
    await pageAt(user, 'notices', '消息中心');
    await user.getByText('预约单 #' + order.id, { exact: true }).waitFor();
    await user.getByRole('button', { name: '标为已读' }).first().click();
    await user.getByText('已读', { exact: true }).first().waitFor();
    await pageAt(user, 'orders', '我的订单');
    await orderCard(user, order.id).getByRole('button', { name: '签到凭证' }).click();
    const code = await user.getByRole('dialog').getByLabel('签到码').inputValue();
    await user.locator('#close-dialog').click();
    await pageAt(adminPage, 'operations', '运营工作台');
    await adminPage.getByLabel('工作台模块').selectOption('orders');
    await adminPage.getByRole('button', { name: '核验签到凭证' }).click();
    const dialog = adminPage.getByRole('dialog');
    await dialog.getByLabel('签到码').fill(code);
    await dialog.getByRole('button', { name: '确认核销' }).click();
    await dialog.getByRole('heading', { name: '已完成核销' }).waitFor();
    assert.equal((await api('order/' + order.id, { token })).orderStatus, 3);
    await pageAt(user, 'orders', '我的订单');
    await user.getByRole('button', { name: '刷新订单', exact: true }).click();
    await orderCard(user, order.id).getByRole('button', { name: '评价路线' }).click();
    await user.getByRole('dialog').getByLabel('出行感受').fill('浏览器验收已完成，路线信息清楚。');
    await user.getByRole('dialog').getByRole('button', { name: '保存评价' }).click();
    await user.getByText('评价已保存。').waitFor();
}

async function refund(user, operator, token, adminToken, order, routeId, sessionId) {
    await pageAt(user, 'orders', '我的订单');
    await orderCard(user, order.id).getByRole('button', { name: '查看退款详情' }).click();
    const dialog = user.getByRole('dialog');
    await dialog.getByRole('button', { name: '申请退款' }).click();
    await dialog.getByLabel('退款原因').selectOption('CHANGE_OF_PLAN');
    await dialog.getByRole('button', { name: '提交退款申请' }).click();
    await dialog.getByRole('heading', { name: '待审核', exact: true }).waitFor();
    await pageAt(operator, 'transactions', '交易管理');
    await operator.getByRole('button', { name: '退款流水', exact: true }).click();
    await operator.getByLabel('订单编号').fill(order.id);
    await operator.getByRole('button', { name: '筛选', exact: true }).click();
    await operator.getByRole('button', { name: '通过退款', exact: true }).click();
    await eventually(() => api('orders/' + order.id + '/refunds', { token }),
        rows => rows.some(item => item.status === 'SUCCEEDED'), 'confirmed refund');
    await dialog.getByRole('button', { name: '刷新退款进度' }).click();
    await dialog.getByRole('heading', { name: '退款已确认' }).waitFor();
    await eventually(() => api('admin/routes/' + routeId + '/sessions', { token: adminToken }),
        rows => rows.find(item => item.sessionId === sessionId)?.availableStock === 2, 'stock release after refund');
    assert.equal((await api('order/' + order.id, { token })).orderStatus, 2);
}

async function support(user, operator, token, order) {
    await pageAt(user, 'assistant', 'AI 出行助手');
    await user.getByRole('textbox', { name: '消息', exact: true }).fill('帮我查询订单 ' + order.id + ' 的退款进度');
    await user.getByRole('button', { name: '发送', exact: true }).click();
    await user.locator('.assistant-reply').getByText('退款状态 退款成功', { exact: true }).waitFor();
    await pageAt(user, 'support', '帮助与客服');
    await user.getByRole('button', { name: '创建客服工单' }).click();
    const dialog = user.getByRole('dialog');
    await dialog.getByLabel('主题').fill('售后验收' + suffix);
    await dialog.getByLabel('关联订单编号（可选）').fill(order.id);
    await dialog.getByLabel('问题描述').fill('<strong data-unsafe-ticket>请复核已完成的退款。</strong>');
    await dialog.getByRole('button', { name: '提交工单' }).click();
    await user.getByRole('heading', { name: '售后验收' + suffix, exact: true }).waitFor();
    assert.equal(await user.locator('[data-unsafe-ticket]').count(), 0);
    await pageAt(operator, 'support-admin', '客服工作台');
    const ticket = operator.locator('article').filter({
        has: operator.getByRole('heading', { name: '售后验收' + suffix, exact: true })
    });
    await ticket.getByRole('button', { name: '回复并结案' }).click();
    await operator.getByRole('dialog').getByLabel('客服回复').fill('已核对账本，退款成功。');
    await operator.getByRole('dialog').getByRole('button', { name: '提交回复' }).click();
    await eventually(() => api('support/tickets', { token }),
        rows => rows.some(item => item.orderId === order.id && item.state === 'RESOLVED'), 'resolved support ticket');
    await pageAt(user, 'support', '帮助与客服');
    await user.getByRole('button', { name: '刷新工单', exact: true }).click();
    await user.getByText('客服回复 · 已核对账本，退款成功。', { exact: true }).waitFor();
}

async function verifyRestart() {
    const saved = JSON.parse(readFileSync(checkpoint, 'utf8'));
    const token = await loginApi(admin);
    const orders = await api('admin/operations/orders', { token });
    assert.equal(orders.find(row => row.id === saved.fulfilled)?.status, 3);
    assert.equal(orders.find(row => row.id === saved.refunded)?.status, 2);
    const slots = await api('admin/routes/' + saved.route + '/sessions', { token });
    assert.equal(slots.find(row => row.sessionId === saved.refundSession)?.availableStock, 2);
    console.log('Restart proved persisted completed/refunded orders and refunded-session stock.');
}

async function main() {
    if (mode === 'restart') return verifyRestart();
    const browser = await chromium.launch({ executablePath: process.env.PETTRAVEL_CHROME_PATH,
        headless: true, args: ['--disable-background-networking'] });
    try {
        const operator = await browser.newPage({ viewport: { width: 1440, height: 900 } });
        const user = await browser.newPage({ viewport: { width: 390, height: 844 } });
        const errors = [];
        for (const page of [operator, user]) {
            page.setDefaultTimeout(16000);
            page.on('pageerror', error => errors.push(error.name));
        }
        await loginBrowser(operator, admin);
        await loginBrowser(user, actor, true);
        await api('user/register', { body: other });
        const [adminToken, token, otherToken] = await Promise.all([admin, actor, other].map(loginApi));
        const { route, slots } = await createRoute(operator, adminToken);
        console.log('Admin created route and published two isolated sessions.');
        const [first, second] = [await createPet(user, token, '豆包' + suffix), await createPet(user, token, '麦芽' + suffix)];
        for (const pet of [first, second]) {
            assert.ok(pet.request.fileId);
            const uri = origin + '/api/member/files/' + pet.request.fileId;
            const outsider = await fetch(uri, { headers: { Authorization: 'Bearer ' + otherToken } });
            assert.equal(outsider.status, 404);
            const visible = await fetch(uri, { headers: { Authorization: 'Bearer ' + adminToken } });
            assert.equal(visible.status, 200);
            assert.match(visible.headers.get('content-type'), /image\/png/);
            await visible.arrayBuffer();
            await approve(operator, pet);
        }
        console.log('Registered user, uploaded qualified PNGs, denied outsider and approved both pets.');
        const traditional = await bookTraditional(user, token, route, slots[0], first.pet);
        const agent = await bookAgent(user, token, route, slots[1], second.pet);
        assert.equal((await api('admin/routes/' + route.id + '/sessions', { token: adminToken }))
            .filter(item => item.availableStock === 1).length, 2);
        await api('order/' + agent.id, { token: otherToken, status: 404 });
        await api('admin/operations/dashboard', { token, status: 403 });
        assert.deepEqual(await api('admin/operations/users?search=' + encodeURIComponent("O'Neil fixture"), { token: adminToken }), []);
        console.log('Traditional and explicit Agent bookings each decremented their own session.');
        await pay(user, token, traditional);
        await pay(user, token, agent);
        const apiExposed = await fetch('http://127.0.0.1:18089/v1/payments/query', { method: 'POST', body: '{}' });
        assert.equal(apiExposed.status, 404);
        await checkinAndReview(user, operator, token, traditional);
        await refund(user, operator, token, adminToken, agent, route.id, slots[1].sessionId);
        await support(user, operator, token, agent);
        console.log('Confirmed checkout Webhooks, reminder, check-in, review, refund, stock release and support reply.');
        await pageAt(operator, 'operations', '运营工作台');
        await operator.getByRole('heading', { name: '交易账本成交额' }).waitFor();
        await operator.screenshot({ path: join(evidence, 'v1-desktop-operations.png') });
        const dashboard = await api('admin/operations/dashboard', { token: adminToken });
        assert.ok(dashboard.paidMinor >= 11600);
        assert.ok(dashboard.refundedMinor >= 5800);
        for (let attempt = 0; attempt < 46; attempt++) {
            await api('ai/routes/recommend', { token: otherToken, body: {}, status: attempt < 45 ? 400 : 429 });
        }
        assert.deepEqual(errors, []);
        assert.equal(await user.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true);
        writeFileSync(checkpoint, JSON.stringify({ route: route.id, fulfilled: traditional.id,
            refunded: agent.id, refundSession: slots[1].sessionId, databaseTotals: dashboard }, null, 2));
        console.log('Dashboard read actual trade ledger; desktop/mobile browser checks completed.');
    } finally { await browser.close(); }
}

main().catch(error => {
    console.error(error.stack);
    process.exitCode = 1;
});
