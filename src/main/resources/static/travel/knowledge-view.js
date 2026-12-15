import { request } from './api.js';
import { safeAssistantUrl } from './assistant-protocol.js';
import { button, node } from './ui.js';

export function managedChunk(value) {
    return typeof value === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value);
}

export function retrievalScoreText(hit) {
    const number = score => Number.isFinite(score) ? score.toFixed(4) : '—';
    return '向量 ' + number(hit.vectorScore) + ' · 关键词 ' + (hit.keywordMatches ?? '—')
        + ' · RRF ' + number(hit.rrfScore) + ' · 重排 ' + number(hit.rerankScore);
}

export function citationItem(source, { session, signal, showDialog }) {
    if (!managedChunk(source.chunkId)) {
        const url = safeAssistantUrl(source.sourceUrl);
        const label = source.title + ' · ' + source.documentId;
        return node('li', {}, url ? node('a', { href: url, target: '_blank', rel: 'noopener noreferrer' }, label) : label);
    }
    return node('li', {}, button('查看引用原文 · v' + source.version, async () => {
        const loading = node('p', { role: 'status' }, '正在检查访问权限…');
        showDialog('引用原文', loading);
        try {
            const value = await request('ai/knowledge/citations/' + source.chunkId, { session, signal });
            if (signal.aborted || !loading.isConnected) return;
            const external = safeAssistantUrl(value.sourceUrl);
            loading.replaceWith(node('section', { class: 'kb-evidence' },
                node('h3', {}, value.title), node('p', {}, value.source + ' · v' + value.version + ' · ' + value.updatedAt),
                node('pre', { class: 'kb-excerpt' }, value.body),
                external && node('a', { href: external, target: '_blank', rel: 'noopener noreferrer' }, '打开来源')));
        } catch (error) {
            if (!signal.aborted && loading.isConnected) loading.textContent = '该引用当前不可查看。';
        }
    }, 'plain'));
}
