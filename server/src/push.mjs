import { calcSign } from './auth.mjs';

/**
 * Optional fire-and-forget async forwarder to downstream KoSync peers.
 * Failures are logged only; the message is already safely stored in SQLite
 * and can be pulled later via POST /peer/sync.
 */
export function dispatchToPeers(pushPeers, messageData) {
  if (!pushPeers || pushPeers.length === 0) return;

  for (const peer of pushPeers) {
    const timestamp = Date.now();
    const payload = {
      timestamp,
      data: messageData,
    };
    if (peer.secret) {
      payload.sign = calcSign(String(timestamp), peer.secret);
    }

    const url = `${peer.baseUrl}/peer/ingest`;
    fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(5000),
    })
      .then(async (res) => {
        if (!res.ok) {
          console.warn(`[push] ${url} HTTP ${res.status}`);
        }
      })
      .catch((err) => {
        console.warn(`[push] ${url} failed (peer offline?): ${err.message}`);
      });
  }
}
