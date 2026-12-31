import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const serverRoot = path.resolve(__dirname, '..');

function parsePushPeers(raw) {
  if (!raw || !raw.trim()) return [];
  // Format: "http://100.x.y.z:5000|secret,http://192.168.1.2:5000"
  return raw
    .split(',')
    .map((entry) => entry.trim())
    .filter(Boolean)
    .map((entry) => {
      const idx = entry.indexOf('|');
      if (idx === -1) {
        return { baseUrl: entry.replace(/\/+$/, ''), secret: '' };
      }
      return {
        baseUrl: entry.slice(0, idx).trim().replace(/\/+$/, ''),
        secret: entry.slice(idx + 1).trim(),
      };
    })
    .filter((p) => p.baseUrl);
}

export function loadConfig(env = process.env) {
  const port = Number.parseInt(env.PORT || '5000', 10);
  const timeTolerance = Number.parseInt(env.TIME_TOLERANCE || '600', 10);
  const maxBodyBytes = Number.parseInt(env.MAX_BODY_BYTES || String(2 * 1024 * 1024), 10);
  const rawDbPath = (env.DB_PATH || '').trim() || './data/kosync.db';
  const dbPath = rawDbPath === ':memory:' ? ':memory:' : path.resolve(serverRoot, rawDbPath);

  return {
    host: (env.HOST || '0.0.0.0').trim(),
    port: Number.isFinite(port) && port > 0 && port <= 65535 ? port : 5000,
    dbPath,
    signSecret: (env.SIGN_SECRET || '').trim(),
    timeTolerance: Number.isFinite(timeTolerance) && timeTolerance > 0 ? timeTolerance : 600,
    webToken: (env.WEB_TOKEN || '').trim(),
    pushPeers: parsePushPeers(env.PUSH_PEERS || ''),
    maxBodyBytes,
    webDir: path.join(serverRoot, 'web'),
  };
}
