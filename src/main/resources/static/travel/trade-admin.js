import { request } from './api.js';
import { button, empty, field, form, heading, input, node, option } from './ui.js';

const views = {
    payments: {
        label: '支付流水',
        states: {
            CREATE_PENDING: '等待提交', OPEN: '待付款', UNKNOWN: '待核对',
            CLOSED: '已关闭', FAILED: '支付失败', SUCCEEDED: '支付成功'
        }
    },
    refunds: {
        label: '退款流水',
        states: {
            REQUESTED: '待审核', REJECTED: '已拒绝', APPROVED: '已审核，等待提交',
            SUBMITTED: '退款处理中', UNKNOWN: '待核对', SUCCEEDED: '退款成功', FAILED: '退款失败'
        }
    },
    'trade-exceptions': {
        label: '异常交易',
        states: { OPEN: '待处理', MANUAL_REVIEW: '待人工核对', RESOLVED: '已处理' }
    },
    'trade-operations': {
        label: '失败任务',
        states: { PENDING: '等待处理', PROCESSING: '处理中', SUCCEEDED: '已确认', FAILED: '处理失败' }
    }
};

const refundReasons = {
    CHANGE_OF_PLAN: '出行计划变更',
    PET_UNAVAILABLE: '宠物无法出行',
    OTHER: '其他',
    CAPTURE_AFTER_CLOSE: '关单后扣款',
    DUPLICATE_PAYMENT: '重复扣款',
    LATE_PAYMENT: '超过支付截止扣款',
    CAPTURE_AFTER_TERMINAL: '支付终态后扣款'
};

const beijingTime = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23'
});

function timeText(value) {
    if (!value) return null;
    // 交易接口以 UTC 返回存储时间，LocalDateTime JSON 可能没有显式偏移。
    const date = new Date(/(?:Z|[+-]\d{2}:\d{2})$/.test(value) ? value : value + 'Z');
    return Number.isNaN(date.valueOf()) ? null : beijingTime.format(date) + '（北京时间）';
}

function amountText(item) {
    if (item.amountMinor == null || !item.currency) return null;
    return new Intl.NumberFormat('zh-CN', { style: 'currency', currency: item.currency })
        .format(item.amountMinor / 100);
}

function fieldText(label, value) {
    return value == null ? null : node('p', {}, label + ' ', value);
}

function reference(value) {
    if (value == null) return null;
    const parts = String(value).match(/.{1,8}/g) ?? [];
    return node('span', {}, ...parts.flatMap((part, index) => index ? [node('wbr'), part] : [part]));
}

function recordHeading(view, item) {
    if (view === 'payments') return reference(item.merchantPaymentNo);
    if (view === 'refunds') return reference(item.merchantRefundNo);
    if (view === 'trade-exceptions') return reference(item.exceptionType);
    return reference(item.operationType);
}

function recordFields(view, item) {
    const context = [fieldText('订单', reference(item.orderId))];
    if (view === 'payments') {
        return [...context, fieldText('金额', amountText(item)),
            fieldText('渠道', item.channel === 'FREE' ? '零元确认' : item.channel),
            fieldText('渠道流水', reference(item.providerPaymentNo)),
            fieldText('支付时间', timeText(item.providerPaidAtUtc)),
            fieldText('创建时间', timeText(item.createTimeUtc))];
    }
    if (view === 'refunds') {
        return [...context, fieldText('金额', amountText(item)),
            fieldText('用途', item.purpose === 'EXCEPTION_REFUND' ? '异常扣款退款' : '整单退款'),
            fieldText('原因', refundReasons[item.reasonCode] ?? item.reasonCode),
            fieldText('申请时间', timeText(item.createTimeUtc)),
            fieldText('审核时间', timeText(item.reviewedAtUtc)),
            fieldText('退款时间', timeText(item.providerRefundedAtUtc)),
            fieldText('解冻时间', timeText(item.unfrozenAtUtc))];
    }
    if (view === 'trade-exceptions') {
        return [...context, fieldText('异常编号', reference(item.id)),
            fieldText('关联事实', reference(item.factId)), fieldText('发现时间', timeText(item.createTimeUtc))];
    }
    return [...context, fieldText('任务编号', reference(item.id)),
        fieldText('失败原因', reference(item.lastErrorCode)), fieldText('已重试次数', item.retryCount),
        fieldText('下次处理时间', item.retryable ? null : timeText(item.nextAttemptAtUtc))];
}

function recordStatus(view, item) {
    if (view === 'trade-operations' && item.lastErrorCode === 'CLOSE_LOCAL_REVIEW') return '本地关单待处理';
    return views[view].states[item.status] ?? '未知状态';
}

export async function showTradeAdmin(session, signal) {
    const title = '交易管理';
    if (!session) {
        return node('div', { class: 'page-section' }, heading(title),
            empty('请先登录', '请使用拥有交易管理权限的账号登录。'));
    }

    let active = 'payments';
    let before = null;
    let orderId = '';
    let status = '';
    let loadVersion = 0;
    let loading = false;

    const list = node('div');
    const filters = node('div');
    const feedback = node('p', { class: 'info', role: 'status', hidden: true });
    const problem = node('p', { class: 'form-error', role: 'alert', hidden: true });
    const refresh = button('刷新', () => load());
    const next = button('加载更多', () => load(true));
    const tabs = Object.entries(views).map(([key, view]) => {
        const control = button(view.label, () => selectView(key));
        return [key, control];
    });

    function selectView(key) {
        const changed = active !== key;
        active = key;
        if (changed) status = '';
        for (const [id, control] of tabs) {
            control.classList.toggle('primary', id === active);
            control.classList.toggle('secondary', id !== active);
            control.setAttribute('aria-pressed', String(id === active));
        }

        const orderInput = input('orderId', {
            value: orderId, inputmode: 'numeric', pattern: '[1-9][0-9]{0,18}', maxlength: 19
        });
        const defaultStatus = active === 'trade-operations' ? '待排查' : '全部状态';
        const statusInput = node('select', { name: 'status' }, option('', defaultStatus, !status),
            ...Object.entries(views[active].states).map(([value, label]) => option(value, label, value === status)));
        filters.replaceChildren(form([
            node('div', { class: 'field-pair' }, field('订单编号', orderInput), field('状态', statusInput))
        ], '筛选', async values => {
            orderId = values.orderId.trim();
            status = values.status;
            feedback.hidden = true;
            await load();
        }));
        if (changed) feedback.hidden = true;
        return load();
    }

    function rowActions(view, item) {
        const actions = node('div', { class: 'actions' });
        function addAction(label, path, message, body) {
            actions.append(button(label, async () => {
                const controls = [...actions.querySelectorAll('button')];
                controls.forEach(control => { control.disabled = true; });
                feedback.hidden = true;
                problem.hidden = true;
                try {
                    await request('admin/' + path, { method: 'POST', body, session, signal });
                    if (signal?.aborted || view !== active) return;
                    feedback.textContent = message;
                    feedback.hidden = false;
                    await load();
                } catch (error) {
                    if (!signal?.aborted && view === active) displayError(error);
                } finally {
                    controls.forEach(control => { control.disabled = false; });
                }
            }));
        }
        if (view === 'refunds' && item.purpose === 'ORDER_CANCELLATION') {
            const path = 'refunds/' + encodeURIComponent(item.merchantRefundNo);
            if (item.status === 'REQUESTED') {
                addAction('通过退款', path + '/review', '退款审核已提交。', { approve: true });
                addAction('拒绝退款', path + '/review', '退款已拒绝。', { approve: false });
            }
            if (item.status === 'FAILED' && !item.unfrozenAtUtc) {
                addAction('解冻履约', path + '/unfreeze', '履约冻结已解除。');
            }
        }
        if (view === 'trade-exceptions' && item.factRetryable === true) {
            addAction('重新核对', 'trade-facts/' + encodeURIComponent(item.factId) + '/retry', '交易事实已排队重新核对。');
        }
        if (view === 'trade-operations' && item.retryable === true) {
            addAction('重新核对', 'trade-operations/' + encodeURIComponent(item.id) + '/retry', '任务已排队重新核对。');
        }
        return actions.childElementCount ? actions : null;
    }

    function displayError(error) {
        problem.textContent = error.message;
        problem.hidden = false;
    }

    async function load(append = false) {
        if (signal?.aborted || (append && (loading || !before))) return;
        const version = ++loadVersion;
        const view = active;
        const query = new URLSearchParams();
        if (append) query.set('before', before);
        if (orderId) query.set('orderId', orderId);
        if (status) query.set('status', status);
        const params = query.toString();
        problem.hidden = true;
        loading = true;
        refresh.disabled = true;
        next.disabled = true;
        list.setAttribute('aria-busy', 'true');
        if (!append) {
            list.className = '';
            list.replaceChildren(node('p', { class: 'loading', role: 'status' }, '正在加载交易记录…'));
            before = null;
            next.hidden = true;
        }
        try {
            const page = await request('admin/' + view + (params ? '?' + params : ''), { session, signal });
            if (signal?.aborted || version !== loadVersion) return;
            before = page.nextBefore;
            const rows = page.items.map(item => node('article', { class: 'data-row' },
                node('div', { class: 'row-main' }, node('h3', {}, recordHeading(view, item)), ...recordFields(view, item)),
                node('span', { class: 'state' + (item.status === 'SUCCEEDED' && !item.lastErrorCode ? ' positive' : '') },
                    recordStatus(view, item)),
                rowActions(view, item)));
            if (append) {
                list.append(...rows);
            } else if (rows.length) {
                list.className = 'data-list';
                list.replaceChildren(...rows);
            } else {
                list.replaceChildren(empty('没有匹配的记录', '可以调整筛选条件或刷新。'));
            }
        } catch (error) {
            if (signal?.aborted || version !== loadVersion) return;
            if (!append) list.replaceChildren();
            displayError(error);
        } finally {
            if (version === loadVersion) {
                loading = false;
                list.removeAttribute('aria-busy');
                refresh.disabled = false;
                next.disabled = false;
                next.hidden = !before;
            }
        }
    }

    await selectView(active);
    return node('div', { class: 'page-section' }, heading(title, null, refresh),
        node('div', { class: 'form-stack' },
            node('div', { class: 'actions', role: 'group', 'aria-label': '交易记录类别' },
                ...tabs.map(([, control]) => control)),
            filters, feedback, problem, list, node('div', { class: 'more' }, next)));
}
