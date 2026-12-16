import assert from 'node:assert/strict';
import test from 'node:test';
import { readAssistantEvents, safeAssistantUrl } from '../src/main/resources/static/travel/assistant-protocol.js';

function chunks(text) {
    const bytes = new TextEncoder().encode(text);
    return new ReadableStream({
        start(controller) {
            for (let offset = 0; offset < bytes.length; offset += 5) {
                controller.enqueue(bytes.slice(offset, offset + 5));
            }
            controller.close();
        }
    });
}

test('parses split CRLF, multibyte content, multiline JSON and heartbeat comments', async () => {
    const events = [];
    await readAssistantEvents(chunks(': pulse\r\n\r\nevent: delta\r\ndata: {\r\ndata: "text":"你好"}\r\n\r\n'
        + 'event: done\ndata: {"status":"COMPLETED"}\n\n'), (name, value) => events.push([name, value]));
    assert.deepEqual(events, [['delta', { text: '你好' }], ['done', { status: 'COMPLETED' }]]);
});

test('a closed connection without a done event does not become a completed turn', async () => {
    await assert.rejects(readAssistantEvents(chunks('event: delta\ndata: {"text":"未完成"}\n\n'), () => {}),
        /连接中断/);
});

test('markdown link targets are limited to absolute HTTP and HTTPS', () => {
    for (const value of ['javascript:alert(1)', 'data:text/html,abc', '//fake.test', './local', 'https://a:b@example.test']) {
        assert.equal(safeAssistantUrl(value), null);
    }
    assert.equal(safeAssistantUrl('https://example.test/kit'), 'https://example.test/kit');
});
