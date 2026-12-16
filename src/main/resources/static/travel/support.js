import { request } from './api.js';
import { button, empty, field, form, heading, input, node } from './ui.js';

function ticketCard(ticket, action) {
    return node('article', { class: 'data-row' },
        node('div', { class: 'row-main' }, node('h3', {}, ticket.subject),
            node('p', {}, '工单 #' + ticket.id + (ticket.orderId ? ' · 订单 #' + ticket.orderId : '')),
            node('p', {}, ticket.description), ticket.reply && node('p', {}, '客服回复 · ' + ticket.reply)),
        node('span', { class: 'state ' + (ticket.state === 'OPEN' ? 'pending' : 'positive') },
            ticket.state === 'OPEN' ? '待处理' : '已回复'), action);
}

export async function supportPage(session, signal, showDialog, closeDialog) {
    const base = 'support/tickets';
    const list = node('div', { class: 'data-list' });
    let pending;
    const details = node('details', { class: 'data-row' }, node('summary', {}, '取消及退款'),
        node('p', {}, '未支付订单可从「我的订单」取消。已支付订单按页面可用操作提交退款申请，'
            + '审核结果与到账状态以退款明细为准。'));
    await load();
    const feedback = node('p', { class: 'form-error', role: 'status' });
    const reload = button('刷新工单', async () => {
        feedback.textContent = '';
        reload.disabled = true;
        try { await load(); }
        catch (problem) { if (!signal.aborted) feedback.textContent = problem.message; }
        finally { reload.disabled = false; }
    });
    return node('div', { class: 'page-section' }, heading('帮助与客服', null,
        node('div', { class: 'actions' }, reload, button('创建客服工单', open, 'primary'))), details, feedback, list);

    async function load() {
        const records = await request(base, { session, signal });
        list.replaceChildren(...records.map(row => ticketCard(row)),
            records.length === 0 && empty('暂无工单', '提交问题后，可在这里查看客服回复。'));
    }

    function open() {
        showDialog('创建人工客服工单', form([
            field('主题', input('subject', { required: true, maxlength: 80 })),
            field('关联订单编号（可选）', input('orderId', { inputmode: 'numeric', pattern: '[1-9][0-9]{0,18}' })),
            field('问题描述', node('textarea', { name: 'description', required: true, maxlength: 1000, rows: 4 }))
        ], '提交工单', async data => {
            const fields = { subject: data.subject, description: data.description, orderId: data.orderId || null };
            const content = JSON.stringify(fields);
            if (pending?.content !== content) pending = { content, requestId: crypto.randomUUID() };
            await request(base, { method: 'POST', body: { ...fields, requestId: pending.requestId }, session, signal });
            pending = undefined;
            closeDialog();
            await load();
        }));
    }
}

export async function supportAdminPage(session, signal, showDialog, closeDialog) {
    const base = 'admin/support';
    const list = node('div', { class: 'data-list' });
    const stats = node('div', { class: 'data-list' });
    const feedback = node('p', { role: 'status', class: 'form-error' });
    const filter = node('select', { 'aria-label': '工单状态' }, node('option', { value: 'false' }, '待处理'),
        node('option', { value: 'true' }, '已回复'));
    filter.addEventListener('change', () => load().catch(error => { feedback.textContent = error.message; }));
    await Promise.all([load(), usage()]);
    return node('div', { class: 'page-section' }, heading('客服工作台', null, filter), feedback, list,
        node('details', { class: 'data-row' }, node('summary', {}, 'AI 调用统计'), stats));

    async function load() {
        feedback.textContent = '';
        const rows = await request(base + '/tickets?resolved=' + filter.value, { session, signal });
        list.replaceChildren(...rows.map(row => ticketCard(row, row.state === 'OPEN' &&
            button('回复并结案', () => showDialog('回复工单 #' + row.id,
                form([field('客服回复', node('textarea', { name: 'message', required: true, maxlength: 1000, rows: 4 }))],
                    '提交回复', async data => {
                        await request(base + '/tickets/' + row.id + '/reply', {
                            method: 'POST', body: data, session, signal
                        });
                        closeDialog();
                        await load();
                    }))))), rows.length === 0 && empty('暂无工单', '此状态下暂时没有工单。'));
    }

    async function usage() {
        const data = await request(base + '/ai-usage', { session, signal });
        stats.replaceChildren(node('h3', {}, '最近 24 小时的客服工具调用'),
            ...data.last24Hours.map(item => node('p', {}, item.tool + ' · ' + item.outcome + ' · ' + item.count)),
            data.last24Hours.length === 0 && node('p', {}, '暂无记录'),
            node('h3', {}, '本进程启动后的 AI 指标'),
            ...data.sinceProcessStarted.map(item => node('p', {}, [item.metric, item.scope, item.outcome,
                item.kind, item.statistic, Math.round(item.value * 100) / 100].filter(value => value != null).join(' · '))),
            data.sinceProcessStarted.length === 0 && node('p', {}, '暂无指标'));
    }
}
