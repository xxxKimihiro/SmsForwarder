import crypto from 'node:crypto';

/**
 * Matches cn.kosync.app.utils.HttpServerUtils.calcSign():
 *   stringToSign = "$timestamp\n$signSecret"
 *   HmacSHA256(signSecret, stringToSign) -> Base64 -> URLEncoder.encode(UTF-8)
 */
export function calcSign(timestamp, signSecret) {
  const stringToSign = `${timestamp}\n${signSecret}`;
  const digest = crypto
    .createHmac('sha256', Buffer.from(signSecret, 'utf8'))
    .update(stringToSign, 'utf8')
    .digest('base64');
  return encodeURIComponent(digest);
}

/**
 * Validates BaseRequest signature & timestamp tolerance when signSecret is configured.
 * Returns { ok: true } or { ok: false, error: string }.
 */
export function verifyPeerRequest(reqBody, signSecret, timeToleranceSec = 600, nowMs = Date.now()) {
  if (!signSecret) {
    return { ok: true };
  }
  if (!reqBody || typeof reqBody !== 'object') {
    return { ok: false, error: 'invalid request body' };
  }
  const sign = typeof reqBody.sign === 'string' ? reqBody.sign : '';
  const timestamp = Number(reqBody.timestamp || 0);
  if (!sign) {
    return { ok: false, error: 'sign is required' };
  }
  if (!Number.isFinite(timestamp) || timestamp === 0) {
    return { ok: false, error: 'timestamp is required' };
  }
  const diffMs = Math.abs(nowMs - timestamp);
  const toleranceMs = timeToleranceSec * 1000;
  if (diffMs > toleranceMs) {
    return {
      ok: false,
      error: `timestamp out of tolerance (diff=${diffMs}ms, max=${toleranceMs}ms)`,
    };
  }
  const expected = calcSign(String(timestamp), signSecret);
  const a = Buffer.from(expected, 'utf8');
  const b = Buffer.from(sign, 'utf8');
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
    return { ok: false, error: 'sign verify failed' };
  }
  return { ok: true };
}

export function buildResponse(output, signSecret = '') {
  const timestamp = Date.now();
  if (output && typeof output === 'object' && output.__error) {
    return {
      timestamp,
      code: 500,
      msg: output.__error,
    };
  }
  const resp = {
    timestamp,
    code: 200,
    msg: 'success',
  };
  if (output !== undefined && output !== null) {
    resp.data = output;
  }
  if (signSecret) {
    resp.sign = calcSign(String(timestamp), signSecret);
  }
  return resp;
}
