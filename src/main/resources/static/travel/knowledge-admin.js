import { request } from './api.js';
import { retrievalScoreText } from './knowledge-view.js';
import { button, empty, field, form, heading, input, node, option } from './ui.js';

const scope = 'admin/knowledge';
const visibilityLabels = { PUBLIC: '登录用户', ADMIN: '仅管理员' };
const docState = { DRAFT: '草稿', PUBLISHED: '已发布', HIDDEN: '已下架' };
const indexState = { PENDING: '等待索引', RUNNING: '正在索引', READY: '索引就绪', FAILED: '索引失败', CANCELLED: '已取消' };
const failure = { FILE_PARSE: '无法提取有效文本', EMBEDDING: '向量生成失败', VECTOR_WRITE: '写入向量库失败',
    COMMIT: '保存索引结果失败', LEASE_EXPIRED: '多次执行超时', RECONCILE: '对账发现向量缺失' };

export async function knowledgeAdminPage(session, signal, { showDialog, closeDialog }) {
    const api = (path, options) => request(scope + '/' + path, { session, signal, ...options });
    let books = await api('books');
    let selected = books[0]?.id;
    let documents = [];
    let loading = false;
    let updateTimer;
    const side = node('aside', { class: 'kb-books', 'aria-label': '知识库列表' });
    const pane = node('section', { class: 'kb-documents', 'aria-label': '文档列表' });
    const status = node('p', { class: 'kb-status', role: 'status' });
    const searchResults = node('div', { class: 'kb-results', 'aria-live': 'polite' });
    const search = form([field('检索问题', input('question', { required: true, maxlength: 500,
        placeholder: '例如：带宠物出门需要准备哪些装备？' }))], '执行检索', async data => {
        searchResults.replaceChildren(node('p', {}, '正在检索…'));
        const result = await api('debug', { method: 'POST', body: { question: data.question.trim(), book: selected ?? null } });
        const info = '向量 ' + result.vectorMs + ' ms · 关键词 ' + result.keywordMs + ' ms · 总计 ' + result.elapsedMs + ' ms';
        searchResults.replaceChildren(node('p', { class: 'kb-meta' }, result.vectorUnavailable
            ? info + ' · 向量暂不可用，已使用关键词检索' : info),
        ...(result.hits.length ? result.hits.map(hit => node('article', { class: 'kb-evidence' },
            node('h3', {}, hit.citation.title + ' · v' + hit.citation.version),
            node('p', { class: 'kb-meta' }, hit.citation.source + ' · 分块 ' + hit.citation.ordinal),
            node('pre', { class: 'kb-excerpt' }, hit.citation.body),
            node('p', { class: 'kb-meta' }, retrievalScoreText(hit)
                + ' · 向量名次 ' + (hit.vectorRank ?? '—') + ' · 关键词名次 ' + (hit.keywordRank ?? '—'))))
            : [empty('无检索结果', '当前知识范围内没有匹配证据。')]));
    });
    signal.addEventListener('abort', () => clearTimeout(updateTimer), { once: true });

    function access(value = 'PUBLIC') {
        return node('select', { name: 'visibility' }, ...Object.entries(visibilityLabels)
            .map(([code, label]) => option(code, label, code === value)));
    }

    async function load(id = selected) {
        if (loading || signal.aborted) return;
        clearTimeout(updateTimer);
        loading = true;
        try {
            books = await api('books');
            selected = books.some(book => book.id === id) ? id : books[0]?.id;
            documents = selected ? await api('books/' + selected + '/documents') : [];
            if (signal.aborted) return;
            draw();
            if (documents.some(row => ['PENDING', 'RUNNING'].includes(row.index_state))) {
                updateTimer = setTimeout(() => void load(), 1800);
            }
        } catch (error) {
            if (!signal.aborted) status.textContent = error.message;
        } finally { loading = false; }
    }

    function bookForm(book) {
        const name = input('name', { required: true, maxlength: 100, value: book?.name ?? '' });
        showDialog(book ? '编辑知识库' : '新建知识库', form([field('知识库名称', name),
            field('可见范围', access(book?.visibility))], book ? '保存知识库' : '创建知识库', async data => {
            const id = await api(book ? 'books/' + book.id : 'books', { method: book ? 'PATCH' : 'POST',
                body: { name: data.name.trim(), visibility: data.visibility } });
            closeDialog();
            await load(book?.id ?? id);
        }));
    }

    function uploadForm(row) {
        const book = selected;
        showDialog(row ? '上传新版本' : '上传文档', form([
            !row && field('文档名称', input('title', { required: true, maxlength: 150 })),
            field('知识文件', input('file', { type: 'file', required: true, accept: '.txt,.md,.markdown,.docx,.pdf' })),
            field('资料来源', input('source', { required: true, maxlength: 160 })),
            field('来源链接（可选）', input('sourceUrl', { type: 'url', maxlength: 400 })),
            !row && field('可见范围', access())
        ].filter(Boolean), '上传并建索引', async values => {
            if (values.file.size < 1 || values.file.size > 1048576) throw new Error('请选择 1 MiB 以内的文件。');
            const body = new FormData();
            for (const [name, value] of Object.entries(values)) body.append(name, value);
            if (row) {
                body.append('document', row.id);
                body.append('title', row.name);
                body.append('visibility', row.visibility);
            }
            await api('books/' + book + '/documents', { method: 'POST', body });
            closeDialog();
            status.textContent = '文件已接收，索引任务已登记。';
            await load(book);
        }));
    }

    async function execute(callback) {
        try { await callback(); }
        catch (error) { if (!signal.aborted) status.textContent = error.message; }
    }

    function confirm(title, description, label, callback) {
        showDialog(title, node('p', {}, description), form([], label, async () => {
            await callback();
            closeDialog();
            await load();
        }));
    }

    async function preview(row, version) {
        const detail = await api('versions/' + version.id);
        showDialog('文档预览 · v' + detail.revision,
            node('div', { class: 'kb-evidence' }, node('p', {}, detail.name + ' · ' + detail.source),
                node('pre', { class: 'kb-excerpt' }, detail.body || '暂未生成可预览文本。'),
                node('h3', {}, '文本分块'),
                ...detail.chunks.map(chunk => node('details', { class: 'kb-chunk' },
                    node('summary', {}, '分块 ' + chunk.ordinal), node('pre', { class: 'kb-excerpt' }, chunk.body))),
                button('返回版本列表', () => execute(() => versions(row)), 'plain')));
    }

    async function versions(row) {
        const history = await api('documents/' + row.id + '/versions');
        showDialog('文档版本 · ' + row.name, node('div', { class: 'kb-versions' },
            ...history.map(version => node('article', { class: 'kb-version' },
                node('h3', {}, 'v' + version.revision + ' · ' + version.filename),
                node('p', {}, (indexState[version.index_state] ?? version.index_state)
                    + ' · ' + version.processed + '/' + version.total + ' · ' + (failure[version.error_code] ?? '')),
                node('div', { class: 'actions' },
                    button('预览', () => execute(() => preview(row, version)), 'plain'),
                    button('重新索引', () => confirm('重新索引', '当前发布内容在重建成功前继续可用。', '确认重建',
                        () => api('versions/' + version.id + '/reindex', { method: 'POST' })), 'plain'),
                    version.ready_generation && row.active_version !== version.id && button('发布 v' + version.revision,
                        () => confirm('发布文档版本', '索引就绪。发布后此版本将进入该知识库的检索范围。', '确认发布',
                            () => api('documents/' + row.id + '/publish/' + version.id, { method: 'POST' })), 'primary'))))));
    }

    function documentRow(row) {
        return node('article', { class: 'kb-document' },
            node('div', {}, node('h3', {}, row.name), node('p', { class: 'kb-meta' },
                (docState[row.state] ?? row.state) + ' · ' + (visibilityLabels[row.visibility] ?? row.visibility)
                + ' · ' + row.format + ' · ' + Math.ceil(row.byte_size / 1024) + ' KiB'),
            node('p', { class: 'kb-progress' }, 'v' + row.revision + ' · ' + (indexState[row.index_state] ?? row.index_state)
                + ' ' + row.processed + '/' + row.total + (row.error_code ? ' · ' + (failure[row.error_code] ?? '任务待处理') : ''))),
            node('div', { class: 'actions kb-actions' },
                button('版本与预览', () => execute(() => versions(row))),
                button('上传新版本', () => uploadForm(row), 'plain'),
                button('调整范围', () => showDialog('文档可见范围', form([field('可见范围', access(row.visibility))],
                    '保存范围', async data => {
                        await api('documents/' + row.id + '/visibility', { method: 'PATCH', body: data });
                        closeDialog();
                        await load();
                    })), 'plain'),
                row.state === 'PUBLISHED' && button('下架', () => confirm('下架文档', '下架后不再供搜索和历史引用查看。',
                    '确认下架', () => api('documents/' + row.id + '/hide', { method: 'POST' })), 'plain'),
                button('删除', () => confirm('删除文档', '所有版本会从检索中移除，并进入向量清理流程。', '确认删除',
                    () => api('documents/' + row.id, { method: 'DELETE' })), 'plain')));
    }

    function draw() {
        const book = books.find(row => row.id === selected);
        side.replaceChildren(node('h2', {}, '知识库'),
            ...books.map(row => node('button', { type: 'button', class: 'kb-book',
                'aria-current': row.id === selected ? 'true' : undefined, onClick: () => {
                    searchResults.replaceChildren();
                    void load(row.id);
                } }, row.name, node('small', {}, visibilityLabels[row.visibility]))));
        pane.replaceChildren(...(book ? [
            node('div', { class: 'kb-panel-heading' }, node('h2', {}, book.name),
                node('div', { class: 'actions' }, button('编辑知识库', () => bookForm(book), 'plain'),
                    button('上传文档', () => uploadForm(), 'primary'))),
            node('dl', { class: 'kb-stats' }, ...[
                ['文档', book.documents], ['已发布分块', book.chunks], ['失败任务', book.failures]
            ].map(([label, value]) => node('div', {}, node('dt', {}, label), node('dd', {}, String(value))))),
            ...(documents.length ? documents.map(documentRow) : [empty('暂无文档', '上传文档后可查看索引进度。')])
        ] : [empty('暂无知识库', '创建知识库后可上传和发布出行资料。')]));
    }

    await load();
    return node('div', { class: 'page-section kb-page' },
        heading('知识库管理', null, node('div', { class: 'actions' },
            button('操作审计', () => execute(async () => {
                const events = await api('audit');
                showDialog('操作审计', node('ol', {}, ...events.map(event => node('li', {},
                    event.action + ' · ' + event.actor_id + ' · ' + event.target_id + ' · ' + event.created_at))));
            }), 'plain'), button('新建知识库', () => bookForm(), 'primary'))),
        status, node('div', { class: 'kb-layout' }, side, pane),
        node('section', { class: 'kb-debug' }, node('h2', {}, '检索调试'), search, searchResults));
}
