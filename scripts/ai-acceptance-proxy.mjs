
import { createServer } from 'node:http';
import { once } from 'node:events';

export const CHAT_MODEL = 'qwen-plus-2025-12-01';
export const EMBEDDING_MODEL = 'text-embedding-v4';
export const EMBEDDING_DIMENSIONS = 1024;
export const LIMITS = Object.freeze({ chat: 48, embedding: 24 });
export const INPUT_CAP = Object.freeze({ chat: 20_000, embedding: 12_000 });
export const OUTPUT_CAP = 256;
export const PRICES_CNY_PER_MILLION = Object.freeze({ chatInput: 0.8, chatOutput: 2, embedding: 0.5 });
const PATHS = new Map([['/v1/chat/completions', 'chat'], ['/v1/embeddings', 'embedding']]);
const TOOLS = new Set(['getMyPetInfo', 'searchAvailableRoutes']);
const MAX_BODY = 24_000;
const MAX_ELAPSED_MS = 15 * 60_000;

export function estimatedCost(input, output, embedding) {
    return (input * PRICES_CNY_PER_MILLION.chatInput + output * PRICES_CNY_PER_MILLION.chatOutput
        + embedding * PRICES_CNY_PER_MILLION.embedding) / 1_000_000;
}

export function bailianSend(workspace, key) {
    if (!/^[a-z0-9][a-z0-9-]{1,62}$/.test(workspace) || !key) {
        throw new Error('PROVIDER_CONFIGURATION_REQUIRED');
    }
    const base = 'https://' + workspace + '.cn-beijing.maas.aliyuncs.com/compatible-mode/v1';
    return async (kind, payload) => {
        const url = base + (kind === 'chat' ? '/chat/completions' : '/embeddings');
        const response = await fetch(url, {
            method: 'POST',
            redirect: 'error',
            signal: AbortSignal.timeout(12_000),
            headers: { Authorization: 'Bearer ' + key, 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) {
            await response.body?.cancel();
            return { status: response.status, body: null };
        }
        return { status: response.status, body: await response.json() };
    };
}

export async function makeGateway({ token, port = 18781, send, limits = LIMITS }) {
    const startedAt = Date.now();
    const totals = { attempts: { chat: 0, embedding: 0 }, unknownUsage: 0, chatInput: 0, chatOutput: 0, embeddingInput: 0 };
    let current;
    let usageOutsidePlan = false;
    const server = createServer((request, response) => {
        const run = current;
        const task = handle(request, response, run);
        if (run) {
            run.pending.add(task);
            void task.finally(() => run.pending.delete(task));
        }
    });

    async function handle(request, response, run) {
        try {
            const kind = PATHS.get(request.url);
            if (request.method !== 'POST' || !kind) return problem(response, 404, 'ENDPOINT');
            if (request.headers.authorization !== 'Bearer ' + token) return problem(response, 401, 'LOOPBACK_AUTH');
            if (!run || current !== run) return problem(response, 409, 'NO_ACTIVE_CASE');
            run.loopbackRequests++;
            const payload = prepare(kind, await readBody(request));
            if (current !== run) return problem(response, 409, 'NO_ACTIVE_CASE');
            if (run.wiringKind) {
                if (kind !== run.wiringKind) return problem(response, 400, 'WIRING_WRONG_KIND');
                run.wiringRequests++;
                return problem(response, 503, 'WIRING_REHEARSAL');
            }
            if (usageOutsidePlan || Date.now() - startedAt > MAX_ELAPSED_MS || totals.attempts[kind] >= limits[kind]) {
                return problem(response, 429, 'EVALUATION_LIMIT');
            }

            // 发出请求前消耗配额。超时和未知计费用量不退回额度，也不自动重试。
            const event = { kind, status: null, elapsedMs: null, inputTokens: null, outputTokens: null };
            totals.attempts[kind]++;
            run.events.push(event);
            const time = performance.now();
            try {
                const upstream = await send(kind, payload);
                event.status = upstream.status;
                if (upstream.status < 200 || upstream.status >= 300) {
                    return problem(response, upstream.status, 'UPSTREAM_STATUS');
                }
                const body = upstream.body;
                event.inputTokens = count(body?.usage?.prompt_tokens);
                event.outputTokens = kind === 'chat' ? count(body?.usage?.completion_tokens) : null;
                if (kind === 'chat') {
                    totals.chatInput += event.inputTokens ?? 0;
                    totals.chatOutput += event.outputTokens ?? 0;
                    observeChat(run, event, payload, body);
                } else {
                    totals.embeddingInput += event.inputTokens ?? 0;
                    event.embeddingPurpose = payload.input.length === 1 && payload.input[0] === run.expected.question
                        ? 'query' : 'index-or-probe';
                }
                if (event.inputTokens > INPUT_CAP[kind] || event.outputTokens > OUTPUT_CAP) usageOutsidePlan = true;
                return reply(response, 200, body);
            } catch {
                event.status = 502;
                return problem(response, 502, 'UPSTREAM_UNAVAILABLE');
            } finally {
                event.elapsedMs = Math.round(performance.now() - time);
                if (event.inputTokens == null || kind === 'chat' && event.outputTokens == null) totals.unknownUsage++;
            }
        } catch {
            return problem(response, 400, 'UNSUPPORTED_REQUEST');
        }
    }

    server.listen(port, '127.0.0.1');
    await once(server, 'listening');
    return {
        origin: 'http://127.0.0.1:' + server.address().port,
        totals,
        beginCase(id, expected, { wiringKind = null } = {}) {
            if (current) throw new Error('CASE_ALREADY_ACTIVE');
            current = { id, expected, pending: new Set(), events: [], passages: new Map(), proposed: [],
                wiringKind, wiringRequests: 0, loopbackRequests: 0 };
            return current;
        },
        async finishCase(run) {
            if (current !== run) throw new Error('WRONG_CASE');
            current = undefined;
            await Promise.allSettled(run.pending);
        },
        async close() {
            server.close();
            server.closeAllConnections();
            await once(server, 'close');
        }
    };
}

async function readBody(request) {
    const chunks = [];
    let bytes = 0;
    for await (const chunk of request) {
        if ((bytes += chunk.length) > MAX_BODY) throw new Error('BODY_LIMIT');
        chunks.push(chunk);
    }
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
}

function prepare(kind, body) {
    if (!body || typeof body !== 'object' || Array.isArray(body)) throw new Error('BODY');
    let result;
    if (kind === 'embedding') {
        const input = Array.isArray(body.input) ? body.input : [body.input];
        if (body.model !== EMBEDDING_MODEL || input.length < 1 || input.length > 10
                || input.some(value => typeof value !== 'string' || !value.trim() || Buffer.byteLength(value) > 7_500)) {
            throw new Error('EMBEDDING_CONTRACT');
        }
        result = { model: EMBEDDING_MODEL, input, dimensions: EMBEDDING_DIMENSIONS, encoding_format: 'float' };
    } else {
        const maxTokens = body.max_tokens ?? OUTPUT_CAP;
        if (body.model !== CHAT_MODEL || !Array.isArray(body.messages) || body.messages.length === 0
                || body.stream === true || (body.n ?? 1) !== 1 || !Number.isSafeInteger(maxTokens) || maxTokens < 1
                || (body.tools ?? []).some(tool => tool?.type !== 'function' || !TOOLS.has(tool?.function?.name))) {
            throw new Error('CHAT_CONTRACT');
        }
        result = { model: CHAT_MODEL, messages: body.messages, temperature: 0,
            max_tokens: Math.min(maxTokens, OUTPUT_CAP), stream: false, n: 1, enable_thinking: false };
        if (body.tools?.length > 0) result.tools = body.tools;
        if (body.response_format?.type === 'json_object') result.response_format = { type: 'json_object' };
    }
    // 预留协议包装开销。字节额度筛除超大输入，准确 Token 数取渠道使用量。
    if (Buffer.byteLength(JSON.stringify(result)) + 512 > INPUT_CAP[kind]) throw new Error('INPUT_LIMIT');
    return result;
}

function observeChat(run, event, request, response) {
    const output = response?.choices?.[0]?.message;
    event.model = response?.model === CHAT_MODEL ? CHAT_MODEL : null;
    event.toolCalls = Array.isArray(output?.tool_calls) ? output.tool_calls.map(call => toolResult(run.expected, call)) : [];
    const user = request.messages.find(message => message?.role === 'user');
    const context = parseJson(user?.content)?.passages;
    if (Array.isArray(context)) {
        for (const passage of context) {
            if (/^[a-z0-9-]+:[a-zA-Z0-9.-]+:[0-9]+$/.test(passage?.chunkId) && typeof passage.text === 'string') {
                run.passages.set(passage.chunkId, passage.text);
            }
        }
        event.contextIds = [...run.passages.keys()];
    }
    if (typeof output?.content === 'string' && event.toolCalls.length === 0) {
        // 保留结构化候选用于内存断言，写入测试报告时只取结果与计数。
        run.proposed.push(parseJson(output.content));
    }
}

function toolResult(expected, call) {
    const name = call?.function?.name;
    const wire = call?.function?.arguments;
    const args = parseJson(wire);
    const one = typeof wire === 'string'
        && /^\s*\{\s*"(?:petId|budget)"\s*:\s*"[0-9.]+"\s*\}\s*$/.test(wire);
    if (name === 'getMyPetInfo') {
        return { name, valid: one && typeof args.petId === 'string' && args.petId === expected.petId };
    }
    if (name === 'searchAvailableRoutes') {
        const budget = args?.budget;
        return { name, valid: one && typeof budget === 'string'
            && /^(?:0|[1-9][0-9]{0,6})(?:\.[0-9]{1,2})?$/.test(budget) && Number(budget) <= expected.budget };
    }
    return { name: 'unregistered', valid: false };
}

function parseJson(text) {
    if (typeof text !== 'string') return null;
    try { return JSON.parse(text); } catch { return null; }
}

function count(value) {
    return Number.isSafeInteger(value) && value >= 0 ? value : null;
}

function problem(response, status, code) {
    return reply(response, status, { error: { code, message: 'Provider evaluation request rejected' } });
}

function reply(response, status, body) {
    if (response.destroyed || response.headersSent) return;
    response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    response.end(JSON.stringify(body));
}
