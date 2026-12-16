import { request } from './api.js';
import { downloadProof } from './member.js';
import { button, empty, field, form, heading, input, link, node, option, price } from './ui.js';

const prefix = 'admin/operations';
const tabs = { dashboard: '经营概览', routes: '路线与场次', orders: '预约订单',
    users: '用户与宠物', qualifications: '资质审核', audit: '操作记录' };
const sessionStates = { 0: '草稿', 1: '已发布', 2: '已停售', 3: '已取消', 4: '已结束' };
const orderStates = ['待支付', '已支付', '已取消', '已履约'];
const zone = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai',
    dateStyle: 'short', timeStyle: 'short', hourCycle: 'h23' });

export async function operationsPage(session, signal, showDialog, closeDialog) {
    const context = { session, signal };
    const content = node('div', { class: 'data-list' });
    const error = node('p', { class: 'form-error', role: 'alert' });
    const picker = node('select', { 'aria-label': '工作台模块' },
        ...Object.entries(tabs).map(([name, title]) => option(name, title)));
    let generation = 0;
    picker.addEventListener('change', () => { void load(); });
    await load();
    return node('div', { class: 'page-section' }, heading('运营工作台', null, picker),
        node('div', { class: 'actions' }, link('交易管理', '#transactions'),
            link('客服工作台', '#support-admin'), link('知识库管理', '#knowledge')), error, content);

    async function load() {
        const turn = ++generation;
        error.textContent = '';
        content.replaceChildren(node('p', { role: 'status' }, '正在加载…'));
        try {
            const view = await ({ dashboard, routes, orders, users, qualifications, audit })[picker.value]();
            if (turn === generation) content.replaceChildren(view);
        } catch (problem) {
            if (turn === generation && !signal.aborted) {
                content.replaceChildren();
                error.textContent = problem.message;
            }
        }
    }

    async function dashboard() {
        const data = await request(prefix + '/dashboard', context);
        const cards = [
            ['新增用户', data.newUsers], ['新增订单', data.orders], ['交易账本成交额', price(data.paidMinor / 100)],
            ['已到账退款额', price(data.refundedMinor / 100)],
            ['退款金额占比', data.refundPercent == null ? '无成交基数' : data.refundPercent + '%'],
            ['待审核退款', data.pendingRefunds], ['待处理客服工单', data.openTickets], ['未来已发布场次', data.futureSessions]
        ];
        return node('section', { class: 'data-list' },
            node('p', {}, data.fromUtc.replace('T', ' ') + ' 至 ' + data.untilUtc.replace('T', ' ') + ' UTC'),
            node('div', { class: 'ops-cards' }, ...cards.map(([label, count]) =>
                node('article', { class: 'data-row' }, node('div', { class: 'row-main' },
                    node('h3', {}, label), node('strong', {}, String(count)))))),
            node('p', {}, '退款额以退款到账时间统计，占比为本期退款额除以本期账本成交额。待处理与未来场次使用当前快照。'),
            node('h3', {}, '热门路线'),
            ...data.popularRoutes.map(route => row(route.title, String(route.bookings) + ' 笔有效预约')),
            data.popularRoutes.length === 0 && node('p', {}, '此期间暂无有效预约。'));
    }

    async function routes() {
        return node('section', { class: 'data-list' },
            button('新建路线', () => routeEditor(), 'primary'),
            await collection(prefix + '/routes', route => row(route.title,
                (route.status === 1 ? '已发布' : '已下架') + ' · ' + price(route.price),
                button('编辑路线', () => routeEditor(route)), button('管理场次', () => { void showSessions(route); }))));
    }

    function routeEditor(route) {
        showDialog(route ? '编辑路线' : '新建路线', form([
            field('路线标题', input('title', { value: route?.title, maxlength: 100, required: true })),
            numeric('路线参考价（元）', 'price', route?.price ?? 0, '0.01'),
            numeric('历史路线容量', 'totalStock', route?.totalStock ?? 0),
            field('发布状态', node('select', { name: 'status' }, option(0, '下架', route?.status !== 1),
                option(1, '发布', route?.status === 1)))
        ], '保存路线', async data => {
            await request('route' + (route ? '/' + route.id : ''), { ...context, method: route ? 'PUT' : 'POST',
                body: { title: data.title, price: Number(data.price), totalStock: Number(data.totalStock),
                    status: Number(data.status) } });
            closeDialog();
            await load();
        }));
    }

    async function showSessions(route) {
        try {
            const list = await collection('admin/routes/' + route.id + '/sessions', item => row(
                zone.format(new Date(item.startsAt)) + ' · ' + price(item.price),
                (sessionStates[item.status] ?? item.status) + ' · 可用 ' + item.availableStock + ' / ' + item.totalStock,
                button('编辑场次', () => sessionEditor(route, item)),
                item.status === 0 && button('发布场次', () => { void sessionAction(route, item, 'publish'); }),
                item.status === 1 && button('停止售卖', () => confirmSession(route, item, 'stop-sales', '停止售卖')),
                [0, 1, 2].includes(item.status) && button('取消场次', () => confirmSession(route, item, 'cancel', '取消场次')),
                button('预约名单', async () => {
                    try { showDialog('场次预约名单', await orders(item.sessionId)); }
                    catch (problem) { error.textContent = problem.message; }
                })), 'sessionId');
            showDialog('管理场次 · ' + route.title,
                button('新建场次', () => sessionEditor(route), 'primary'), list);
        } catch (problem) {
            error.textContent = problem.message;
        }
    }

    function sessionEditor(route, item) {
        const date = (name, label) => field(label, input(name, { type: 'datetime-local', required: true,
            value: item?.[name] ? zone.format(new Date(item[name])).replace(' ', 'T') : undefined }));
        showDialog(item ? '编辑场次' : '新建场次', form([
            date('startsAt', '开始时间（北京时间）'), date('endsAt', '结束时间（北京时间）'),
            date('bookingDeadlineAt', '预约截止（北京时间）'),
            numeric('场次价格（元）', 'price', item?.price ?? route.price, '0.01'),
            numeric('场次容量', 'totalStock', item?.totalStock ?? 1)
        ], '保存场次', async data => {
            const datetime = name => data[name] + ':00+08:00';
            await request(item ? 'admin/sessions/' + item.sessionId : 'admin/routes/' + route.id + '/sessions', {
                ...context, method: item ? 'PATCH' : 'POST',
                body: { startsAt: datetime('startsAt'), endsAt: datetime('endsAt'),
                    bookingDeadlineAt: datetime('bookingDeadlineAt'), price: Number(data.price), totalStock: Number(data.totalStock) }
            });
            await showSessions(route);
        }));
    }

    function confirmSession(route, item, action, label) {
        showDialog(label, form([], '确认' + label, async () => {
            await request('admin/sessions/' + item.sessionId + '/' + action, { ...context, method: 'POST' });
            await showSessions(route);
        }));
    }

    async function sessionAction(route, item, action) {
        try {
            await request('admin/sessions/' + item.sessionId + '/' + action, { ...context, method: 'POST' });
            await showSessions(route);
        } catch (problem) {
            showDialog('场次操作失败', node('p', { role: 'alert' }, problem.message),
                button('返回场次', () => { void showSessions(route); }));
        }
    }

    async function orders(sessionId) {
        const query = sessionId ? '?session=' + encodeURIComponent(sessionId) : '';
        return node('section', { class: 'data-list' }, button('核验签到凭证', () => showDialog('核验签到凭证',
            form([field('签到码', input('code', { required: true, maxlength: 85 }))], '确认核销', async data => {
                const id = await request(prefix + '/check-in', { ...context, method: 'POST', body: { code: data.code.trim() } });
                await load();
                showDialog('已完成核销', node('p', {}, '订单 #' + id));
            })), 'primary'),
            await collection(prefix + '/orders' + query, order => row(order.routeTitle || '历史订单',
                '#' + order.id + ' · ' + orderStates[order.status] + ' · 用户 #' + order.userId + ' · 宠物 #' + order.petId)));
    }

    async function users() {
        const results = node('div', { class: 'data-list' });
        const search = form([field('用户名', input('search', { maxlength: 50 }))], '查询用户',
            async data => results.replaceChildren(await userList(data.search)));
        results.append(await userList(''));
        return node('section', { class: 'data-list' }, search, results);
    }

    function userList(search) {
        return collection(prefix + '/users?search=' + encodeURIComponent(search), user => row(user.username,
            '#' + user.id + ' · ' + (user.role === 1 ? '管理员' : '普通用户') + ' · ' + (user.status ? '启用' : '停用'),
            button('查看宠物', async () => {
                try {
                    showDialog('宠物档案 · ' + user.username, await collection(prefix + '/pets?owner=' + user.id,
                        pet => row(pet.name, pet.breed + ' · ' + pet.age + ' 个月 · ' + (pet.vaccineStatus ? '资质有效' : '待审核'))));
                } catch (problem) { error.textContent = problem.message; }
            }),
            button('调整权限', () => showDialog('调整账号 · ' + user.username, form([
                field('账号状态', node('select', { name: 'enabled' },
                    option('true', '启用', Boolean(user.status)), option('false', '停用', !user.status))),
                field('角色', node('select', { name: 'role' },
                    option('0', '普通用户', user.role === 0), option('1', '管理员', user.role === 1)))
            ], '保存权限', async data => {
                await request(prefix + '/users/' + user.id, { ...context, method: 'POST',
                    body: { enabled: data.enabled === 'true', role: Number(data.role) } });
                closeDialog();
                await load();
            })))));
    }

    function qualifications() {
        return collection(prefix + '/qualifications', record => row(record.petName,
            record.evidence, record.fileId && button('下载资质附件', () => {
                void downloadProof(session, signal, record.fileId).catch(problem => { error.textContent = problem.message; });
            }),
            button('审核资质', () => showDialog('审核资质 · ' + record.petName, form([
                field('审核结果', node('select', { name: 'approve' }, option('true', '通过'), option('false', '驳回'))),
                field('审核说明', input('note', { maxlength: 300, required: true }))
            ], '提交审核', async data => {
                await request(prefix + '/qualifications/' + record.petId + '/review', { ...context, method: 'POST',
                    body: { revision: record.revision, approve: data.approve === 'true', note: data.note } });
                closeDialog();
                await load();
            })))), 'petId');
    }

    function audit() {
        return collection(prefix + '/audit', entry => row(entry.action,
            '对象 #' + entry.targetId + ' · 操作人 #' + entry.operatorId + ' · ' + entry.createdAtUtc.replace('T', ' ') + ' UTC'));
    }

    async function collection(path, render, key = 'id') {
        const there = node('div', { class: 'data-list' });
        const problem = node('p', { class: 'form-error', role: 'alert' });
        let cursor;
        const more = button('加载更多', async () => {
            more.disabled = true;
            try { await fetchRows(); }
            catch (failure) { problem.textContent = failure.message; }
            finally { more.disabled = false; }
        });
        async function fetchRows() {
            const query = cursor ? (path.includes('?') ? '&' : '?') + 'before=' + encodeURIComponent(cursor) : '';
            const rows = await request(path + query, context);
            if (rows.length === 0 && !cursor) there.append(empty('暂无记录', '当前条件下没有记录。'));
            there.append(...rows.map(render));
            more.hidden = rows.length === 0;
            if (rows.length) cursor = rows.at(-1)[key];
        }
        await fetchRows();
        return node('div', { class: 'data-list' }, there, problem, more);
    }
}

function row(title, detail, ...actions) {
    return node('article', { class: 'data-row' }, node('div', { class: 'row-main' },
        node('h3', {}, title), node('p', {}, detail)), node('div', { class: 'actions' }, ...actions));
}

function numeric(label, name, value, step = '1') {
    return field(label, input(name, { type: 'number', min: 0, step, value, required: true }));
}
