import { test } from 'node:test';
import assert from 'node:assert/strict';
import { cannotReachBtc, parseBtcSpender } from './hwsend.js';

const coin = (txid) => ({ txid, vout: 0 });
const tx = (inputs, unified = false) => ({ inputs, unified });
/** btcSpends: txid → the BTC transaction that spent its first output. xbt: the XBT transactions. */
const safe = (coins, btcSpends = {}, xbt = {}) => cannotReachBtc(coins, {
  btcSpender: async (c) => btcSpends[c.txid] ?? null,
  xbtTx: async (id) => { if (!xbt[id]) throw new Error('unknown ' + id); return xbt[id]; },
});

test('a coin already spent on BTC cannot be copied there', async () => {
  assert.equal(await safe([coin('a')], { a: 'split' }), true);
});
test('a coin still on both chains is refused', async () => {
  assert.equal(await safe([coin('a')], { old: 'a' }, { a: tx([coin('old')]) }), false);
});
test('a coin made by a unified transaction cannot be copied', async () => {
  assert.equal(await safe([coin('a')], {}, { a: tx([coin('old')], true) }), true);
});
test('a coin whose parent BTC spent differently cannot be copied', async () => {
  assert.equal(await safe([coin('a')], { old: 'other' }, { a: tx([coin('old')]) }), true);
});
test('change from an earlier safe send is safe', async () => {
  const xbt = { change: tx([coin('mine')]), mine: tx([coin('old')]) };
  assert.equal(await safe([coin('change')], { old: 'other' }, xbt), true);
});
test('a server that knows nothing never makes a coin safe', async () => {
  const xbt = Object.fromEntries([...Array(100)].map((_, i) => [`t${i}`, tx([coin(`t${i + 1}`)])]));
  assert.equal(await safe([coin('t0')], {}, xbt), false);
});
test('one uncopyable coin protects the whole send', async () => {
  assert.equal(await safe([coin('b'), coin('a')], { a: 'split', old: 'b' }, { b: tx([coin('old')]) }), true);
});
test('nothing to spend is not safe', async () => {
  assert.equal(await safe([]), false);
});
test('a failed lookup is not an answer', async () => {
  await assert.rejects(safe([coin('a')]));
});
test('only a confirmed spend counts', () => {
  assert.equal(parseBtcSpender(200, '{"spent":true,"txid":"s","status":{"confirmed":true}}'), 's');
  assert.equal(parseBtcSpender(200, '{"spent":true,"txid":"s","status":{"confirmed":false}}'), null);
  assert.equal(parseBtcSpender(200, '{"spent":false}'), null);
  assert.equal(parseBtcSpender(404, 'unknown output'), null);
  assert.equal(parseBtcSpender(422, 'below the indexed height'), null);
});
test('a server failure is not an answer', () => {
  assert.throws(() => parseBtcSpender(502, 'bad gateway'));
  assert.throws(() => parseBtcSpender(200, '<html>'));
});
