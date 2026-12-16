'use strict';

// 仅使用 Node 标准库和独立状态文件，模拟渠道在回复 HTTP 前持久化结果。
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');

const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;
const ORDER_ID = /^[1-9][0-9]{0,18}$/;
const HEX = /^[a-f0-9]{64}$/;
const MAX_AMOUNT = 9_999_999_999;
const MAX_BODY = 16 * 1024;
const MAX_CALLBACK_ATTEMPTS = 8;
const FIRST_RETRY_MS = 500;
const MAX_RETRY_MS = 30_000;
const OPERATIONS = new Map([
    ['/v1/payments/create', 'PAYMENT_CREATE'], ['/v1/payments/query', 'PAYMENT_QUERY'],
    ['/v1/payments/close', 'PAYMENT_CLOSE'], ['/v1/refunds/create', 'REFUND_CREATE'],
    ['/v1/refunds/query', 'REFUND_QUERY'],
]);

class HttpError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

const port = Number(process.env.PETTRAVEL_TRADE_SIMULATOR_PORT);
const account = identifier(process.env.PETTRAVEL_TRADE_PROVIDER_ACCOUNT, 64, '缺少有效模拟渠道账户');
const transportKey = configuredSecret('PETTRAVEL_TRADE_SIMULATOR_KEY');
const webhookSecret = configuredSecret('PETTRAVEL_TRADE_WEBHOOK_SECRET');
const callbackUrl = loopbackCallback(process.env.PETTRAVEL_TRADE_CALLBACK_URL);
const stateFile = process.env.PETTRAVEL_TRADE_SIMULATOR_STATE;
if (!Number.isInteger(port) || port < 1 || port > 65_535 || !stateFile) {
    throw new Error('请设置模拟网关端口和独立状态文件');
}

let state = readState();
const faults = new Map();
let sending = false;

function configuredSecret(name) {
    const value = process.env[name];
    if (typeof value !== 'string' || !/^[!-~]{32,128}$/.test(value)) {
        throw new Error('请设置长度有效的环境变量 ' + name);
    }
    return value;
}

function loopbackCallback(value) {
    const url = new URL(value);
    if (url.protocol !== 'http:' || url.hostname !== '127.0.0.1' || url.username || url.password
        || url.search || url.hash || url.pathname !== '/api/payments/webhooks/simulator') {
        throw new Error('回调地址必须是明确的本地模拟支付端点');
    }
    return url;
}

function readState() {
    try {
        const persisted = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
        if (![1, 2].includes(persisted.version) || persisted.account !== account
            || !persisted.payments || !persisted.refunds || !persisted.callbacks) {
            throw new Error('模拟渠道的状态文件与账户不匹配');
        }
        if (persisted.version === 1) {
            // 旧版只有重复退回时才记录 FAILED。以后这种结果不能作为解冻证据。
            for (const event of Object.values(persisted.refunds)) {
                if (event.eventStatus === 'FAILED') {
                    delete persisted.callbacks[event.eventId];
                    const identity = crypto.createHash('sha256').update(event.eventId).digest('hex');
                    event.eventId = 'already-refunded-' + identity;
                    event.eventStatus = 'ALREADY_REFUNDED';
                    enqueue(persisted, event);
                }
            }
            persisted.version = 2;
        }
        return persisted;
    } catch (error) {
        if (error.code !== 'ENOENT') {
            throw error;
        }
        return { version: 2, account, payments: {}, refunds: {}, callbacks: {} };
    }
}

function commit(change) {
    const updated = structuredClone(state);
    const result = change(updated);
    fs.mkdirSync(path.dirname(path.resolve(stateFile)), { recursive: true });
    const temporaryPath = stateFile + '.' + crypto.randomUUID() + '.tmp';
    try {
        const descriptor = fs.openSync(temporaryPath, 'wx', 0o600);
        try {
            fs.writeFileSync(descriptor, JSON.stringify(updated), 'utf8');
            fs.fsyncSync(descriptor);
        } finally {
            fs.closeSync(descriptor);
        }
        fs.renameSync(temporaryPath, stateFile);
    } catch (error) {
        fs.rmSync(temporaryPath, { force: true });
        throw error;
    }
    state = updated;
    return result;
}

function identifier(value, maximum, error = '渠道标识无效') {
    if (typeof value !== 'string' || value.length > maximum || !ID.test(value)) {
        throw new HttpError(400, error);
    }
    return value;
}

function paymentCommand(body) {
    if (!body || Array.isArray(body) || typeof body !== 'object') {
        throw new HttpError(400, '请求体必须是 JSON 对象');
    }
    const { orderId, amountMinor, currency } = body;
    if (typeof orderId !== 'string' || !ORDER_ID.test(orderId) || BigInt(orderId) > 9_223_372_036_854_775_807n
        || !Number.isSafeInteger(amountMinor) || amountMinor < 1 || amountMinor > MAX_AMOUNT || currency !== 'CNY') {
        throw new HttpError(400, '模拟渠道订单归属或金额无效');
    }
    return { orderId, amountMinor, currency, merchantPaymentNo: identifier(body.merchantPaymentNo, 64) };
}

function refundCommand(body) {
    return { ...paymentCommand(body), merchantRefundNo: identifier(body.merchantRefundNo, 64) };
}

function assertSameCommand(current, command) {
    for (const field of Object.keys(command)) {
        if (current[field] !== command[field]) {
            throw new HttpError(409, '商户交易号已绑定不同请求');
        }
    }
}

function observation(type, status, command, details = {}) {
    return {
        eventId: details.eventId ?? crypto.randomUUID(),
        providerAccount: account,
        eventType: type,
        eventStatus: status,
        orderId: command.orderId,
        merchantPaymentNo: command.merchantPaymentNo,
        providerPaymentNo: details.providerPaymentNo ?? null,
        merchantRefundNo: command.merchantRefundNo ?? null,
        providerRefundNo: details.providerRefundNo ?? null,
        amountMinor: command.amountMinor,
        currency: command.currency,
        occurredAt: details.occurredAt ?? new Date().toISOString(),
    };
}

function notFound(type, command) {
    const digest = crypto.createHash('sha256').update(JSON.stringify(command)).digest('hex');
    return { ...observation(type, 'NOT_FOUND', command, { eventId: 'not-found-' + digest }), occurredAt: null };
}

function enqueue(updated, event) {
    updated.callbacks[event.eventId] = { event, attempts: 0, due: Date.now() };
}

function transactPayment(operation, command) {
    const key = 'pay:' + command.merchantPaymentNo;
    const current = state.payments[key];
    if (current) {
        assertSameCommand(current.result, command);
    }
    if (operation === 'PAYMENT_QUERY') {
        return current?.result ?? notFound('PAYMENT', command);
    }
    if (current && (operation === 'PAYMENT_CREATE' || current.result.eventStatus !== 'OPEN')) {
        return current.result;
    }
    return commit(updated => {
        const closing = operation === 'PAYMENT_CLOSE';
        const result = observation('PAYMENT', closing ? 'CLOSED' : 'OPEN', command, {
            // 先关单也保留稳定墓碑，商户号以后不能重新创建可扣款交易。
            providerPaymentNo: closing ? current?.result.providerPaymentNo : crypto.randomUUID(),
        });
        updated.payments[key] = { result };
        enqueue(updated, result);
        return result;
    });
}

function capture(paymentNo) {
    const key = 'pay:' + paymentNo;
    const current = state.payments[key];
    if (!current || current.result.eventStatus === 'CLOSED') {
        throw new HttpError(409, '模拟支付已关闭或不存在');
    }
    if (current.result.eventStatus === 'SUCCEEDED') {
        return current.result;
    }
    return commit(updated => {
        const paid = observation('PAYMENT', 'SUCCEEDED', current.result, {
            providerPaymentNo: current.result.providerPaymentNo,
        });
        updated.payments[key].result = paid;
        enqueue(updated, paid);
        return paid;
    });
}

function transactRefund(operation, command, rejected) {
    const key = 'refund:' + command.merchantRefundNo;
    const currentRefund = state.refunds[key];
    if (currentRefund) {
        assertSameCommand(currentRefund, command);
        return currentRefund;
    }
    if (operation === 'REFUND_QUERY') {
        return notFound('REFUND', command);
    }
    const paymentKey = 'pay:' + command.merchantPaymentNo;
    const payment = state.payments[paymentKey];
    if (!payment || payment.result.eventStatus !== 'SUCCEEDED') {
        throw new HttpError(409, '原模拟支付未确认');
    }
    assertSameCommand(payment.result, paymentCommand(command));
    return commit(updated => {
        // 明确拒绝和原交易已经退回是两种不同证据，不能以后一种结果解除履约冻结。
        let status = 'SUCCEEDED';
        if (payment.refundedBy) {
            status = 'ALREADY_REFUNDED';
        } else if (rejected) {
            status = 'FAILED';
        }
        const accepted = status === 'SUCCEEDED';
        const refund = observation('REFUND', status, command, {
            providerPaymentNo: payment.result.providerPaymentNo,
            providerRefundNo: accepted ? crypto.randomUUID() : null,
        });
        if (accepted) {
            updated.payments[paymentKey].refundedBy = command.merchantRefundNo;
        }
        updated.refunds[key] = refund;
        enqueue(updated, refund);
        return refund;
    });
}

function jsonResponse(response, status, value) {
    response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    response.end(JSON.stringify(value));
}

async function jsonBody(request) {
    const chunks = [];
    let size = 0;
    for await (const chunk of request) {
        size += chunk.length;
        if (size > MAX_BODY) {
            throw new HttpError(413, '请求体过大');
        }
        chunks.push(chunk);
    }
    try {
        return JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
        throw new HttpError(400, 'JSON 格式无效');
    }
}

function constantEquals(a, b) {
    if (typeof a !== 'string' || typeof b !== 'string') {
        return false;
    }
    const left = Buffer.from(a);
    const right = Buffer.from(b);
    return left.length === right.length && crypto.timingSafeEqual(left, right);
}

function takeFault(operation) {
    const fault = faults.get(operation);
    faults.delete(operation);
    return fault;
}

function installFault(command) {
    if (!command || ![...OPERATIONS.values(), 'CALLBACK'].includes(command.operation)
        || !(command.mode === 'DELAY' || command.mode === 'DROP'
            || command.mode === 'DUPLICATE' && command.operation === 'CALLBACK'
            || command.mode === 'REJECT' && command.operation === 'REFUND_CREATE')
        || command.delayMs != null && (!Number.isInteger(command.delayMs) || command.delayMs < 0
            || command.delayMs > 30_000)) {
        throw new HttpError(400, '模拟故障配置无效');
    }
    faults.set(command.operation, { mode: command.mode, delayMs: command.delayMs ?? 4_000 });
}

function checkout(request, response, url) {
    const paymentNo = identifier(url.searchParams.get('paymentNo'), 64);
    const capability = url.searchParams.get('capability');
    const expected = crypto.createHmac('sha256', transportKey).update('checkout:' + account + ':' + paymentNo)
        .digest('hex');
    if (!capability || !HEX.test(capability) || !constantEquals(capability, expected)) {
        throw new HttpError(403, '模拟支付操作未授权');
    }
    const payment = state.payments['pay:' + paymentNo]?.result;
    if (!payment) {
        throw new HttpError(404, '模拟支付尚未创建');
    }
    const confirmed = request.method === 'POST' ? capture(paymentNo) : payment;
    const action = confirmed.eventStatus === 'OPEN'
        ? '<form method="post"><button type="submit">确认模拟付款</button></form>'
        : (confirmed.eventStatus === 'SUCCEEDED'
            ? '<p>模拟渠道已收到确认，请返回 PetTravel 查询订单结果。</p>'
            : '<p>该模拟支付已关闭。</p>');
    const amount = (confirmed.amountMinor / 100).toFixed(2);
    response.writeHead(200, {
        'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer',
        'Content-Security-Policy': "default-src 'none'; form-action 'self'; frame-ancestors 'none'",
    });
    response.end('<!doctype html><html lang="zh"><meta charset="utf-8"><title>PetTravel 模拟收银台</title>'
        + '<main><h1>PetTravel 模拟收银台</h1><p>模拟金额 ¥' + amount + '</p>' + action + '</main></html>');
}

async function handle(request, response) {
    const url = new URL(request.url, 'http://127.0.0.1');
    if (request.method === 'GET' && url.pathname === '/health') {
        jsonResponse(response, 200, { status: 'READY' });
        return;
    }
    if ((request.method === 'GET' || request.method === 'POST') && url.pathname === '/checkout') {
        checkout(request, response, url);
        return;
    }
    const operation = OPERATIONS.get(url.pathname);
    if (request.method !== 'POST' || !operation && url.pathname !== '/v1/testing/fault') {
        throw new HttpError(404, '模拟渠道端点不存在');
    }
    if (!constantEquals(request.headers['x-simulator-key'], transportKey)) {
        throw new HttpError(401, '模拟渠道认证失败');
    }
    const body = await jsonBody(request);
    if (!operation) {
        installFault(body);
        jsonResponse(response, 200, { accepted: true });
        return;
    }
    const fault = takeFault(operation);
    const result = operation.startsWith('PAYMENT')
        ? transactPayment(operation, paymentCommand(body))
        : transactRefund(operation, refundCommand(body), fault?.mode === 'REJECT');
    // 丢失和延迟只影响应答，应用必须通过查单恢复已经落盘的结果。
    if (fault?.mode === 'DROP') {
        request.socket.destroy();
        return;
    }
    if (fault?.mode === 'DELAY') {
        await delay(fault.delayMs);
    }
    if (!response.destroyed) {
        jsonResponse(response, 200, result);
    }
}

async function sendCallback(event) {
    const body = JSON.stringify(event);
    const timestamp = String(Math.floor(Date.now() / 1000));
    const signature = crypto.createHmac('sha256', webhookSecret).update(timestamp + '.').update(body).digest('hex');
    const reply = await fetch(callbackUrl, {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(2_500), body,
        headers: { 'Content-Type': 'application/json', 'X-Payment-Timestamp': timestamp,
            'X-Payment-Signature': signature },
    });
    await reply.body?.cancel();
    return reply.ok;
}

async function deliverDue() {
    if (sending) {
        return;
    }
    const pending = Object.values(state.callbacks).find(item => item.due != null && item.due <= Date.now());
    if (!pending) {
        return;
    }
    sending = true;
    let delivered = false;
    try {
        const fault = takeFault('CALLBACK');
        if (fault?.mode === 'DELAY') {
            await delay(fault.delayMs);
        }
        if (fault?.mode !== 'DROP') {
            delivered = await sendCallback(pending.event);
            if (fault?.mode === 'DUPLICATE') {
                delivered = await sendCallback(pending.event) && delivered;
            }
        }
    } catch {
        // 渠道回调可重复，未收到 ACK 只调整重试计划。
    } finally {
        try {
            commit(updated => {
                const item = updated.callbacks[pending.event.eventId];
                item.attempts++;
                item.delivered = delivered;
                item.due = delivered || item.attempts >= MAX_CALLBACK_ATTEMPTS ? null
                    : Date.now() + Math.min(MAX_RETRY_MS, FIRST_RETRY_MS * 2 ** (item.attempts - 1));
            });
        } catch {
            process.stderr.write('模拟回调重试状态无法落盘\n');
        } finally {
            sending = false;
        }
    }
}

const server = http.createServer({ maxHeaderSize: 8_192 }, (request, response) => {
    handle(request, response).catch(error => {
        if (!response.headersSent && !response.destroyed) {
            jsonResponse(response, error.status ?? 503, {
                message: error instanceof HttpError ? error.message : '模拟渠道结果未知',
            });
        }
    });
});
server.headersTimeout = 5_000;
server.requestTimeout = 5_000;
server.keepAliveTimeout = 1_000;
server.listen(port, '127.0.0.1', () => {
    process.stdout.write('PetTravel 模拟支付网关已在回环地址启动\n');
});
// Compose 将收银台端口映射给浏览器。签名回调和交易管理端点继续在回环端口处理。
const publishedCheckoutPort = Number(process.env.PETTRAVEL_TRADE_CHECKOUT_LISTEN_PORT || 0);
if (publishedCheckoutPort) {
    if (!Number.isInteger(publishedCheckoutPort) || publishedCheckoutPort === port
        || publishedCheckoutPort < 1 || publishedCheckoutPort > 65_535) {
        throw new Error('公开收银台端口不合法');
    }
    const checkoutServer = http.createServer({ maxHeaderSize: 8_192 }, (request, response) => {
        let pathname;
        try { pathname = new URL(request.url, 'http://127.0.0.1').pathname; }
        catch { jsonResponse(response, 400, { message: '收银台请求不合法' }); return; }
        if (pathname !== '/checkout' || !['GET', 'POST'].includes(request.method)) {
            jsonResponse(response, 404, { message: '收银台端点不存在' });
            return;
        }
        handle(request, response).catch(error => {
            if (!response.headersSent && !response.destroyed) {
                jsonResponse(response, error.status ?? 503, { message: '收银台暂未完成请求' });
            }
        });
    });
    checkoutServer.headersTimeout = 5_000;
    checkoutServer.requestTimeout = 5_000;
    checkoutServer.keepAliveTimeout = 1_000;
    checkoutServer.listen(publishedCheckoutPort, '0.0.0.0');
}

setInterval(deliverDue, 200).unref();
