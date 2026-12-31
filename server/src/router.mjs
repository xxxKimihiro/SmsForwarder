import fs from 'node:fs';
import path from 'node:path';
import { buildResponse, verifyPeerRequest } from './auth.mjs';
import { dispatchToPeers } from './push.mjs';

function sendJson(res, statusCode, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, DELETE, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type, Authorization, X-Web-Token',
  });
  res.end(body);
}

function readJsonBody(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let tooLarge = false;
    req.on('data', (chunk) => {
      if (tooLarge) return;
      total += chunk.length;
      if (total > maxBytes) {
        tooLarge = true;
        chunks.length = 0;
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (tooLarge) {
        const err = new Error('request body too large');
        err.statusCode = 413;
        reject(err);
        return;
      }
      const raw = Buffer.concat(chunks).toString('utf8').trim();
      if (!raw) {
        resolve({});
        return;
      }
      try {
        resolve(JSON.parse(raw));
      } catch {
        reject(new Error('invalid JSON body'));
      }
    });
    req.on('error', reject);
  });
}

function checkWebAuth(req, url, webToken) {
  if (!webToken) return true;
  const headerToken =
    req.headers['x-web-token'] ||
    (req.headers.authorization?.startsWith('Bearer ')
      ? req.headers.authorization.slice(7).trim()
      : '');
  const queryToken = url.searchParams.get('token') || '';
  return headerToken === webToken || queryToken === webToken;
}

export function createRequestHandler({ config, store }) {
  const indexHtmlPath = path.join(config.webDir, 'index.html');

  return async function handleRequest(req, res) {
    const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    const pathname = url.pathname;

    if (req.method === 'OPTIONS') {
      res.writeHead(204, {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Allow-Methods': 'GET, POST, DELETE, OPTIONS',
        'Access-Control-Allow-Headers': 'Content-Type, Authorization, X-Web-Token',
      });
      res.end();
      return;
    }

    // Health check
    if (req.method === 'GET' && pathname === '/health') {
      sendJson(res, 200, {
        status: 'ok',
        time: Date.now(),
        sign_enabled: Boolean(config.signSecret),
        web_auth_enabled: Boolean(config.webToken),
        push_peers: config.pushPeers.length,
      });
      return;
    }

    // KoSync APK compatible: POST /peer/ingest
    if (req.method === 'POST' && pathname === '/peer/ingest') {
      try {
        const body = await readJsonBody(req, config.maxBodyBytes);
        const auth = verifyPeerRequest(body, config.signSecret, config.timeTolerance);
        if (!auth.ok) {
          sendJson(res, 200, buildResponse({ __error: auth.error }, config.signSecret));
          return;
        }
        const data = body.data || {};
        const result = store.ingest(data);
        if (result.ingested) {
          dispatchToPeers(config.pushPeers, { ...data, msg_id: result.msg_id });
        }
        sendJson(res, 200, buildResponse(result, config.signSecret));
      } catch (err) {
        sendJson(res, 200, buildResponse({ __error: err.message || 'ingest error' }, config.signSecret));
      }
      return;
    }

    // KoSync APK compatible: POST /peer/sync
    if (req.method === 'POST' && pathname === '/peer/sync') {
      try {
        const body = await readJsonBody(req, config.maxBodyBytes);
        const auth = verifyPeerRequest(body, config.signSecret, config.timeTolerance);
        if (!auth.ok) {
          sendJson(res, 200, buildResponse({ __error: auth.error }, config.signSecret));
          return;
        }
        const data = body.data || {};
        const list = store.listSince(data.since_time, data.since_msg_id, data.limit);
        sendJson(res, 200, buildResponse(list, config.signSecret));
      } catch (err) {
        sendJson(res, 200, buildResponse({ __error: err.message || 'sync error' }, config.signSecret));
      }
      return;
    }

    // Web API: GET /api/messages
    if (req.method === 'GET' && pathname === '/api/messages') {
      if (!checkWebAuth(req, url, config.webToken)) {
        sendJson(res, 401, { code: 401, msg: 'unauthorized' });
        return;
      }
      const result = store.queryMessages({
        q: url.searchParams.get('q') || '',
        type: url.searchParams.get('type') || 'all',
        device: url.searchParams.get('device') || 'all',
        limit: url.searchParams.get('limit') || '50',
        offset: url.searchParams.get('offset') || '0',
      });
      sendJson(res, 200, { code: 200, msg: 'success', data: result });
      return;
    }

    // Web API: GET /api/stats
    if (req.method === 'GET' && pathname === '/api/stats') {
      if (!checkWebAuth(req, url, config.webToken)) {
        sendJson(res, 401, { code: 401, msg: 'unauthorized' });
        return;
      }
      sendJson(res, 200, { code: 200, msg: 'success', data: store.getStats() });
      return;
    }

    // Web API: POST /api/test-ingest (convenient UI demo/test button)
    if (req.method === 'POST' && pathname === '/api/test-ingest') {
      if (!checkWebAuth(req, url, config.webToken)) {
        sendJson(res, 401, { code: 401, msg: 'unauthorized' });
        return;
      }
      try {
        const body = await readJsonBody(req, config.maxBodyBytes);
        const now = Date.now();
        const data = {
          peer_id: body.peer_id || `web-test:${now}`,
          type: body.type || 'sms',
          from: body.from || '10086',
          content: body.content || `【KoSync】测试消息，您的验证码是 ${String(now).slice(-6)}，5分钟内有效。`,
          sim_slot: body.sim_slot ?? 0,
          sim_info: body.sim_info || 'SIM1_测试卡',
          sub_id: body.sub_id ?? 1,
          call_type: body.call_type ?? 0,
          time: body.time || now,
          device_mark: body.device_mark || 'web-test',
        };
        const result = store.ingest(data);
        sendJson(res, 200, { code: 200, msg: 'success', data: result });
      } catch (err) {
        sendJson(res, err.statusCode || 400, { code: err.statusCode || 400, msg: err.message });
      }
      return;
    }

    // Web API: DELETE /api/messages/:id
    if (req.method === 'DELETE' && pathname.startsWith('/api/messages/')) {
      if (!checkWebAuth(req, url, config.webToken)) {
        sendJson(res, 401, { code: 401, msg: 'unauthorized' });
        return;
      }
      const rawId = pathname.slice('/api/messages/'.length);
      if (!/^[1-9]\d*$/.test(rawId) || BigInt(rawId) > 9223372036854775807n) {
        sendJson(res, 400, { code: 400, msg: 'invalid id' });
        return;
      }
      const deleted = store.deleteById(BigInt(rawId));
      sendJson(res, 200, { code: 200, msg: 'success', data: { deleted } });
      return;
    }

    // Web UI: GET /
    if (req.method === 'GET' && (pathname === '/' || pathname === '/index.html')) {
      try {
        const html = fs.readFileSync(indexHtmlPath, 'utf8');
        res.writeHead(200, {
          'Content-Type': 'text/html; charset=utf-8',
          'Content-Length': Buffer.byteLength(html),
        });
        res.end(html);
      } catch (err) {
        res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
        res.end(`Failed to load web UI: ${err.message}`);
      }
      return;
    }

    sendJson(res, 404, { code: 404, msg: 'not found' });
  };
}
