import { request, saveSession } from './api.js';
import { button, empty, field, form, heading, input, link, node, option } from './ui.js';

const states = { PENDING: '待审核', APPROVED: '已通过', REJECTED: '已驳回', INVALIDATED: '待重新提交' };

export async function favoritesPage(session, signal, routeCard) {
    const list = node('div', { class: 'data-list' });
    const status = node('p', { class: 'form-error', role: 'status' });
    await load();
    return node('section', { class: 'page-section' }, heading('我的收藏'), status, list);

    async function load() {
        const data = await request('favorites', { session, signal });
        list.replaceChildren(...data.map((route, index) => node('article', { class: 'data-row' },
            route.status === 1 ? routeCard(route, index, session, true) : node('div', { class: 'row-main' },
                node('h3', {}, route.title), node('p', {}, '路线已下架')),
            button('取消收藏', async () => {
                try {
                    await request('favorites/' + route.id, { method: 'DELETE', session, signal });
                    await load();
                } catch (error) { status.textContent = error.message; }
            }, 'plain'))), data.length === 0 && empty('还没有收藏', '在路线列表收藏感兴趣的行程。', link('探索路线', '#routes')));
    }
}

export async function profilePage(session, signal, actions) {
    const profile = await request('member/profile', { session, signal });
    const info = form([field('联系电话', input('phone', { type: 'tel', maxlength: 19, value: profile.phone || '',
        pattern: '[+]?[0-9]{7,18}', autocomplete: 'tel' }))], '保存资料', async data => {
        await request('member/profile', { method: 'PUT', body: { phone: data.phone.trim() || null }, session, signal });
        actions.notify('个人资料已保存。');
    });
    return node('section', { class: 'page-section' }, heading('个人中心', profile.username),
        node('div', { class: 'actions' }, link('我的消息', '#notices'), link('我的收藏', '#favorites'),
            button('修改密码', () => actions.showDialog('修改密码', form([
                field('当前密码', input('currentPassword', { type: 'password', autocomplete: 'current-password', required: true })),
                field('新密码', input('newPassword', { type: 'password', autocomplete: 'new-password', minlength: 8, maxlength: 72, required: true }))
            ], '保存新密码', async data => {
                await request('member/password', { method: 'POST', body: data, session, signal });
                saveSession(null);
                actions.closeDialog();
                actions.refresh();
                actions.notify('密码已更新，请重新登录。');
            })))), info);
}

export async function noticesPage(session, signal) {
    const list = node('div', { class: 'data-list' });
    const problem = node('p', { class: 'form-error', role: 'status' });
    await load();
    return node('section', { class: 'page-section' }, heading('消息中心', null, button('刷新消息', reload)),
        problem, list);

    function reload() { void load().catch(error => { problem.textContent = error.message; }); }

    async function load() {
        const data = await request('member/notices', { session, signal });
        list.replaceChildren(...data.map(record => node('article', { class: 'data-row' },
            node('div', { class: 'row-main' }, node('h3', {}, '出行提醒'), node('p', {}, record.message),
                node('p', {}, '预约单 #' + record.orderId)),
            record.readAtUtc ? node('span', { class: 'state' }, '已读')
                : button('标为已读', async () => {
                    try {
                        await request('member/notices/' + record.id + '/read', { method: 'POST', session, signal });
                        await load();
                    } catch (error) { problem.textContent = error.message; }
                }, 'plain'), link('查看我的订单', '#orders'))),
            data.length === 0 && empty('暂无消息', '近期已支付预约临近出发时，会在这里显示提醒。'));
    }
}

export async function qualificationDialog(session, signal, pet, actions) {
    try {
        const endpoint = 'pets/' + pet.id + '/qualification';
        const state = await request(endpoint, { session, signal });
        const current = state ? node('p', {}, states[state.state] || state.state, state.decision ? ' · ' + state.decision : '')
            : node('p', {}, '提交疫苗资质材料后，可在这里查看审核结果。');
        actions.showDialog('疫苗资质 · ' + pet.name, current,
            form([field('资质说明', input('note', { required: true, maxlength: 300 })),
                field('资质图片（JPEG 或 PNG，最多 3 MB）', input('file', { type: 'file', accept: 'image/jpeg,image/png' }))],
            '提交资质', async values => {
                let fileId;
                if (values.file?.size) {
                    const upload = new FormData();
                    upload.set('file', values.file);
                    fileId = await request('member/files', { method: 'POST', body: upload, session, signal });
                }
                await request(endpoint, { method: 'POST', body: { note: values.note, fileId }, session, signal });
                actions.closeDialog();
                actions.refresh();
                actions.notify('资质已提交，等待管理员审核。');
            }));
    } catch (error) { if (!signal.aborted) actions.notify(error.message); }
}

export async function downloadProof(session, signal, fileId) {
    const response = await fetch('/api/member/files/' + encodeURIComponent(fileId), {
        headers: { Authorization: 'Bearer ' + session.token }, cache: 'no-store', redirect: 'error', signal
    });
    if (!response.ok) throw new Error('附件不可用或当前账号没有访问权限。');
    const object = URL.createObjectURL(await response.blob());
    const anchor = node('a', { href: object,
        download: response.headers.get('content-type') === 'image/jpeg' ? 'qualification.jpg' : 'qualification.png' });
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
    setTimeout(() => URL.revokeObjectURL(object), 10000);
}

export function memberOrderActions(order, session, signal, actions) {
    return node('div', { class: 'actions' },
        order.orderStatus === 1 && order.sessionId && button('签到凭证', async () => {
            try {
                const pass = await request('member/orders/' + order.id + '/check-in', { session, signal });
                actions.showDialog('活动签到凭证',
                    node('p', {}, '请向现场工作人员出示凭证。'),
                    field('签到码', input('checkinCode', { value: pass.code, readonly: true })),
                    node('p', {}, '有效时段 UTC ' + pass.availableFromUtc.replace('T', ' ') + ' 至 '
                        + pass.expiresAtUtc.replace('T', ' ')));
            } catch (error) { actions.notify(error.message); }
        }),
        order.orderStatus === 3 && button('评价路线', () => actions.showDialog('评价本次出行', form([
            field('评分', node('select', { name: 'rating' }, ...[5, 4, 3, 2, 1].map(score => option(score, score + ' 星')))),
            field('出行感受', node('textarea', { name: 'comment', rows: 4, maxlength: 500, required: true }))
        ], '保存评价', async data => {
            await request('member/orders/' + order.id + '/review', { method: 'PUT', session, signal,
                body: { rating: Number(data.rating), comment: data.comment } });
            actions.closeDialog();
            actions.notify('评价已保存。');
        }))));
}

export async function routeReviews(route, session, actions) {
    try {
        const reviews = await request('member/routes/' + (route.id ?? route.routeId) + '/reviews', { session });
        actions.showDialog('路线评价 · ' + route.title, node('div', { class: 'data-list' },
            ...reviews.map(review => node('article', { class: 'data-row' }, node('div', { class: 'row-main' },
                node('h3', {}, review.rating + ' 星'), node('p', {}, review.comment)))),
            reviews.length === 0 && node('p', {}, '暂无已履约用户评价。')));
    } catch (error) { actions.notify(error.message); }
}
