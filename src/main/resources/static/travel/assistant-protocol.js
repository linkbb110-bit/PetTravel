import { decodeResponse } from './api.js';

const eventNames = new Set(['started', 'delta', 'tool', 'citation', 'routes', 'error', 'agent', 'done']);

export function safeAssistantUrl(value) {
    try {
        const url = new URL(value);
        return ['https:', 'http:'].includes(url.protocol) && !url.username && !url.password ? url.href : null;
    } catch {
        return null;
    }
}

export async function readAssistantEvents(stream, receive) {
    if (!stream) throw new Error('服务没有返回消息流。');
    const reader = stream.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let name = '';
    let data = [];
    let eventLength = 0;
    let completed = false;
    function line(value) {
        if (value === '') {
            if (eventNames.has(name) && data.length) {
                const payload = decodeResponse(data.join('\n'));
                receive(name, payload);
                completed = name === 'done';
            }
            name = '';
            data = [];
            eventLength = 0;
            return;
        }
        if (value.startsWith('event:')) name = value.slice(6).trim();
        if (value.startsWith('data:')) {
            const part = value.slice(5).replace(/^ /, '');
            eventLength += part.length + 1;
            if (eventLength > 65536) throw new Error('消息事件超出可处理大小。');
            data.push(part);
        }
    }
    try {
        while (!completed) {
            const chunk = await reader.read();
            if (chunk.done) throw new Error('连接中断，已生成的部分可在历史中查看。');
            buffer += decoder.decode(chunk.value, { stream: true });
            if (buffer.length > 65536) throw new Error('消息流超出可处理大小。');
            let newline;
            while (!completed && (newline = buffer.indexOf('\n')) !== -1) {
                const row = buffer.slice(0, newline);
                buffer = buffer.slice(newline + 1);
                line(row.endsWith('\r') ? row.slice(0, -1) : row);
            }
        }
    } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}
