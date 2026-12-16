import assert from 'node:assert/strict';
import test from 'node:test';
import { managedChunk, retrievalScoreText } from '../src/main/resources/static/travel/knowledge-view.js';

test('only stable managed chunk UUIDs enter the authenticated citation route', () => {
    assert.equal(managedChunk('fb36eef8-01d4-317e-9be5-dbc48cece519'), true);
    assert.equal(managedChunk('travel-kit:1:1'), false);
    assert.equal(managedChunk('../admin/secret'), false);
});

test('retrieval scores retain separate labels and do not imply correctness', () => {
    assert.equal(retrievalScoreText({ vectorScore: .4631, keywordMatches: 3, rrfScore: .03226, rerankScore: null }),
        '向量 0.4631 · 关键词 3 · RRF 0.0323 · 重排 —');
});
