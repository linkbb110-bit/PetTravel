import test from 'node:test';
import assert from 'node:assert/strict';
import { confirmationBody } from '../src/main/resources/static/travel/agent.js';
import { readAssistantEvents } from '../src/main/resources/static/travel/assistant-protocol.js';

test('confirmation preserves exact proposal identifiers and retries use the same request id', () => {
    const offer = { id: 'p', revision: 4, petId: '9223372036854775806',
        sessionId: '9223372036854775807', amount: 38.5, orderId: 'ignored' };
    const expected = { requestId: 'user-click', proposalId: 'p', revision: 4,
        petId: offer.petId, sessionId: offer.sessionId, amount: '38.5' };
    assert.deepEqual(confirmationBody(offer, 'user-click'), expected);
    assert.deepEqual(confirmationBody(offer, 'user-click'), expected);
});

test('reads a confirmed Agent snapshot through the existing SSE parser', async () => {
    const frames = 'event: agent\ndata: {"task":{"state":"BOOKED"},"proposal":{"orderId":"9223372036854775807"}}\n\n'
        + 'event: done\ndata: {"status":"BOOKED"}\n\n';
    const body = new Response(frames).body;
    const events = [];
    await readAssistantEvents(body, (name, value) => events.push([name, value]));
    assert.deepEqual(events, [
        ['agent', { task: { state: 'BOOKED' }, proposal: { orderId: '9223372036854775807' } }],
        ['done', { status: 'BOOKED' }]
    ]);
});
