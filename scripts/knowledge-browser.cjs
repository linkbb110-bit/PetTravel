const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { randomUUID } = require('node:crypto');
const { readFileSync, writeFileSync } = require('node:fs');
const { join } = require('node:path');
const { chromium } = require(process.env.PETTRAVEL_BROWSER_RUNTIME);

const [origin, mysql, phase] = process.argv.slice(2);
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
assert.match(mysql, /^pet-ai008-[0-9a-f]{12}$/);
const evidence = process.env.PETTRAVEL_KB_EVIDENCE;
const operator = { username: 'kb_browser_admin', password: process.env.PETTRAVEL_KB_OWNER_PASSWORD };
const guest = { username: 'kb_browser_user', password: randomUUID() };
const base = 'admin/knowledge/';
const verifiedTitle = '周末装备手册';
const primaryText = '装备清单建议准备饮水、牵引绳和便携水碗。本地验收原文。';
const updateText = '装备清单更新，饮水、牵引绳和备用便携水碗是常见物品。';
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));

async function api(path, { method, body, token, status = 200 } = {}) {
    const multipart = body instanceof FormData;
    const response = await fetch(origin + '/api/' + path, { method: method ?? (body === undefined ? 'GET' : 'POST'),
        redirect: 'error', signal: AbortSignal.timeout(15000),
        headers: { ...(body !== undefined && !multipart ? { 'Content-Type': 'application/json' } : {}),
            ...(token ? { Authorization: 'Bearer ' + token } : {}) },
        body: body === undefined || multipart ? body : JSON.stringify(body) });
    const result = await response.json();
    assert.equal(response.status, status, path + ' ' + result.code);
    if (status === 200) assert.equal(result.code, 0, path);
    return result.data;
}

function sql(query) {
    return execFileSync('docker', ['exec', '-e', 'MYSQL_PWD=pet006-local-fixture', mysql, 'mysql',
        '-N', '-B', '-urehearsal', '-Dpettravel_ai008', '-e', query], { encoding: 'utf8' }).trim();
}

async function upload(token, book, title, text, filename = 'fixture.txt') {
    const data = new FormData();
    data.set('title', title);
    data.set('source', '本地验收资料');
    data.set('visibility', 'PUBLIC');
    data.set('file', new Blob([text]), filename);
    return api(base + 'books/' + book + '/documents', { body: data, token });
}

function samplePdf() {
    const stream = 'BT /F1 12 Tf 20 80 Td (Local PDF travel checklist) Tj ET';
    const objects = ['<< /Type /Catalog /Pages 2 0 R >>',
        '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
        '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
        '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
        '<< /Length ' + stream.length + ' >>\nstream\n' + stream + '\nendstream'];
    let pdf = '%PDF-1.4\n';
    const offsets = [];
    for (let i = 0; i < objects.length; i++) {
        offsets.push(pdf.length);
        pdf += (i + 1) + ' 0 obj\n' + objects[i] + '\nendobj\n';
    }
    const xref = pdf.length;
    pdf += 'xref\n0 6\n0000000000 65535 f \n';
    for (const position of offsets) pdf += String(position).padStart(10, '0') + ' 00000 n \n';
    return pdf + 'trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n';
}

async function ready(token, id) {
    for (let index = 0; index < 40; index++) {
        const detail = await api(base + 'versions/' + id, { token });
        if (detail.index_state === 'READY') return detail;
        assert.notEqual(detail.index_state, 'FAILED', 'Fixture indexing failed');
        await wait(350);
    }
    throw new Error('Index timeout');
}

async function signIn(page, account, path) {
    await page.goto(origin + '/travel/index.html#' + path);
    await page.getByRole('button', { name: '登录 / 注册' }).first().click();
    const modal = page.getByRole('dialog');
    await modal.getByLabel('用户名').fill(account.username);
    await modal.getByLabel('密码').fill(account.password);
    await modal.getByRole('button', { name: '登录', exact: true }).click();
    await page.getByRole('button', { name: '退出', exact: true }).waitFor();
}

async function uploadUi(page, updating, text) {
    await page.getByRole('button', { name: updating ? '上传新版本' : '上传文档', exact: true }).click();
    const dialog = page.getByRole('dialog');
    if (!updating) await dialog.getByLabel('文档名称').fill(verifiedTitle);
    await dialog.getByLabel('知识文件').setInputFiles({ name: '装备.md', mimeType: 'text/markdown', buffer: Buffer.from(text) });
    await dialog.getByLabel('资料来源').fill('浏览器验收资料');
    await dialog.getByRole('button', { name: '上传并建索引' }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.locator('.kb-progress').filter({ hasText: updating ? /v2.*索引就绪/ : /v1.*索引就绪/ }).waitFor();
}

async function publishUi(page, revision) {
    await page.getByRole('button', { name: '版本与预览' }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByRole('button', { name: '发布 v' + revision }).click();
    await dialog.getByRole('button', { name: '确认发布' }).click();
    await dialog.waitFor({ state: 'hidden' });
    await page.locator('.kb-document').getByText(/已发布/).waitFor();
}

async function evalCases(adminToken, userToken) {
    const dataset = JSON.parse(readFileSync(join(__dirname, '../src/test/resources/evaluation/kb-zh-cases.json'), 'utf8'));
    const book = await api(base + 'books', { token: adminToken, body: { name: '中文检索评测', visibility: 'PUBLIC' } });
    for (const item of dataset.documents) {
        const itemId = await upload(adminToken, book, item.title, item.body);
        await ready(adminToken, itemId.version);
        await api(base + 'documents/' + itemId.document + '/publish/' + itemId.version, { method: 'POST', token: adminToken });
    }
    const records = [];
    for (const item of dataset.cases) {
        const debug = await api(base + 'debug', { token: adminToken, body: { question: item.question, book } });
        const answer = await api('ai/knowledge/ask', { token: userToken, body: { question: item.question } });
        const top = [...new Set(debug.hits.map(hit => hit.citation.title))];
        const citations = answer.sources.map(source => source.title);
        for (const source of answer.sources) {
            const part = await api('ai/knowledge/citations/' + source.chunkId, { token: userToken });
            assert.ok(answer.answer.includes(part.body), 'Citation text must be exact');
            assert.equal(source.version, String(part.version));
        }
        const expected = item.expected;
        records.push({ id: item.id, hit: expected.some(title => top.includes(title)),
            returnedRelevant: expected.filter(title => top.includes(title)).length, expected: expected.length,
            firstRank: top.findIndex(title => expected.includes(title)) + 1,
            cited: citations.length, correctCitations: citations.filter(title => expected.includes(title)).length,
            refused: answer.mode === 'INSUFFICIENT_KNOWLEDGE', ms: debug.elapsedMs });
    }
    const known = records.filter(row => row.expected);
    const unknown = records.filter(row => !row.expected);
    const sum = (list, get) => list.reduce((total, row) => total + get(row), 0);
    const latency = records.map(row => row.ms).sort((a,b) => a-b);
    const result = { environment: 'local.hash-fixture.mysql.redis.qdrant', externalModelCalls: 0, k: 4,
        cases: records.length, answerable: known.length, unanswerable: unknown.length,
        recallAtK: sum(known, row => row.returnedRelevant / row.expected) / known.length,
        hitRate: sum(known, row => Number(row.hit)) / known.length,
        mrr: sum(known, row => row.firstRank ? 1 / row.firstRank : 0) / known.length,
        citations: { correct: sum(records, row => row.correctCitations), total: sum(records, row => row.cited) },
        refusal: { correct: sum(unknown, row => Number(row.refused)), total: unknown.length },
        elapsedMs: { p50: latency[Math.ceil(latency.length * .5) - 1], p95: latency[Math.ceil(latency.length * .95) - 1] },
        records };
    writeFileSync(join(evidence, 'retrieval-evaluation.json'), JSON.stringify(result, null, 2));
    console.log('Evaluation', JSON.stringify({ ...result, records: undefined }));
    assert.equal(result.hitRate, 1);
    assert.equal(result.refusal.correct, result.refusal.total);
    assert.equal(result.citations.correct, result.citations.total);
}

async function main() {
    const labels = JSON.parse(execFileSync('docker', ['inspect', '--format', '{{json .Config.Labels}}', mysql],
        { encoding: 'utf8' }));
    assert.equal(labels['pettravel.ai008'], mysql);
    assert.equal((await fetch(origin + '/travel/index.html', { redirect: 'error' })).headers.get('server'), mysql);
    if (phase === 'restart') {
        const auth = await api('user/login', { body: operator });
        const books = await api(base + 'books', { token: auth });
        const book = books.find(row => row.name === '中文检索评测');
        const docs = await api(base + 'books/' + book.id + '/documents', { token: auth });
        const queued = docs.find(row => row.name === '重启恢复任务');
        const rebuilt = await ready(auth, queued.latest_version);
        assert.match(rebuilt.body, /索引恢复专用/);
        const indexed = docs.find(row => row.name === '饮水装备');
        const exact = await api(base + 'versions/' + indexed.active_version, { token: auth });
        const found = await api(base + 'debug', { token: auth, body: { question: exact.body, book: book.id } });
        assert.ok(found.hits.some(hit => hit.citation.title === '饮水装备' && hit.vectorScore !== null));
        console.log('Restart resumed a queued indexing job and retained existing Qdrant search.');
        return;
    }
    for (const account of [operator, guest]) await api('user/register', { body: account });
    assert.equal(sql("UPDATE sys_user SET role_type=1,auth_version=auth_version+1 WHERE username='kb_browser_admin'; SELECT ROW_COUNT()"), '1');
    const adminToken = await api('user/login', { body: operator });
    const guestToken = await api('user/login', { body: guest });
    await api(base + 'books', { token: guestToken, status: 403 });
    const browser = await chromium.launch({ executablePath: process.env.PETTRAVEL_CHROME_PATH, headless: true,
        args: ['--disable-background-networking'] });
    try {
        const admin = await browser.newPage({ viewport: { width: 1440, height: 900 } });
        const user = await browser.newPage({ viewport: { width: 390, height: 844 } });
        for (const page of [admin, user]) page.setDefaultTimeout(15000);
        await signIn(admin, operator, 'knowledge');
        await admin.getByRole('button', { name: '新建知识库' }).click();
        await admin.getByLabel('知识库名称').fill('携宠周末指南');
        await admin.getByRole('button', { name: '创建知识库', exact: true }).click();
        await admin.getByRole('button', { name: '上传文档', exact: true }).waitFor();
        await uploadUi(admin, false, primaryText);
        await publishUi(admin, 1);
        await admin.getByLabel('检索问题').fill('饮水装备清单');
        await admin.getByRole('button', { name: '执行检索' }).click();
        await admin.locator('.kb-results').getByText(primaryText, { exact: true }).waitFor();
        await admin.screenshot({ path: join(evidence, 'knowledge-admin.png'), fullPage: true });
        await signIn(user, guest, 'assistant');
        await user.getByRole('textbox', { name: '消息', exact: true }).fill('带宠物出门要准备饮水和哪些装备？');
        await user.getByRole('button', { name: '发送', exact: true }).click();
        const reference = user.getByRole('button', { name: '查看引用原文 · v1' });
        await reference.click();
        await user.getByRole('dialog').getByText(primaryText, { exact: true }).waitFor();
        await user.screenshot({ path: join(evidence, 'knowledge-citation-mobile.png'), fullPage: true });
        await user.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
        await uploadUi(admin, true, updateText);
        const before = await api('ai/knowledge/ask', { token: guestToken, body: { question: '饮水装备清单' } });
        assert.equal(before.sources[0].version, '1');
        await publishUi(admin, 2);
        const after = await api('ai/knowledge/ask', { token: guestToken, body: { question: '饮水装备清单' } });
        assert.equal(after.sources[0].version, '2');
        await api('ai/knowledge/citations/' + before.sources[0].chunkId, { token: guestToken, status: 404 });
        await admin.getByRole('button', { name: '下架', exact: true }).click();
        await admin.getByRole('button', { name: '确认下架' }).click();
        await admin.locator('.kb-document').getByText(/已下架/).waitFor();
        await reference.click();
        await user.getByRole('dialog').getByText('该引用当前不可查看。').waitFor();
        assert.equal(await user.getByText(primaryText, { exact: true }).count(), 0);
        await api('ai/knowledge/citations/' + after.sources[0].chunkId, { token: guestToken, status: 404 });
        const refusal = await api('ai/knowledge/ask', { token: guestToken, body: { question: '饮水装备清单' } });
        assert.equal(refusal.mode, 'INSUFFICIENT_KNOWLEDGE');
        assert.equal(sql("SELECT COUNT(*) FROM kb_audit WHERE action IN ('BOOK_CREATE','UPLOAD','PUBLISH','HIDE')"), '6');
        assert.equal(sql('SELECT COUNT(*) FROM appointment_order'), '0');
        console.log('Browser uploaded, indexed, previewed citations, published versions and revoked access after hide.');
        await evalCases(adminToken, guestToken);
        const books = await api(base + 'books', { token: adminToken });
        const evaluation = books.find(row => row.name === '中文检索评测');
        const pdf = await upload(adminToken, evaluation.id, '可提取文本的 PDF', samplePdf(), 'fixture.pdf');
        const parsedPdf = await ready(adminToken, pdf.version);
        assert.match(parsedPdf.body, /Local PDF travel checklist/);
        console.log('Packaged application extracted the PDF in its bounded subprocess.');
        await upload(adminToken, evaluation.id, '重启恢复任务', '索引恢复专用测试文件，内容独立于其余测试。');
    } finally {
        await browser.close();
    }
}

main().catch(error => { console.error(error.stack); process.exitCode = 1; });
