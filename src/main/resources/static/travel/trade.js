import { request } from './api.js';
import { button, field, form, node, option, price } from './ui.js';

const beijingTime = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium', hourCycle: 'h23'
});
const paymentLabels = {
    CREATE_PENDING: '正在发起支付',
    OPEN: '等待模拟付款',
    UNKNOWN: '支付结果待确认',
    CLOSED: '支付流水已关闭',
    FAILED: '渠道确认未收款',
    SUCCEEDED: '渠道已确认付款'
};
const refundLabels = {
    REQUESTED: '待审核',
    APPROVED: '审核通过，等待提交渠道',
    SUBMITTED: '渠道处理中',
    UNKNOWN: '退款结果待确认',
    REJECTED: '退款审核未通过',
    FAILED: '渠道确认未退款',
    SUCCEEDED: '退款已确认'
};
const refundReasons = {
    CHANGE_OF_PLAN: '行程变更',
    PET_UNAVAILABLE: '宠物无法出行',
    OTHER: '其他'
};

export function paymentDeadline(order) {
    const time = formatTime(order.paymentDeadlineAt);
    return time && node('p', {}, '支付截止（北京时间） ' + time);
}

export function orderTradeActions(order, session, capabilities, context) {
    const pending = order.orderStatus === 0;
    const gateway = order.paymentPolicy === 'GATEWAY';
    const free = order.paymentPolicy === 'FREE';
    const canCancel = pending || (free && order.orderStatus === 1 && before(order.sessionStartsAt));
    const withinPaymentWindow = !order.paymentDeadlineAt || before(order.paymentDeadlineAt);
    const canDemoPay = capabilities.demoPaymentsEnabled && !gateway && !free && pending && withinPaymentWindow;
    const actions = [
        canCancel && button('取消预约', () => confirmLegacyAction(order, session, context, 'cancel'), 'plain'),
        canDemoPay && button('确认支付（演示）', () => confirmLegacyAction(order, session, context, 'pay')),
        free && pending && withinPaymentWindow && button('确认零元订单', () => confirmFree(order, session, context)),
        gateway && button('查看支付详情', () => showPayment(order, session, capabilities, context)),
        gateway && !pending && button('查看退款详情', () => showRefunds(order, session, context), 'plain')
    ].filter(Boolean);
    return actions.length ? node('div', { class: 'actions' }, ...actions) : null;
}

function formatTime(value) {
    if (!value) return '';
    const time = new Date(value);
    return Number.isFinite(time.getTime()) ? beijingTime.format(time) : '';
}

function before(value) {
    return Boolean(value) && Date.parse(value) > Date.now();
}

function amountText(transaction) {
    const amount = Number(transaction.amountMinor);
    return transaction.currency === 'CNY' ? price(amount / 100)
        : (amount / 100).toFixed(2) + ' ' + transaction.currency;
}

function confirmLegacyAction(order, session, context, operation) {
    const demoPay = operation === 'pay';
    const title = demoPay ? '确认演示支付' : '取消预约';
    const detail = demoPay ? '演示确认只更新本地订单状态。'
        : order.paymentPolicy === 'GATEWAY' ? '系统会核对支付渠道后关单，请刷新订单查看处理状态。'
        : '确认后将取消这笔预约。';
    context.showDialog(title, node('p', {}, detail), form([], title, async () => {
        const changed = await request('order/' + encodeURIComponent(order.id) + '/' + operation,
            { method: 'POST', session });
        context.dialog.close();
        context.refresh();
        context.notify(changed === false ? '请刷新订单查看最新状态。' : demoPay ? '支付状态已更新。' : '预约已取消。');
    }));
}

function confirmFree(order, session, context) {
    context.showDialog('确认零元订单', node('p', {}, '本次预约金额为零，确认后可查看预约状态。'),
        form([], '确认零元订单', async () => {
            const result = await request('orders/' + encodeURIComponent(order.id) + '/free-confirm',
                { method: 'POST', session });
            context.dialog.close();
            context.refresh();
            if (result.status === 'SUCCEEDED') context.notify('零元订单已确认。');
        }));
}

function openLedger(title, refreshLabel, context, read, draw) {
    const details = node('div', { class: 'form-stack', 'aria-live': 'polite' });
    const refresh = button(refreshLabel, load);
    async function load() {
        if (refresh.disabled) return;
        refresh.disabled = true;
        details.setAttribute('aria-busy', 'true');
        details.replaceChildren(node('p', { role: 'status' }, '正在查询账本…'));
        try {
            const records = await read();
            if (details.isConnected) details.replaceChildren(...draw(records, load));
        } catch (error) {
            if (details.isConnected) details.replaceChildren(node('p', { class: 'form-error', role: 'alert' }, error.message));
        } finally {
            refresh.disabled = false;
            details.removeAttribute('aria-busy');
        }
    }
    // 账本与订单是独立状态。关闭详情时重新查询订单列表。
    context.dialog.addEventListener('close', context.refresh, { once: true });
    context.showDialog(title, node('div', { class: 'form-stack' }, details, node('div', { class: 'actions' }, refresh)));
    void load();
}

function showPayment(order, session, capabilities, context) {
    const endpoint = 'orders/' + encodeURIComponent(order.id) + '/payments';
    const storage = operationKey('pay', order, session);
    openLedger('支付详情', '刷新支付状态', context, () => request(endpoint, { session }), (payments, load) => {
        const latest = payments[0];
        clearObservedOperation(storage, latest?.merchantPaymentNo);
        const display = latest
            ? [node('h3', {}, paymentLabels[latest.status] || '支付结果待核对'),
                node('p', {}, '商户支付单号 ' + latest.merchantPaymentNo),
                node('p', {}, '金额 ' + amountText(latest))]
            : [node('p', {}, '暂无支付流水。')];
        if (latest?.status === 'SUCCEEDED') display.push(node('p', { class: 'info' }, '预约状态以订单列表为准。'));
        const checkoutUrl = latest?.status === 'OPEN' ? safeCheckout(latest) : null;
        if (checkoutUrl) {
            display.push(node('div', { class: 'actions' }, node('a', { class: 'button primary', href: checkoutUrl,
                target: '_blank', rel: 'noopener noreferrer' }, '前往模拟收银台')));
        }
        const canStart = order.orderStatus === 0 && before(order.paymentDeadlineAt)
            && (latest ? latest.retryAllowed === true : !capabilities.demoPaymentsEnabled);
        if (canStart) {
            display.push(form([], latest ? '重新发起模拟支付' : '发起模拟支付', async () => {
                const operation = pendingOperation(storage, latest?.merchantPaymentNo);
                await request(endpoint, { method: 'POST', body: { channel: 'SIMULATOR' },
                    session, idempotencyKey: operation.key });
                sessionStorage.removeItem(storage);
                await load();
            }));
        }
        return display;
    });
}

function safeCheckout(payment) {
    try {
        const url = new URL(payment.checkoutUrl);
        const valid = url.protocol === 'http:' && url.hostname === '127.0.0.1' && url.port
            && !url.username && !url.password && !url.hash && url.pathname === '/checkout'
            && url.searchParams.get('paymentNo') === payment.merchantPaymentNo
            && /^[a-f0-9]{64}$/.test(url.searchParams.get('capability') || '');
        return valid ? url.href : null;
    } catch {
        return null;
    }
}

function showRefunds(order, session, context) {
    const endpoint = 'orders/' + encodeURIComponent(order.id) + '/refunds';
    const storage = operationKey('refund', order, session);
    openLedger('退款详情', '刷新退款进度', context, () => request(endpoint, { session }), (refunds, load) => {
        const normalRefunds = refunds.filter(refund => refund.purpose === 'ORDER_CANCELLATION');
        const latest = normalRefunds[0];
        clearObservedOperation(storage, latest?.merchantRefundNo);
        const display = refunds.length ? refunds.map(renderRefund) : [node('p', {}, '暂无退款申请。')];
        if (order.orderStatus === 1 && before(order.sessionStartsAt)
                && normalRefunds.every(refund => refund.status === 'REJECTED')) {
            display.push(refundRequest(endpoint, latest?.merchantRefundNo, storage, session, load));
        }
        return display;
    });
}

function renderRefund(refund) {
    const exceptional = refund.purpose === 'EXCEPTION_REFUND';
    const refundedAt = refund.status === 'SUCCEEDED' && formatTime(refund.refundedAt);
    return node('article', { class: 'booking-info row-main' },
        node('h3', {}, refundLabels[refund.status] || '退款结果待核对'),
        node('p', {}, (exceptional ? '异常款项退回' : '整单退款') + ' · ' + amountText(refund)),
        node('p', {}, '商户退款单号 ' + refund.merchantRefundNo),
        refundedAt && node('p', {}, '退款时间（北京时间） ' + refundedAt));
}

function refundRequest(endpoint, latest, storage, session, load) {
    const container = node('div');
    const resumed = readOperation(storage);
    const action = button('申请退款', () => {
        const reason = node('select', { name: 'reason', required: true, disabled: Boolean(resumed) },
            option('', '请选择退款原因'), ...Object.entries(refundReasons).map(([code, label]) =>
                option(code, label, resumed?.reason === code)));
        container.replaceChildren(form([field('退款原因', reason)], '提交退款申请', async data => {
            const operation = pendingOperation(storage, latest, data.reason);
            await request(endpoint, { method: 'POST', body: { reasonCode: operation.reason },
                session, idempotencyKey: operation.key });
            sessionStorage.removeItem(storage);
            await load();
        }));
        if (!resumed) reason.focus();
    }, 'primary');
    container.append(action);
    return container;
}

function operationKey(kind, order, session) {
    return 'pettravel.trade.' + kind + ':' + session.username + ':' + order.id;
}

function readOperation(storage) {
    try {
        const operation = JSON.parse(sessionStorage.getItem(storage));
        return operation && typeof operation.key === 'string' ? operation : null;
    } catch {
        return null;
    }
}

function clearObservedOperation(storage, latest) {
    const operation = readOperation(storage);
    if (operation && latest && latest !== operation.previous) sessionStorage.removeItem(storage);
}

function pendingOperation(storage, latest, reason) {
    // 网络应答丢失后继续提交原幂等键及原始参数，直到账本证实已有新流水。
    const saved = readOperation(storage);
    if (saved) return saved;
    const operation = { key: crypto.randomUUID(), previous: latest, reason };
    sessionStorage.setItem(storage, JSON.stringify(operation));
    return operation;
}
