import { currentSession, request, saveSession } from './api.js';
import { button, empty, field, form, heading, input, link, node, option, price } from './ui.js';
import { orderTradeActions, paymentDeadline } from './trade.js';
import { showTradeAdmin } from './trade-admin.js';
import { assistantPage } from './assistant.js';
import { knowledgeAdminPage } from './knowledge-admin.js';
import { citationItem } from './knowledge-view.js';
import { supportPage, supportAdminPage } from './support.js';
import { operationsPage } from './operations.js';
import { favoritesPage, profilePage, noticesPage, qualificationDialog, memberOrderActions, routeReviews } from './member.js';

const page = document.querySelector('#page');
const hero = document.querySelector('#hero');
const account = document.querySelector('#account');
const dialog = document.querySelector('#dialog');
const dialogTitle = document.querySelector('#dialog-title');
const dialogBody = document.querySelector('#dialog-body');
const notice = document.querySelector('#notice');
const transactionNav = document.querySelector('[data-screen="transactions"]');
const knowledgeNav = document.querySelector('[data-screen="knowledge"]');
const supportAdminNav = document.querySelector('[data-screen="support-admin"]');
const operationsNav = document.querySelector('[data-screen="operations"]');
const screens = { routes: showRoutes, pets: showPets, orders: showOrders, assistant: showAssistant,
    transactions: showTradeAdmin, knowledge: showKnowledgeAdmin, support: showSupport, 'support-admin': showSupportAdmin, operations: showOperations,
    favorites: showFavorites, profile: showProfile, notices: showNotices };
const titles = { routes: '探索路线', pets: '我的宠物', orders: '我的订单', assistant: 'AI 出行助手',
    transactions: '交易管理', knowledge: '知识库管理', support: '帮助与客服', 'support-admin': '客服工作台', operations: '运营工作台',
    favorites: '我的收藏', profile: '个人中心', notices: '消息中心' };
const defaultTradeCapabilities = { demoPaymentsEnabled: false, transactionAdmin: false };
const orderLabels = ['待支付', '已支付', '已取消', '已完成'];
const art = ['woods', 'hills', 'lake'];
const travelTimeZone = 'Asia/Shanghai';
const travelDateFormatter = new Intl.DateTimeFormat('zh-CN', {
    timeZone: travelTimeZone, year: 'numeric', month: '2-digit', day: '2-digit'
});
const travelTimeFormatter = new Intl.DateTimeFormat('zh-CN', {
    timeZone: travelTimeZone, month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23'
});
const fallbackReasons = {
    NOT_CONFIGURED: '模型尚未配置', TIMEOUT: '模型响应超时', UNAVAILABLE: '模型暂不可用',
    INVALID_RESPONSE: '模型响应无法验证'
};
let pendingView;
let noticeTimer;
let selectedScreen;

function notify(message) {
    clearTimeout(noticeTimer);
    notice.hidden = false;
    notice.textContent = message;
    noticeTimer = setTimeout(() => { notice.hidden = true; }, 6000);
}

function showDialog(title, ...content) {
    dialogTitle.textContent = title;
    dialogBody.replaceChildren(...content);
    if (!dialog.open) dialog.showModal();
}

function go(screen) {
    if (location.hash === '#' + screen) refresh();
    else location.hash = screen;
}

document.querySelector('#close-dialog').addEventListener('click', () => dialog.close());
dialog.addEventListener('close', () => {
    if (!dialog.open) dialogBody.replaceChildren();
});
document.querySelector('#explore-button').addEventListener('click', () => {
    page.scrollIntoView({ behavior: 'smooth' });
    page.querySelector('input, button')?.focus({ preventScroll: true });
});

function drawAccount(session) {
    account.replaceChildren(...(session ? [
        link(session.username, '#profile', 'plain'),
        button('退出', () => {
            saveSession(null);
            if (dialog.open) dialog.close();
            refresh();
            notify('已退出登录。');
        })
    ] : [button('登录 / 注册', () => showAuth())]));
}

function showAuth(register = false) {
    const title = register ? '注册 PetTravel' : '登录 PetTravel';
    const username = input('username', { required: true, minlength: 3, maxlength: 50, autocomplete: 'username' });
    const password = input('password', {
        type: 'password', required: true, minlength: register ? 8 : undefined, maxlength: 100,
        autocomplete: register ? 'new-password' : 'current-password'
    });
    const authForm = form([field('用户名', username), field('密码', password)], register ? '注册并登录' : '登录',
        async data => {
            const credentials = { username: data.username.trim(), password: data.password };
            if (credentials.username.length < 3) throw new Error('用户名至少需要 3 个字符。');
            if (register) await request('user/register', { method: 'POST', body: credentials });
            const token = await request('user/login', { method: 'POST', body: credentials });
            saveSession({ username: credentials.username, token });
            dialog.close();
            refresh();
            notify(register ? '注册成功，已登录。' : '登录成功。');
        });
    showDialog(title, authForm, node('div', { class: 'dialog-switch' },
        register ? '已有账号？' : '首次使用？', button(register ? '返回登录' : '创建账号', () => showAuth(!register), 'plain')));
    username.focus();
}

function signInPrompt(description) {
    return empty('登录后继续', description, button('登录 / 注册', () => showAuth(), 'primary'));
}

async function refresh() {
    const screen = Object.hasOwn(screens, location.hash.slice(1)) ? location.hash.slice(1) : 'routes';
    if (pendingView) pendingView.abort();
    const view = new AbortController();
    pendingView = view;
    const session = currentSession();
    if (selectedScreen && selectedScreen !== screen) window.scrollTo(0, 0);
    selectedScreen = screen;
    document.title = titles[screen] + ' · PetTravel';
    hero.hidden = screen !== 'routes';
    document.querySelectorAll('nav a').forEach(anchor => {
        if (anchor.dataset.screen === screen) anchor.setAttribute('aria-current', 'page');
        else anchor.removeAttribute('aria-current');
    });
    drawAccount(session);
    if (!session) {
        transactionNav.hidden = true;
        knowledgeNav.hidden = true;
        supportAdminNav.hidden = true;
        operationsNav.hidden = true;
    }
    page.setAttribute('aria-busy', 'true');
    page.replaceChildren(node('p', { class: 'loading', role: 'status' }, '正在加载…'));
    try {
        const capabilities = session
            ? await request('orders/capabilities', { session, signal: view.signal }).catch(() => defaultTradeCapabilities)
            : defaultTradeCapabilities;
        if (view.signal.aborted) return;
        transactionNav.hidden = !capabilities.transactionAdmin;
        knowledgeNav.hidden = !capabilities.transactionAdmin;
        supportAdminNav.hidden = !capabilities.transactionAdmin;
        operationsNav.hidden = !capabilities.transactionAdmin;
        const content = screen === 'transactions' && !capabilities.transactionAdmin
            ? node('div', { class: 'page-section' }, heading('交易管理'), session
                ? empty('无法访问交易管理', '请使用具备交易管理权限的账号。')
                : signInPrompt('登录后查看交易管理权限。'))
            : await screens[screen](session, view.signal, capabilities);
        if (!view.signal.aborted) page.replaceChildren(content);
    } catch (error) {
        if (!view.signal.aborted) {
            page.replaceChildren(heading(titles[screen]),
                empty('加载失败', error.message, button('重试', refresh, 'primary')));
        }
    } finally {
        if (!view.signal.aborted) page.removeAttribute('aria-busy');
    }
}

function routeCard(route, index, session, recommend = false) {
    const hasSession = Boolean(route.sessionId && route.startsAt && route.endsAt);
    return node('article', { class: 'route-card' + (recommend ? ' compact' : '') },
        !recommend && node('div', { class: 'route-photo ' + art[index % art.length], title: '路线示意图', 'aria-hidden': 'true' }),
        node('div', { class: 'route-summary' }, node('h3', {}, route.title),
            hasSession && node('p', { class: 'info' },
                travelPeriod(route.startsAt, route.endsAt) + ' · 剩余 ' + route.availableStock),
            node('div', { class: 'route-actions' }, node('strong', { class: 'price' }, price(route.price)),
                button(hasSession ? '查看场次' : '查看路线', () => showBooking(route, session))),
            !recommend && node('div', { class: 'actions' },
                button('收藏路线', async () => {
                    try {
                        await request('favorites/' + (route.id ?? route.routeId), { method: 'POST', session });
                        notify('已收藏，可在「我的收藏」查看。');
                    } catch (error) { notify(error.message); }
                }, 'plain'),
                button('查看评价', () => { void routeReviews(route, session, memberActions()); }, 'plain'))));
}

async function showRoutes(session, signal) {
    if (!session) return node('div', { class: 'page-section' }, heading('探索路线', null, null, 'h2'),
        node('div', { class: 'guest-panel' },
            node('div', { class: 'guest-photo woods', 'aria-hidden': 'true' }),
            signInPrompt('登录后查看当前开放的路线和价格，并为你的宠物预约。')));
    const routes = (await request('route/hot', { session, signal })).map((route, index) => ({ route, index }));
    const search = input('search', { type: 'search', placeholder: '搜索路线名称', 'aria-label': '搜索路线名称' });
    const cards = node('div', { class: 'route-grid' });
    const result = node('div', {}, cards);
    const searchControl = node('label', { class: 'search' }, node('span', { 'aria-hidden': 'true' }), search);
    const loadMore = button('显示更多路线', () => { visible += 9; applySearch(); });
    let visible = 9;
    function applySearch() {
        const keyword = search.value.trim().toLocaleLowerCase();
        const matching = routes.filter(({ route }) => route.title.toLocaleLowerCase().includes(keyword));
        cards.replaceChildren(...matching.slice(0, visible).map(({ route, index }) => routeCard(route, index, session)));
        if (matching.length === 0) result.replaceChildren(empty(
            keyword ? '没有匹配的路线' : '暂无开放路线',
            keyword ? '换一个名称关键词试试。' : '有路线开放后会显示在这里。'));
        else result.replaceChildren(cards);
        loadMore.hidden = matching.length <= visible;
    }
    search.addEventListener('input', () => { visible = 9; applySearch(); });
    applySearch();
    return node('div', { class: 'page-section' }, heading('探索路线', null, searchControl, 'h2'), result,
        node('div', { class: 'more' }, loadMore));
}

function petPicker(pets) {
    return node('select', { name: 'petId', required: true },
        option('', '请选择'), ...pets.map(pet => option(String(pet.id), pet.name)));
}

function travelDate(value) {
    if (value == null) return '';
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return '';
    const { year, month, day } = Object.fromEntries(
        travelDateFormatter.formatToParts(date).map(part => [part.type, part.value]));
    return [year, month, day].join('-');
}

function travelPeriod(startsAt, endsAt) {
    return travelTimeFormatter.format(new Date(startsAt)) + ' 至 ' + travelTimeFormatter.format(new Date(endsAt));
}

function sessionLabel(slot) {
    return travelPeriod(slot.startsAt, slot.endsAt) + ' · ' + price(slot.price) + ' · 剩余 ' + slot.availableStock;
}

function showBooking(route, session) {
    const routeId = encodeURIComponent(route.id ?? route.routeId);
    const date = input('travelDate', { type: 'date', min: travelDate(Date.now()), value: travelDate(route.startsAt) });
    const dateField = field('出行日期（北京时间）', date);
    const availability = node('div', { class: 'form-stack', 'aria-live': 'polite' });
    const booking = node('div', { class: 'form-stack' }, availability);
    let activeSearch;
    let eligiblePets;
    let preferredSessionId = route.sessionId;

    async function submitBooking(petId, sessionId) {
        date.disabled = true;
        try {
            const endpoint = sessionId ? 'sessions/' + encodeURIComponent(sessionId) + '/book' : 'route/book/' + routeId;
            await request(endpoint, { method: 'POST', body: { petId }, session });
            if (!booking.isConnected) return;
            dialog.close();
            go('orders');
            notify('预约已提交，可在我的订单查看。');
        } finally {
            date.disabled = false;
        }
    }

    function renderSessionForm(slots) {
        if (!slots.length) {
            availability.replaceChildren(empty('没有可预约的场次', '请尝试选择其他日期。'));
            return;
        }
        const slotById = new Map(slots.map(slot => [slot.sessionId, slot]));
        const picker = node('select', { name: 'sessionId', required: true, 'aria-label': '出行场次' }, option('', '请选择'),
            ...slots.map(slot => option(slot.sessionId, sessionLabel(slot), slot.sessionId === preferredSessionId)));
        const detail = node('p', { class: 'info', hidden: true });
        function updateDetail() {
            const selected = slotById.get(picker.value);
            detail.hidden = !selected;
            detail.textContent = selected ? sessionLabel(selected) : '';
        }
        picker.addEventListener('change', updateDetail);
        updateDetail();
        availability.replaceChildren(form([
            field('出行场次', picker), detail, field('出游宠物', petPicker(eligiblePets))
        ], '确认预约', ({ petId, sessionId }) => submitBooking(petId, sessionId)));
    }

    async function refreshAvailability() {
        // 日期变化或弹窗关闭后，旧请求不能覆盖当前场次，也不能保留旧场次的提交按钮。
        activeSearch?.abort();
        if (!date.validity.valid) {
            availability.replaceChildren(node('p', { class: 'form-error', role: 'alert' }, '请选择今天或之后的日期。'));
            return;
        }
        const search = new AbortController();
        activeSearch = search;
        availability.replaceChildren(node('p', { role: 'status' }, '正在查询可预约场次…'));
        const query = date.value ? '?date=' + encodeURIComponent(date.value) : '';
        try {
            const result = await request('route/' + routeId + '/sessions' + query, { session, signal: search.signal });
            if (search.signal.aborted || !dialog.open || !booking.isConnected) return;
            if (result.bookingEnabled) {
                if (!dateField.isConnected) booking.prepend(dateField);
            } else {
                dateField.remove();
                if (!result.legacyBookingEnabled) {
                    availability.replaceChildren(empty('预约暂停', '请稍后查看开放情况。'));
                    return;
                }
            }
            if (!eligiblePets) {
                const pets = await request('pets', { session, signal: search.signal });
                if (search.signal.aborted || !dialog.open || !booking.isConnected) return;
                eligiblePets = pets.filter(pet => pet.vaccineStatus === 1);
            }
            if (!eligiblePets.length) {
                availability.replaceChildren(empty('需要符合预约条件的宠物',
                    '请在宠物档案中添加宠物并如实填写疫苗状态。',
                    button('前往我的宠物', () => { dialog.close(); go('pets'); }, 'primary')));
            } else if (result.bookingEnabled) {
                renderSessionForm(result.sessions);
            } else {
                const info = node('div', { class: 'booking-info' }, node('strong', { class: 'price' }, price(route.price)),
                    node('p', {}, '选好出游宠物后即可预约。名额以提交时的结果为准。'));
                availability.replaceChildren(info, form([field('出游宠物', petPicker(eligiblePets))],
                    '确认预约', ({ petId }) => submitBooking(petId)));
            }
        } catch (error) {
            if (search.signal.aborted || !dialog.open || !booking.isConnected) return;
            availability.replaceChildren(empty('无法加载预约信息', error.message, button('重试', refreshAvailability)));
        }
    }

    date.addEventListener('change', () => {
        preferredSessionId = null;
        refreshAvailability();
    });
    dialog.addEventListener('close', () => activeSearch?.abort(), { once: true });
    showDialog(route.title, booking);
    refreshAvailability();
}

async function showPets(session, signal) {
    if (!session) return node('div', { class: 'page-section' }, heading('我的宠物'),
        signInPrompt('登录后创建和管理自己的宠物档案。'));
    const [pets, accountProfile] = await Promise.all([
        request('pets', { session, signal }), request('member/profile', { session, signal })
    ]);
    const items = pets.map(pet => node('article', { class: 'data-row' },
        node('div', { class: 'pet-avatar', 'aria-hidden': 'true' }, Array.from(pet.name)[0] || '宠'),
        node('div', { class: 'row-main' }, node('h3', {}, pet.name),
            node('p', {}, pet.breed + ' · ' + pet.age + ' 个月'),
            pet.characterTags && node('p', { class: 'pet-tags' }, pet.characterTags)),
        node('span', { class: 'state ' + (pet.vaccineStatus === 1 ? 'positive' : '') },
            pet.vaccineStatus === 1 ? '资质有效' : '资质待完善'),
        node('div', { class: 'actions' }, button('编辑', () => showPetForm(session, pet, accountProfile.reviewRequired)),
            button('疫苗资质', () => { void qualificationDialog(session, signal, pet, memberActions()); }),
            button('删除', () => confirmPetDelete(session, pet), 'plain danger'))));
    const add = () => showPetForm(session, undefined, accountProfile.reviewRequired);
    return node('div', { class: 'page-section' }, heading('我的宠物', '预约前请如实填写宠物档案。',
        button('添加宠物', add, 'primary')),
        items.length ? node('div', { class: 'data-list' }, ...items)
            : empty('还没有宠物档案', '添加宠物后即可为它预约路线。', button('添加第一只宠物', add, 'primary')));
}

function showPetForm(session, pet, reviewRequired) {
    const fields = [
        node('div', { class: 'field-pair' },
            field('昵称', input('name', { value: pet?.name, required: true, maxlength: 50 })),
            field('品种', input('breed', { value: pet?.breed, required: true, maxlength: 50 }))),
        node('div', { class: 'field-pair' },
            field('年龄（月）', input('age', { type: 'number', min: 0, max: 600, step: 1, required: true, value: pet?.age })),
            reviewRequired ? node('p', {}, '保存档案后提交疫苗资质审核。')
                : field('疫苗状态', node('select', { name: 'vaccineStatus' },
                    option('0', '未完成', pet?.vaccineStatus !== 1), option('1', '已完成', pet?.vaccineStatus === 1)))),
        field('性格与备注（选填）', node('textarea', { name: 'characterTags', maxlength: 1000, rows: 3 },
            pet?.characterTags ?? ''))
    ];
    showDialog(pet ? '编辑宠物档案' : '添加宠物', form(fields, '保存档案', async data => {
        const body = {
            name: data.name.trim(), breed: data.breed.trim(), age: Number(data.age),
            vaccineStatus: reviewRequired ? 0 : Number(data.vaccineStatus), characterTags: data.characterTags.trim(),
            avatarUrl: pet?.avatarUrl ?? null
        };
        if (!body.name || !body.breed) throw new Error('昵称和品种都不能为空。');
        await request(pet ? 'pets/' + encodeURIComponent(pet.id) : 'pets',
            { method: pet ? 'PUT' : 'POST', body, session });
        dialog.close();
        refresh();
        notify('宠物档案已保存。');
    }));
}

function confirmPetDelete(session, pet) {
    showDialog('删除宠物档案', node('p', {}, '确认删除「' + pet.name + '」的档案？'),
        form([], '确认删除', async () => {
            await request('pets/' + encodeURIComponent(pet.id), { method: 'DELETE', session });
            dialog.close();
            refresh();
            notify('宠物档案已删除。');
        }));
}

async function showOrders(session, signal, capabilities) {
    if (!session) return node('div', { class: 'page-section' }, heading('我的订单'),
        signInPrompt('登录后查看与管理自己的预约订单。'));
    const [firstPage, pets, routes] = await Promise.all([
        request('order/mine', { session, signal }),
        request('pets', { session, signal }),
        request('route/hot', { session, signal })
    ]);
    const petNames = new Map(pets.map(pet => [String(pet.id), pet.name]));
    const routeNames = new Map(routes.map(route => [String(route.id), route.title]));
    const list = node('div', { class: 'data-list' });
    const message = node('p', { class: 'form-error', role: 'alert', hidden: true });
    let cursor;
    const loadMore = button('加载更早订单', async () => {
        loadMore.disabled = true;
        message.hidden = true;
        try {
            addOrders(await request('order/mine?before=' + encodeURIComponent(cursor), { session, signal }));
        } catch (error) {
            if (error.name !== 'AbortError') {
                message.textContent = error.message;
                message.hidden = false;
            }
        } finally {
            loadMore.disabled = false;
        }
    });
    function addOrders(result) {
        cursor = result.nextBefore;
        loadMore.hidden = !cursor;
        for (const order of result.orders) {
            const pending = order.orderStatus === 0;
            const date = order.createTime?.replace('T', ' ').slice(0, 16);
            const period = order.sessionStartsAt && order.sessionEndsAt
                ? travelPeriod(order.sessionStartsAt, order.sessionEndsAt) : null;
            const amount = order.orderAmount == null ? null : (order.currency === 'CNY' ? price(order.orderAmount)
                : [order.orderAmount, order.currency].filter(Boolean).join(' '));
            list.append(node('article', { class: 'data-row' },
                node('div', { class: 'row-main' }, node('h3', {}, order.routeTitleSnapshot
                    || routeNames.get(order.routeId) || '路线 #' + order.routeId),
                    node('p', {}, '订单 #' + order.id),
                    node('p', {}, [petNames.get(order.petId) || '宠物 #' + order.petId, date].filter(Boolean).join(' · ')),
                    period && node('p', {}, '出行场次（北京时间） ' + period),
                    amount && node('p', {}, '成交金额 ' + amount), paymentDeadline(order)),
                node('span', { class: 'state ' + (pending ? 'pending' : order.orderStatus === 2 ? '' : 'positive') },
                    order.paymentPolicy === 'FREE' && order.orderStatus === 1 ? '已确认'
                        : orderLabels[order.orderStatus] || '未知状态'),
                node('div', { class: 'form-stack' },
                    orderTradeActions(order, session, capabilities, { showDialog, dialog, refresh, notify }),
                    memberOrderActions(order, session, signal, memberActions()))));
        }
    }
    addOrders(firstPage);
    return node('div', { class: 'page-section' }, heading('我的订单', '查看预约、支付和退款状态。',
        button('刷新订单', refresh, 'plain')),
        firstPage.orders.length ? list : empty('还没有预约', '找到喜欢的路线后，可以在这里查看预约。', link('探索路线', '#routes', 'primary')),
        message, node('div', { class: 'more' }, loadMore));
}

function memberActions() {
    return { showDialog, closeDialog: () => dialog.close(), refresh, notify };
}

function showFavorites(session, signal) {
    return session ? favoritesPage(session, signal, routeCard) : signInPrompt('登录后查看收藏。');
}

function showProfile(session, signal) {
    return session ? profilePage(session, signal, memberActions()) : signInPrompt('登录后管理个人资料。');
}

function showNotices(session, signal) {
    return session ? noticesPage(session, signal) : signInPrompt('登录后查看出行提醒。');
}

async function showOperations(session, signal, capabilities) {
    return session && capabilities.transactionAdmin ? operationsPage(session, signal, showDialog, () => dialog.close())
        : node('div', { class: 'page-section' }, heading('运营工作台'), empty('需要管理员权限', '请使用管理员账号。'));
}

async function showSupport(session, signal) {
    return session ? supportPage(session, signal, showDialog, () => dialog.close())
        : node('div', { class: 'page-section' }, heading('帮助与客服'), signInPrompt('登录后提交和查看工单。'));
}

async function showSupportAdmin(session, signal, capabilities) {
    return session && capabilities.transactionAdmin ? supportAdminPage(session, signal, showDialog, () => dialog.close())
        : node('div', { class: 'page-section' }, heading('客服工作台'), empty('需要管理员权限', '请使用具备客服权限的账号。'));
}

async function showAssistant(session, signal) {
    if (!session) return node('div', { class: 'page-section' }, heading('AI 出行助手'),
        signInPrompt('登录后创建对话、查询路线和出行知识。'));
    const conversation = await assistantPage(session, signal, { routeCard, showDialog, closeDialog: () => dialog.close() });
    const quick = node('details', { class: 'assistant-quick' }, node('summary', {}, '单次推荐与问答'));
    quick.addEventListener('toggle', async () => {
        if (!quick.open || quick.children.length > 1) return;
        const loading = node('p', { role: 'status' }, '正在加载…');
        quick.append(loading);
        try {
            loading.replaceWith(await showSingleRequest(session, signal));
        } catch (error) {
            if (!signal.aborted) {
                quick.open = false;
                loading.remove();
                notify(error.message);
            }
        }
    });
    return node('div', {}, conversation, quick);
}

async function showKnowledgeAdmin(session, signal, capabilities) {
    if (!session) return node('div', { class: 'page-section' }, heading('知识库管理'),
        signInPrompt('登录后验证知识库管理权限。'));
    if (!capabilities.transactionAdmin) return node('div', { class: 'page-section' }, heading('知识库管理'),
        empty('当前账号无法管理知识库', '请使用知识库管理员账号。'));
    return knowledgeAdminPage(session, signal, { showDialog, closeDialog: () => dialog.close() });
}

async function showSingleRequest(session, signal) {
    const pets = await request('pets', { session, signal });
    const recommendation = node('div', { class: 'ai-result', 'aria-live': 'polite' });
    const answer = node('div', { class: 'ai-result', 'aria-live': 'polite' });
    const recommendForm = pets.length ? form([
        node('div', { class: 'field-pair' }, field('出游宠物', petPicker(pets)),
            field('预算（元）', input('budget', { type: 'number', min: 0, max: 1000000, step: '0.01', required: true, placeholder: '请输入预算' }))),
        field('出行日期（北京时间，可选）', input('date', { type: 'date', min: travelDate(Date.now()) })),
        field('出行需求', node('textarea', { name: 'requirements', rows: 4, maxlength: 1000,
            required: true, placeholder: '例如：周末想找一条轻松的散步路线。' })),
        node('label', { class: 'check' }, input('tools', { type: 'checkbox' }), '允许模型查询宠物和路线信息')
    ], '获取路线推荐', async data => {
        recommendation.replaceChildren();
        const body = { petId: data.petId, budget: data.budget, requirements: data.requirements.trim() };
        if (data.date) body.date = data.date;
        const result = await request('ai/routes/recommend' + (data.tools ? '/tools' : ''), {
            method: 'POST', body, session, signal
        });
        const reason = fallbackReasons[result.fallbackReason] || '模型暂不可用';
        if (result.mode === 'RULE_FALLBACK') {
            recommendation.append(node('p', { class: 'info' }, reason + '，以下为规则推荐结果。'));
        }
        if (result.routes.length === 0) {
            recommendation.append(node('p', { class: 'info' }, '当前条件下没有符合要求的出行选项。'));
        }
        recommendation.append(...result.routes.map((route, index) => routeCard(route, index, session, true)));
    }) : empty('先添加宠物档案', '路线推荐需要从你的宠物档案中选择一只。', link('添加宠物', '#pets', 'primary'));
    const questionForm = form([
        field('你的问题', node('textarea', { name: 'question', rows: 4, maxlength: 500,
            required: true, placeholder: '例如：第一次带狗出门要准备什么？' }))
    ], '向知识库提问', async data => {
        answer.replaceChildren();
        const result = await request('ai/knowledge/ask', {
            method: 'POST', body: { question: data.question.trim() }, session, signal
        });
        const message = result.answer || (result.mode === 'INSUFFICIENT_KNOWLEDGE'
            ? '知识库里暂时没有足够的信息。'
            : '知识问答暂不可用，请稍后重试。');
        answer.append(node('p', { class: result.mode === 'ANSWERED' ? 'answer' : 'info' }, message));
        if (result.mode === 'ANSWERED' && result.sources.length) {
            const sources = result.sources.map(citation => citationItem(citation, { session, signal, showDialog }));
            answer.append(node('h3', {}, '引用来源'), node('ul', { class: 'sources' }, ...sources));
        }
    });
    return node('div', { class: 'page-section' }, node('div', { class: 'ai-grid' },
        node('section', { class: 'panel' }, node('h2', {}, '路线推荐'), recommendForm, recommendation),
        node('section', { class: 'panel' }, node('h2', {}, '知识问答'), questionForm, answer)));
}

window.addEventListener('hashchange', refresh);
window.addEventListener('sessionexpired', () => {
    if (dialog.open) dialog.close();
    refresh();
    notify('会话已失效，请重新登录。');
});
refresh();
