import fs from 'node:fs';
import http from 'node:http';
import { fileURLToPath } from 'node:url';
import { loadConfig } from './config.mjs';
import { MessageStore } from './store.mjs';
import { createRequestHandler } from './router.mjs';

export function startServer(overrideEnv) {
  const config = loadConfig(overrideEnv || process.env);
  const store = new MessageStore(config.dbPath);
  const handler = createRequestHandler({ config, store });
  const server = http.createServer(handler);

  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(config.port, config.host, () => {
      const addr = server.address();
      const port = typeof addr === 'object' && addr ? addr.port : config.port;
      resolve({ server, store, config, port });
    });
  });
}

// Run directly when executed as entrypoint (including via symlink)
const isDirectRun =
  Boolean(process.argv[1]) &&
  fs.existsSync(process.argv[1]) &&
  fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url));
if (isDirectRun) {
  startServer()
    .then(({ server, store, config, port }) => {
      console.log(`[KoSync Hub] listening on http://${config.host}:${port}`);
      console.log(`[KoSync Hub] db=${config.dbPath} sign=${config.signSecret ? 'enabled' : 'disabled'} pushPeers=${config.pushPeers.length}`);

      const shutdown = () => {
        console.log('\n[KoSync Hub] shutting down...');
        server.close(() => {
          store.close();
          process.exit(0);
        });
      };
      process.on('SIGINT', shutdown);
      process.on('SIGTERM', shutdown);
    })
    .catch((err) => {
      console.error('[KoSync Hub] failed to start:', err);
      process.exit(1);
    });
}
