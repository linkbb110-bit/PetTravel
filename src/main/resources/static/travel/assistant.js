import { currentSession, request, saveSession } from './api.js';
import { readAssistantEvents, safeAssistantUrl } from './assistant-protocol.js';
import { button, field, form, heading, input, node } from './ui.js';
import { citationItem } from './knowledge-view.js';
import { agentPanel } from './agent.js';

const base = 'ai/assistant/conversations';
const errors = {
    BUSY: '助手正在处理其他请求，请稍后重试。',
    MODEL_ERROR: '生成失败，可以重新生成。',
    TIMEOUT: '已达到生成时限，可以重新生成。',
    EMPTY_RESPONSE: '未收到回答，可以重新生成。',
    PERSISTENCE: '保存结果暂未确认，请刷新历史。',
    IN_PROGRESS: '这个请求仍在生成中。',
    STOPPED: '已停止生成。',
    DISCONNECTED: '连接已断开，已生成的部分可以保留。',
    EXPIRED: '生成未完成，可以重新生成。'
};
const toolNames = { getMyPetInfo: '读取本人宠物', searchAvailableRoutes: '查询可约场次', knowledgeSearch: '检索出行知识', ownedOrder: '查询本人订单',
    paymentStatus: '查询支付状态', refundStatus: '查询退款进度' };

function inline(text) {
    const pieces = [];
    const marks = /\*\*([^*\n]+)\*\*|`([^`\n]+)`|\[([^\]\n]+)\]\(([^()\s]+)\)/g;
    let cursor = 0;
    for (const match of text.matchAll(marks)) {
        pieces.push(text.slice(cursor, match.index));
        const url = match[4] && safeAssistantUrl(match[4]);
        if (match[1]) pieces.push(node('strong', {}, match[1]));
        else if (match[2]) pieces.push(node('code', {}, match[2]));
        else if (url) pieces.push(node('a', { href: url, target: '_blank', rel: 'noopener noreferrer' }, match[3]));
        else pieces.push(match[0]);
        cursor = match.index + match[0].length;
    }
    pieces.push(text.slice(cursor));
    return pieces;
}

function markdown(text) {
    const blocks = [];
    let list;
    let code;
    for (const line of text.split('\n')) {
        if (line.startsWith('```')) {
            if (code) blocks.push(node('pre', {}, node('code', {}, code.join('\n'))));
            code = code ? null : [];
            list = null;
        } else if (code) {
            code.push(line);
        } else if (/^[-*] /.test(line)) {
            if (!list) {
                list = node('ul');
                blocks.push(list);
            }
            list.append(node('li', {}, ...inline(line.slice(2))));
        } else {
            list = null;
            if (line.trim()) {
                const title = /^#{1,4}\s+/.test(line);
                blocks.push(node(title ? 'h4' : 'p', {}, ...inline(line.replace(/^#{1,4}\s+/, ''))));
            }
        }
    }
    if (code) blocks.push(node('pre', {}, node('code', {}, code.join('\n'))));
    return blocks;
}

function storedDetails(raw) {
    try { return raw ? JSON.parse(raw) : {}; }
    catch { return {}; }
}

export async function assistantPage(session, signal, { routeCard, showDialog, closeDialog }) {
    let conversations = await request(base, { session, signal });
    const agent = agentPanel({ session, signal, showDialog, closeDialog });
    let selected;
    let pageBefore;
    let rows = [];
    let flight;
    let revision = 0;
    let changing = false;
    const list = node('div', { class: 'assistant-history-list' });
    const title = node('h2', {}, '新对话');
    const status = node('p', { class: 'assistant-status', role: 'status', 'aria-live': 'polite' });
    const timeline = node('div', { class: 'assistant-timeline', tabindex: 0, 'aria-label': '聊天消息' });
    const box = node('textarea', { name: 'message', rows: 2, maxlength: 1200,
        placeholder: '询问出行准备，或告诉我出发日期和预算', 'aria-label': '消息' });
    const send = node('button', { type: 'submit', class: 'button primary' }, '发送');
    const create = button('新建对话', newChat, 'primary');
    const rename = button('重命名', renameChat, 'plain');
    const remove = button('删除', removeChat, 'plain');
    const older = button('较早消息', olderMessages, 'plain');
    const stop = button('停止生成', stopTurn);
    const regenerate = button('重新生成', () => run(rows.findLast(row => row.role === 'USER')?.content), 'plain');
    const composer = node('form', { class: 'assistant-composer' }, box, node('div', { class: 'assistant-actions' }, regenerate, stop, send));
    const offlineMessage = '网络已断开。';
    const network = () => {
        if (!navigator.onLine) inform(offlineMessage);
        else if (status.textContent === offlineMessage) inform();
        controls();
    };
    window.addEventListener('online', network, { signal });
    window.addEventListener('offline', network, { signal });
    signal.addEventListener('abort', () => flight?.controller.abort(), { once: true });
    composer.addEventListener('submit', event => { event.preventDefault(); void run(box.value); });
    box.addEventListener('keydown', event => {
        if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
            event.preventDefault();
            composer.requestSubmit();
        }
    });

    function inform(message = '') { status.textContent = message; }
    function pending() { return rows.findLast(row => row.status === 'GENERATING'); }
    function controls() {
        const busy = Boolean(flight || pending());
        const locked = Boolean(flight || changing);
        create.disabled = locked;
        rename.disabled = !selected || locked;
        remove.disabled = !selected || busy || changing;
        older.hidden = !pageBefore;
        older.disabled = locked;
        send.disabled = busy || changing || !navigator.onLine;
        stop.hidden = !busy;
        stop.disabled = !navigator.onLine;
        regenerate.hidden = busy || !rows.some(row => row.role === 'USER');
        regenerate.disabled = changing || !navigator.onLine;
        for (const item of list.querySelectorAll('button')) item.disabled = locked;
    }

    function drawList() {
        list.replaceChildren(...conversations.map(row => node('button', { type: 'button', class: 'assistant-session',
            title: row.title, 'aria-current': row.id === selected?.id ? 'true' : undefined,
            onClick: () => load(row) }, row.title)));
        if (!conversations.length) list.append(node('p', { class: 'assistant-muted' }, '暂无会话'));
        controls();
    }

    function message(row) {
        const person = row.role === 'USER';
        const details = storedDetails(row.details);
        const references = (details.citations ?? []).map(source => citationItem(source, { session, signal, showDialog }));
        return node('article', { class: 'assistant-message ' + (person ? 'assistant-user' : 'assistant-reply') },
            node('strong', { class: 'assistant-author' }, person ? '你' : '出行助手'),
            node('div', { class: 'assistant-text' }, ...(person ? [node('p', {}, row.content)]
                : markdown(row.content || (row.status === 'GENERATING' ? '正在准备回答…' : '')))),
            !person && row.error && node('p', { class: 'assistant-muted' }, errors[row.error] || '该消息未完整生成。'),
            details.routes?.length > 0 && node('div', { class: 'assistant-cards' },
                ...details.routes.map((route, index) => routeCard(route, index, session, true))),
            references.length > 0 && node('details', { class: 'assistant-citations', open: true },
                node('summary', {}, '引用来源'), node('ul', {}, ...references)));
    }

    function drawMessages(scroll = true) {
        timeline.replaceChildren(...rows.map(message));
        if (!rows.length) {
            const suggestions = ['第一次带宠物出门要准备什么？', '帮我推荐预算 120 元以内的路线', '查看我的宠物档案'];
            timeline.append(node('div', { class: 'assistant-empty' }, node('h3', {}, '今天想带毛孩子去哪？'),
                node('div', { class: 'assistant-suggestions' }, ...suggestions.map(text =>
                    button(text, () => { box.value = text; box.focus(); })))));
        }
        if (scroll) timeline.scrollTop = timeline.scrollHeight;
        controls();
    }

    async function load(row) {
        const generation = ++revision;
        selected = row;
        void agent.selectConversation(row?.id);
        rows = [];
        pageBefore = null;
        title.textContent = row?.title ?? '新对话';
        drawList();
        drawMessages();
        if (!row) return;
        changing = true;
        controls();
        inform('正在加载历史消息…');
        try {
            const page = await request(base + '/' + row.id + '/messages', { session, signal });
            if (generation !== revision) return;
            rows = page.messages;
            pageBefore = page.before;
            inform();
            drawMessages();
        } catch (error) {
            if (!signal.aborted && generation === revision) inform(error.message);
        } finally {
            if (generation === revision) { changing = false; controls(); }
        }
    }

    async function olderMessages() {
        const generation = revision;
        if (!selected || !pageBefore) return;
        const height = timeline.scrollHeight;
        const top = timeline.scrollTop;
        older.disabled = true;
        try {
            const page = await request(base + '/' + selected.id + '/messages?before=' + encodeURIComponent(pageBefore), { session, signal });
            if (generation !== revision || flight) return;
            rows = [...page.messages, ...rows];
            pageBefore = page.before;
            drawMessages(false);
            timeline.scrollTop = top + timeline.scrollHeight - height;
        } catch (error) {
            if (!signal.aborted) inform(error.message);
        } finally { controls(); }
    }

    async function createChat(titleText) {
        const row = await request(base, { method: 'POST', body: { title: titleText }, session, signal });
        conversations = [row, ...conversations];
        await load(row);
        return row;
    }

    async function newChat() {
        if (flight || changing) return;
        changing = true;
        controls();
        try {
            await createChat('新对话');
            box.focus();
        } catch (error) {
            if (!signal.aborted) inform(error.message);
        } finally { changing = false; controls(); }
    }

    function renameChat() {
        if (!selected) return;
        const target = selected;
        showDialog('重命名对话', form([field('会话名称', input('title',
            { required: true, maxlength: 80, value: target.title }))], '保存名称', async data => {
            const renamed = await request(base + '/' + target.id,
                { method: 'PATCH', body: { title: data.title.trim() }, session, signal });
            conversations = conversations.map(row => row.id === renamed.id ? renamed : row);
            if (selected?.id === renamed.id) { selected = renamed; title.textContent = renamed.title; }
            closeDialog();
            drawList();
        }));
    }

    function removeChat() {
        if (!selected) return;
        const target = selected;
        showDialog('删除对话', node('p', {}, '删除后将无法恢复此对话的历史消息。'),
            form([], '确认删除', async () => {
                await request(base + '/' + target.id, { method: 'DELETE', session, signal });
                conversations = conversations.filter(row => row.id !== target.id);
                closeDialog();
                await load(conversations[0]);
            }));
    }

    async function run(question) {
        const text = question?.trim();
        if (!text || flight || pending() || changing) return;
        if (new TextEncoder().encode(text).length > 2400) { inform('消息太长，请缩短后再发送。'); return; }
        changing = true;
        controls();
        try {
            if (!selected) await createChat(Array.from(text).slice(0, 28).join(''));
        } catch (error) {
            if (!signal.aborted) inform(error.message);
            return;
        } finally {
            changing = false;
            controls();
        }
        if (signal.aborted) return;

        const controller = new AbortController();
        const id = selected.id;
        const requestId = crypto.randomUUID();
        flight = { controller, id, requestId, accepted: false };
        const saved = [...rows];
        const answer = { requestId, role: 'ASSISTANT', status: 'GENERATING', content: '' };
        const live = {};
        rows.push({ requestId, role: 'USER', content: text }, answer);
        box.value = '';
        inform('正在生成…');
        drawMessages();
        let accepted = false;
        try {
            const response = await fetch('/api/' + base + '/' + id + '/stream', {
                method: 'POST', redirect: 'error', cache: 'no-store', signal: controller.signal,
                headers: { Accept: 'text/event-stream, application/json', 'Content-Type': 'application/json',
                    Authorization: 'Bearer ' + session.token },
                body: JSON.stringify({ requestId, message: text })
            });
            if (!response.ok) {
                const problem = await response.json().catch(() => null);
                if ((response.status === 401 || problem?.code === 40302) && currentSession()?.token === session.token) {
                    saveSession(null);
                    window.dispatchEvent(new Event('sessionexpired'));
                }
                throw new Error(problem?.message || '暂时无法发送消息。');
            }
            await readAssistantEvents(response.body, (event, value) => {
                if (event === 'started') {
                    accepted = true;
                    flight.accepted = true;
                }
                if (event === 'delta') answer.content += value.text;
                if (event === 'tool') inform((toolNames[value.name] ?? '读取资料')
                    + (value.status === 'STARTED' ? '…' : value.status === 'FAILED' ? '失败' : '完成'));
                if (event === 'citation') live.citations = value;
                if (event === 'routes') live.routes = value;
                if (event === 'error') {
                    answer.error = value.code;
                    inform(errors[value.code] ?? '生成暂不可用。');
                }
                if (event === 'done') {
                    answer.status = value.status;
                    if (value.status === 'COMPLETED') inform();
                }
                if (event === 'routes' || event === 'citation') answer.details = JSON.stringify(live);
                if (event !== 'tool') drawMessages();
            });
        } catch (error) {
            if (!signal.aborted) {
                if (!accepted && !controller.signal.aborted) { rows = saved; box.value = text; }
                else if (answer.status === 'GENERATING') {
                    answer.status = 'CANCELLED';
                    answer.error = flight.stopped ? 'STOPPED' : 'DISCONNECTED';
                }
                if (!controller.signal.aborted) inform(error.message || '连接已中断。');
            }
        } finally {
            flight = undefined;
            if (!signal.aborted) { drawMessages(); box.focus(); }
        }
    }

    async function stopTurn() {
        if (flight && !flight.accepted) {
            flight.stopped = true;
            flight.controller.abort();
            inform('已停止生成。');
            return;
        }
        const target = flight ?? { id: selected?.id, requestId: pending()?.requestId };
        if (!target.requestId) return;
        stop.disabled = true;
        try {
            const stopped = await request(base + '/' + target.id + '/requests/' + target.requestId + '/stop',
                { method: 'POST', session, signal });
            if (!flight) {
                await load(selected);
                if (stopped.status === 'CANCELLED') inform('已停止生成。');
            }
        } catch (error) {
            if (!signal.aborted) inform(error.message);
        } finally { controls(); }
    }

    await load(conversations[0]);
    return node('div', { class: 'assistant-page page-section' }, heading('AI 出行助手'),
        node('div', { class: 'assistant-layout' },
            node('aside', { class: 'assistant-history', 'aria-label': '历史会话' }, create,
                node('h2', {}, '历史会话'), list),
            node('section', { class: 'assistant-chat', 'aria-label': '当前对话' },
                node('header', { class: 'assistant-chat-header' }, title, node('div', { class: 'assistant-actions' }, rename, remove)),
                node('div', { class: 'assistant-older' }, older), timeline, status, composer, agent.shell)));
}
