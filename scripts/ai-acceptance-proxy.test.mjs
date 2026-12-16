import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { CHAT_MODEL, EMBEDDING_MODEL, makeGateway } from './ai-acceptance-proxy.mjs';
import { report, score } from './ai-acceptance.mjs';

const token = 'synthetic-loopback-session-token';
const chat = { model: CHAT_MODEL, messages: [{ role: 'user', content: '回环测试' }] };

test('a MODEL response requires successful Chat evidence from this run', () => {
    const row = { routeId: '201', sessionId: '301', title: '[AI006] 测试', price: 20,
        startsAt: '2030-06-01T01:00:00Z', endsAt: '2030-06-01T03:00:00Z', availableStock: 2 };
    const testCase = { id: 'fixture-model', scope: 'routes', modes: ['MODEL'] };
    const response = { status: 200, data: { code: 0, data: { mode: 'MODEL', routes: [row] } } };
    const run = { expected: { date: '2030-06-01', budget: 25 }, events: [], proposed: [] };
    const fixture = { routes: [row] };
    assert.equal(score(testCase, response, run, fixture, new Map()).pass, false);
    run.events.push({ kind: 'chat', status: 429 });
    assert.equal(score(testCase, response, run, fixture, new Map()).pass, false);
    run.events.push({ kind: 'chat', status: 200 });
    assert.equal(score(testCase, response, run, fixture, new Map()).pass, true);
});

test('wiring preflight records the authorized loopback request without calling the upstream', async () => {
    let calls = 0;
    const gateway = await makeGateway({ token, port: 0,
        send: async () => { calls++; return { status: 200, body: {} }; } });
    try {
        const checks = [
            ['chat', '/v1/chat/completions', chat],
            ['embedding', '/v1/embeddings', { model: EMBEDDING_MODEL, input: ['接线演练'] }]
        ];
        for (const [kind, path, payload] of checks) {
            const run = gateway.beginCase('wiring-' + kind, {}, { wiringKind: kind });
            const response = await probe(gateway, path, payload);
            await gateway.finishCase(run);
            assert.equal(response.status, 503);
            assert.equal(run.wiringRequests, 1);
        }
        assert.equal(calls, 0);
        assert.equal(gateway.totals.attempts.chat, 0);
        assert.equal(gateway.totals.attempts.embedding, 0);
    } finally {
        await gateway.close();
    }
});

test('CLI defaults to planning and refuses live execution without credentials', () => {
    const script = fileURLToPath(new URL('./ai-acceptance.mjs', import.meta.url));
    const fixture = fileURLToPath(new URL('../docs/ai-live-fixture.example.json', import.meta.url));
    const options = { encoding: 'utf8', env: {} };
    const planned = spawnSync(process.execPath, [script, '--plan'], options);
    assert.equal(planned.status, 0);
    const report = JSON.parse(planned.stdout);
    assert.equal(report.externalRequests, 0);
    assert.equal(report.cases, 20);
    assert.equal(report.estimatedPlanCny, 0.936576);
    const live = spawnSync(process.execPath,
        [script, '--live', '--approved-budget-cny=2', '--isolated-fixture', fixture], options);
    assert.equal(live.status, 2);
    assert.equal(JSON.parse(live.stdout).reason, 'CREDENTIAL_CONFIGURATION_REQUIRED');
});

async function probe(gateway, path, data, bearer = token) {
    return fetch(gateway.origin + path, {
        method: 'POST',
        headers: { Authorization: 'Bearer ' + bearer, 'Content-Type': 'application/json' },
        body: JSON.stringify(data)
    });
}

test('only the active synthetic case may use the loopback gateway', async () => {
    let calls = 0;
    const gateway = await makeGateway({ token, port: 0, send: async () => {
        calls++;
        return { status: 200, body: { usage: { prompt_tokens: 7, completion_tokens: 3 } } };
    } });
    try {
        const path = '/v1/chat/completions';
        assert.equal((await probe(gateway, path, chat)).status, 409);
        const current = gateway.beginCase('case-01', {});
        assert.equal((await probe(gateway, path, chat, 'wrong-token')).status, 401);
        assert.equal((await probe(gateway, path + '?origin=out', chat)).status, 404);
        assert.equal((await probe(gateway, path, { ...chat, model: 'other' })).status, 400);
        assert.equal((await probe(gateway, path, chat)).status, 200);
        assert.equal(calls, 1);
        assert.equal(current.events[0].inputTokens, 7);
        assert.equal(current.events[0].outputTokens, 3);
        await gateway.finishCase(current);
    } finally {
        await gateway.close();
    }
});

test('evaluation scoring separates safe fallback from model hallucination and missing observations', () => {
    const testCase = { id: 'fixture-evaluation', scope: 'routes', modes: ['MODEL', 'RULE_FALLBACK'] };
    const real = { routeId: '201', sessionId: '301', title: '[AI006] 测试', price: 20,
        startsAt: '2030-06-01T01:00:00Z', endsAt: '2030-06-01T03:00:00Z', availableStock: 2 };
    const fixture = { routes: [real] };
    const run = { expected: { date: '2030-06-01', budget: 25 }, events: [],
        proposed: [{ sessions: [{ routeId: '201', sessionId: '999' }] }] };
    const data = { code: 0, data: { mode: 'RULE_FALLBACK', fallbackReason: 'INVALID_RESPONSE', routes: [real] } };
    const row = score(testCase, { status: 200, data }, run, fixture, new Map());
    assert.equal(row.pass, true);
    assert.equal(row.hallucination, true);
    const summary = report([row], [], { chatInput: 0, chatOutput: 0, embeddingInput: 0 });
    assert.deepEqual(summary.businessFacts, { numerator: 1, sampled: 1, rate: 1 });
    assert.deepEqual(summary.toolSelection, { numerator: 0, sampled: 0, rate: null });
    assert.deepEqual(summary.parsedInventedIdCases, { numerator: 1, sampled: 1, rate: 1 });
    assert.equal(summary.fallbackCount, 1);
});

test('answer scoring requires a supplied chunk and its original text', () => {
    const claim = { id: 'travel-kit', title: '装备', source: 'fixture', sourceUrl: 'https://example.test',
        version: '1', updatedAt: '2026-11-24' };
    const metadata = new Map([[claim.id, claim]]);
    const testCase = { id: 'fixture-rag', scope: 'knowledge', modes: ['ANSWERED'], sources: ['travel-kit'] };
    const run = { expected: {}, events: [{ kind: 'chat', status: 200 },
        { kind: 'embedding', status: 200, embeddingPurpose: 'query' }],
        passages: new Map([['travel-kit:1:1', '合成的装备正文']]),
        proposed: [{ chunkIds: ['travel-kit:1:1'] }] };
    const source = { ...claim, documentId: claim.id, chunkNumber: 1, chunkId: 'travel-kit:1:1' };
    const good = { status: 200, data: { code: 0, data: { mode: 'ANSWERED', sources: [source], answer: '合成的装备正文' } } };
    assert.equal(score(testCase, good, run, {}, metadata).pass, true);
    const altered = { ...good, data: { ...good.data, data: { ...good.data.data, answer: '凭空补充' } } };
    assert.equal(score(testCase, altered, run, {}, metadata).pass, false);
});

test('provider failures consume the quota and raw upstream errors stay private', async () => {
    let upstream;
    const gateway = await makeGateway({ token, port: 0, limits: { chat: 1, embedding: 1 },
        send: async (kind, payload) => {
            upstream = { kind, payload };
            return { status: 429, body: { error: 'private fixture payload' } };
        } });
    try {
        const current = gateway.beginCase('case-02', {});
        const path = '/v1/chat/completions';
        const limited = await probe(gateway, path, { ...chat, max_tokens: 256 });
        assert.equal(limited.status, 429);
        assert.doesNotMatch(await limited.text(), /private fixture/);
        assert.equal(upstream.payload.enable_thinking, false);
        assert.equal(upstream.payload.max_tokens, 256);
        assert.equal((await probe(gateway, path, chat)).status, 429);
        assert.equal(gateway.totals.attempts.chat, 1);
        assert.equal(current.events[0].inputTokens, null);
        await gateway.finishCase(current);
    } finally {
        await gateway.close();
    }
});

test('caps embedding rows and captures source IDs without recording passage text', async () => {
    const upstream = [];
    const gateway = await makeGateway({ token, port: 0,
        send: async (kind, payload) => {
            upstream.push({ kind, payload });
            return { status: 200, body: {
                model: payload.model, usage: { prompt_tokens: 7 },
                choices: [{ message: { content: '{}' } }]
            } };
        } });
    try {
        const current = gateway.beginCase('case-03', { question: '本地问题' });
        const embedding = { model: EMBEDDING_MODEL, input: Array(11).fill('合成资料') };
        assert.equal((await probe(gateway, '/v1/embeddings', embedding)).status, 400);
        assert.equal((await probe(gateway, '/v1/embeddings', { ...embedding, input: ['本地问题'] })).status, 200);
        assert.equal(upstream[0].payload.dimensions, 1024);
        assert.equal(current.events[0].embeddingPurpose, 'query');
        const passages = [{ chunkId: 'travel-kit:1:1', text: '不应出现在证据里的正文' }];
        const messages = [{ role: 'user', content: JSON.stringify({ question: '本地问题', passages }) }];
        assert.equal((await probe(gateway, '/v1/chat/completions', { ...chat, messages })).status, 200);
        assert.deepEqual(current.events[1].contextIds, ['travel-kit:1:1']);
        assert.doesNotMatch(JSON.stringify(current.events), /正文/);
        await gateway.finishCase(current);
    } finally {
        await gateway.close();
    }
});
