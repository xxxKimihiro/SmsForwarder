import test from 'node:test';
import assert from 'node:assert/strict';
import { startServer } from '../src/index.mjs';
import { calcSign, verifyPeerRequest } from '../src/auth.mjs';

test('calcSign and verifyPeerRequest', () => {
  const secret = 'my-secret-key';
  const ts = Date.now();
  const sign = calcSign(String(ts), secret);
  assert.ok(sign.length > 10);

  assert.deepEqual(verifyPeerRequest({ timestamp: ts, sign }, secret, 600, ts), { ok: true });
  assert.equal(verifyPeerRequest({ timestamp: ts, sign: 'wrong' }, secret, 600, ts).ok, false);
  assert.equal(verifyPeerRequest({ timestamp: ts - 700_000, sign }, secret, 600, ts).ok, false);
  assert.deepEqual(verifyPeerRequest({}, '', 600, ts), { ok: true });
});

test('Peer ingest, deduplication, incremental sync, and Web API', async () => {
  const secret = 'test-sign-123';
  const webToken = 'web-pass-456';
  const { server, store, port } = await startServer({
    HOST: '127.0.0.1',
    PORT: '0',
    DB_PATH: ':memory:',
    SIGN_SECRET: secret,
    WEB_TOKEN: webToken,
  });

  const base = `http://127.0.0.1:${port}`;

  try {
    // 1. Health check
    const health = await fetch(`${base}/health`).then((r) => r.json());
    assert.equal(health.status, 'ok');
    assert.equal(health.sign_enabled, true);

    // 2. Unsigned ingest should be rejected
    const badRes = await fetch(`${base}/peer/ingest`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ timestamp: Date.now(), data: { peer_id: 'devA:1', content: 'hi' } }),
    }).then((r) => r.json());
    assert.equal(badRes.code, 500);

    // 3. Valid ingest
    const t1 = Date.now() - 2000;
    const postPeer = async (path, data) => {
      const ts = Date.now();
      return fetch(`${base}${path}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ timestamp: ts, sign: calcSign(String(ts), secret), data }),
      }).then((r) => r.json());
    };

    const r1 = await postPeer('/peer/ingest', {
      peer_id: 'backup:101',
      type: 'sms',
      from: '10086',
      content: '您的验证码是 839201',
      sim_slot: 0,
      sim_info: 'SIM1_CMCC',
      time: t1,
      device_mark: 'backup',
    });
    assert.equal(r1.code, 200);
    assert.equal(r1.data.ingested, true);
    assert.equal(r1.data.duplicate, false);

    // 4. Duplicate ingest should be idempotent
    const r1Dup = await postPeer('/peer/ingest', {
      peer_id: 'backup:101',
      type: 'sms',
      from: '10086',
      content: '您的验证码是 839201',
      time: t1,
      device_mark: 'backup',
    });
    assert.equal(r1Dup.code, 200);
    assert.equal(r1Dup.data.ingested, false);
    assert.equal(r1Dup.data.duplicate, true);
    assert.equal(r1Dup.data.msg_id, r1.data.msg_id);

    // 5. Second message with same timestamp to test (time, id) cursor tie-breaking
    const r2 = await postPeer('/peer/ingest', {
      peer_id: 'backup:102',
      type: 'call',
      from: '13800138000',
      content: '未接来电',
      call_type: 3,
      time: t1,
      device_mark: 'backup',
    });
    assert.equal(r2.code, 200);
    assert.equal(r2.data.ingested, true);

    // 6. Incremental /peer/sync with limit=1
    const page1 = await postPeer('/peer/sync', { since_time: 0, since_msg_id: 0, limit: 1 });
    assert.equal(page1.code, 200);
    assert.equal(page1.data.length, 1);
    assert.equal(page1.data[0].peer_id, 'backup:101');

    const page2 = await postPeer('/peer/sync', {
      since_time: page1.data[0].time,
      since_msg_id: page1.data[0].msg_id,
      limit: 10,
    });
    assert.equal(page2.code, 200);
    assert.equal(page2.data.length, 1);
    assert.equal(page2.data[0].peer_id, 'backup:102');

    // 7. Web API auth & search
    const unauth = await fetch(`${base}/api/messages`);
    assert.equal(unauth.status, 401);

    const search = await fetch(`${base}/api/messages?q=839201`, {
      headers: { 'X-Web-Token': webToken },
    }).then((r) => r.json());
    assert.equal(search.code, 200);
    assert.equal(search.data.total, 1);
    assert.equal(search.data.items[0].peer_id, 'backup:101');
  } finally {
    await new Promise((resolve) => server.close(resolve));
    store.close();
  }
});
