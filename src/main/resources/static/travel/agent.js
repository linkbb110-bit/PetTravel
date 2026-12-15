import { request } from './api.js';
import { readAssistantEvents } from './assistant-protocol.js';
import { citationItem } from './knowledge-view.js';
import { button, field, form, node, price } from './ui.js';

const statuses = {
    PLANNING: '正在规划',
    NEEDS_INPUT: '待补充',
    AWAITING_CONFIRMATION: '待确认',
    CONFIRMING: '正在核实预约',
    BOOKED: '已创建预约单',
    FAILED: '需重新规划',
    CANCELLED: '已取消',
    EXPIRED: '任务已过期'
};
const tools = {
    getMyPetInfo: '本人宠物', checkEligibility: '宠物资质',
    searchAvailableRoutes: '场次与时间冲突', rankCandidates: '候选排序', searchKnowledge: '出行知识'
};
const dates = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit'
});

export function confirmationBody(proposal, requestId) {
    return {
        requestId, proposalId: proposal.id, revision: proposal.revision,
        petId: proposal.petId, sessionId: proposal.sessionId, amount: String(proposal.amount)
    };
}

export function agentPanel({ session, signal, showDialog, closeDialog }) {
    const startText = node('textarea', { required: true, maxlength: 1200, rows: 2,
        placeholder: '带豆包在 2027-01-16 09:00-17:00 出行，预算 150 元' });
    const options = node('select', { 'aria-label': '恢复出行任务' });
    const area = node('div', { class: 'agent-result' });
    const feedback = node('p', { class: 'assistant-status', role: 'status', 'aria-live': 'polite' });
    const shell = node('details', { class: 'agent-panel', hidden: true },
        node('summary', {}, '规划出行与预约'),
        node('div', { class: 'agent-workspace' },
            node('p', { class: 'assistant-muted' }, '填写宠物、日期和预算。可补充时间、地区、活动偏好或知识问题。'),
            form([field('出行需求', startText)], '生成出行方案', start),
            field('历史出行任务', options), feedback, area));
    startText.name = 'goal';
    let conversation;
    let watch;
    let selected;
    let startKey;
    let tasks = [];
    options.addEventListener('change', () => { void readTask(options.value); });
    signal.addEventListener('abort', () => watch?.abort(), { once: true });

    function subpath() { return 'ai/assistant/conversations/' + conversation + '/agent/tasks'; }
    function path(id = selected) { return subpath() + '/' + id; }
    function tell(message = '') { feedback.textContent = message; }

    async function selectConversation(id) {
        watch?.abort();
        conversation = id;
        selected = undefined;
        shell.hidden = !id;
        area.replaceChildren();
        options.replaceChildren(node('option', { value: '' }, '选择任务'));
        startText.value = '';
        startKey = undefined;
        tasks = [];
        tell();
        if (!id) return;
        try {
            const items = await request(subpath(), { session, signal });
            if (conversation !== id || signal.aborted) return;
            tasks = items;
            updateOptions();
            if (tasks.length) {
                shell.open = true;
                await readTask(tasks[0].id);
            }
        } catch (error) {
            if (conversation === id && !signal.aborted) tell(error.message);
        }
    }

    function updateOptions() {
        options.replaceChildren(node('option', { value: '' }, '选择任务'),
            ...tasks.map(task => node('option', { value: task.id },
                (statuses[task.state] || task.state) + ' · ' + task.goal.slice(0, 48))));
        options.value = selected || '';
    }

    async function start({ goal }) {
        const current = conversation;
        const text = goal.trim();
        if (!current || !text) throw new Error('请填写出行需求。');
        if (startKey?.goal !== text) startKey = { goal: text, key: crypto.randomUUID() };
        const view = await request(subpath(), { method: 'POST', session, signal,
            body: { requestId: startKey.key, goal: text } });
        if (conversation !== current || signal.aborted) return;
        startKey = undefined;
        startText.value = '';
        selected = view.task.id;
        show(view);
        void subscribe(view);
    }

    async function readTask(id) {
        watch?.abort();
        selected = id;
        if (!id) { area.replaceChildren(); tell(); return; }
        try {
            const view = await request(path(id), { session, signal });
            if (id === selected && !signal.aborted) {
                show(view);
                void subscribe(view);
            }
        } catch (error) {
            if (id === selected && !signal.aborted) tell(error.message);
        }
    }

    async function subscribe(view) {
        watch?.abort();
        if (!['PLANNING', 'CONFIRMING'].includes(view.task.state)) return;
        const controller = new AbortController();
        watch = controller;
        try {
            const response = await fetch('/api/' + path(view.task.id) + '/events', {
                signal: controller.signal, cache: 'no-store', redirect: 'error',
                headers: { Authorization: 'Bearer ' + session.token, Accept: 'text/event-stream' }
            });
            if (!response.ok) throw new Error('暂时无法订阅任务。');
            await readAssistantEvents(response.body, (event, payload) => {
                if (event === 'agent' && !controller.signal.aborted && selected === payload.task.id) show(payload);
                if (event === 'error') tell('任务状态暂不可用，可刷新任务。');
            });
        } catch (error) {
            if (!controller.signal.aborted && !signal.aborted) tell('任务连接已断开，可刷新任务。');
        }
    }

    function show(view) {
        const { task, proposal, steps } = view;
        const currentPath = path(task.id);
        const taskIndex = tasks.findIndex(row => row.id === task.id);
        if (taskIndex < 0) tasks.unshift(task);
        else tasks[taskIndex] = task;
        updateOptions();
        const actions = [];
        if (['NEEDS_INPUT', 'AWAITING_CONFIRMATION', 'FAILED'].includes(task.state)) {
            actions.push(button('补充或修改方案', () => showDialog('补充出行需求',
                form([field('新的要求', node('textarea', { name: 'clarification', rows: 3, maxlength: 1200,
                    required: true }))], '重新规划', async data => {
                    await change('/revise', { revision: task.revision, clarification: data.clarification }, currentPath);
                    closeDialog();
                }))));
        }
        if (['PLANNING', 'NEEDS_INPUT', 'AWAITING_CONFIRMATION', 'FAILED'].includes(task.state)) {
            actions.push(button('取消任务', () => showDialog('取消出行任务',
                form([], '取消任务及提案', async () => {
                    await change('/cancel', { revision: task.revision }, currentPath);
                    closeDialog();
                })), 'plain'));
        }
        actions.push(button('刷新任务', () => readTask(task.id), 'plain'));
        tell(task.message || statuses[task.state]);
        area.replaceChildren(
            node('p', { class: 'agent-goal' }, task.goal),
            steps.length > 0 && node('ul', { class: 'agent-steps', 'aria-label': '已记录的任务步骤' },
                ...steps.map(step => node('li', {}, (tools[step.tool] || '业务校验') + ' · ' + step.summary))),
            proposal && proposalCard(proposal, task, currentPath),
            node('div', { class: 'assistant-actions' }, ...actions));
    }

    function proposalCard(proposal, task, currentPath) {
        const data = proposal.snapshot;
        const amount = price(proposal.amount);
        const period = dates.format(new Date(data.startsAt)) + ' 至 ' + dates.format(new Date(data.endsAt));
        const references = data.sources.map(source => citationItem(source, { session, signal, showDialog }));
        const metadata = node('dl', { class: 'agent-facts' },
            node('dt', {}, '宠物'), node('dd', {}, data.petName),
            node('dt', {}, '出行时间（北京时间）'), node('dd', {}, period),
            node('dt', {}, '预计成交金额'), node('dd', {}, amount),
            node('dt', {}, '场次余量快照'), node('dd', {}, String(data.stock)),
            node('dt', {}, '资质与时间冲突'), node('dd', {}, data.eligible && data.conflictFree ? '查询时校验通过' : '需复核'));
        const controls = [];
        if (task.state === 'AWAITING_CONFIRMATION' && proposal.state === 'OFFERED') {
            controls.push(button('核对并预约', () => showDialog('确认创建预约单',
                node('p', {}, data.petName + ' · ' + data.routeTitle + ' · ' + amount),
                node('p', {}, period),
                form([], '确认预约', async () => {
                    const storageKey = 'pettravel.agent.confirm.' + proposal.id;
                    let key = sessionStorage.getItem(storageKey);
                    if (!key) {
                        key = crypto.randomUUID();
                        sessionStorage.setItem(storageKey, key);
                    }
                    try {
                        await change('/confirm', confirmationBody(proposal, key), currentPath);
                        closeDialog();
                    } catch (error) {
                        if (!signal.aborted && currentPath === path()) void readTask(task.id);
                        throw error;
                    }
                })), 'primary'));
        }
        if (proposal.orderId) {
            controls.push(button('查看订单详情', () => { void orderDetail(proposal.orderId); }, 'primary'));
        }
        return node('article', { class: 'agent-card', 'aria-label': '出行方案' },
            node('div', { class: 'agent-card-title' }, node('h3', {}, data.routeTitle),
                node('span', { class: 'agent-state' }, statuses[task.state])),
            metadata, node('p', { class: 'assistant-muted' }, data.reason),
            proposal.state === 'OFFERED' && node('p', { class: 'assistant-muted' },
                '有效期至 ' + dates.format(new Date(proposal.expiresAt)) + '，方案不占用名额。'),
            references.length > 0 && node('details', { open: true, class: 'assistant-citations' },
                node('summary', {}, '出行知识来源'), node('ul', {}, ...references)),
            node('div', { class: 'assistant-actions' }, ...controls));
    }

    async function change(suffix, body, expectedPath) {
        const view = await request(expectedPath + suffix, { method: 'POST', body, session, signal });
        if (expectedPath !== path() || signal.aborted) return;
        show(view);
        void subscribe(view);
    }

    async function orderDetail(id) {
        try {
            const order = await request('order/' + encodeURIComponent(id), { session, signal });
            if (signal.aborted) return;
            showDialog('预约订单详情', node('p', {}, '订单 #' + order.id),
                node('p', {}, order.routeTitleSnapshot + ' · ' + price(order.orderAmount)),
                node('a', { class: 'button primary', href: '#orders', onClick: closeDialog }, '前往我的订单'));
        } catch (error) {
            if (!signal.aborted) tell(error.message);
        }
    }

    return { shell, selectConversation };
}
