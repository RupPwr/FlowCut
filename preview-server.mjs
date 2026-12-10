import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const INDEX_HTML_PATH = path.join(__dirname, 'index.html');

function resolvePort(argv = process.argv.slice(2), env = process.env) {
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--port' || arg === '-p') {
      const next = Number(argv[i + 1]);
      if (Number.isFinite(next) && next > 0) return next;
    } else if (arg.startsWith('--port=')) {
      const next = Number(arg.slice('--port='.length));
      if (Number.isFinite(next) && next > 0) return next;
    }
  }
  const envPort = Number(env.APP_PORT || env.DEFAULT_APP_PORT || 3000);
  return Number.isFinite(envPort) && envPort > 0 ? envPort : 3000;
}

const PORT = resolvePort();

const FALLBACK_HTML =
  '<!doctype html><html lang="en"><head><meta charset="utf-8" />' +
  '<title>Android Project Active — Web Preview Disabled to Save Tokens</title></head>' +
  '<body style="margin:0;min-height:100vh;display:grid;place-items:center;background:#090b10;color:#f4f6fb;font-family:system-ui,sans-serif">' +
  '<h1>Android Project Active — Web Preview Disabled to Save Tokens</h1></body></html>';

function loadIndexHtml() {
  try {
    return fs.readFileSync(INDEX_HTML_PATH, 'utf8');
  } catch {
    return FALLBACK_HTML;
  }
}

const server = http.createServer((req, res) => {
  const urlPath = (req.url || '/').split('?')[0];

  if (urlPath === '/health') {
    const body = JSON.stringify({ status: 'ok', mode: 'android-placeholder' });
    res.writeHead(200, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(body),
      'Cache-Control': 'no-cache'
    });
    res.end(req.method === 'HEAD' ? undefined : body);
    return;
  }

  if (urlPath === '/favicon.ico') {
    res.writeHead(204);
    res.end();
    return;
  }

  const html = loadIndexHtml();
  res.writeHead(200, {
    'Content-Type': 'text/html; charset=utf-8',
    'Content-Length': Buffer.byteLength(html),
    'Cache-Control': 'no-cache'
  });
  res.end(req.method === 'HEAD' ? undefined : html);
});

server.on('error', (err) => {
  console.error(`Android preview placeholder server error: ${err.message}`);
  process.exit(1);
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`Android placeholder preview server running at http://0.0.0.0:${PORT}`);
});

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    server.close(() => process.exit(0));
  });
}
