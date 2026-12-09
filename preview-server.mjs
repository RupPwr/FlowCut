import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const parsedPort = Number(process.env.APP_PORT || process.env.DEFAULT_APP_PORT || 3000);
const PORT = Number.isFinite(parsedPort) && parsedPort > 0 ? parsedPort : 3000;
const INDEX_HTML_PATH = path.join(__dirname, 'index.html');

const APK_CANDIDATES = [
  path.join(__dirname, '.build-outputs', 'app-debug.apk'),
  path.join(__dirname, 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk')
];

function findBuiltApk() {
  let newest = null;
  for (const candidate of APK_CANDIDATES) {
    try {
      const stat = fs.statSync(candidate);
      if (stat.isFile() && stat.size > 0) {
        if (!newest || stat.mtimeMs > newest.mtime.getTime()) {
          newest = { filePath: candidate, sizeBytes: stat.size, mtime: stat.mtime };
        }
      }
    } catch {
      // Try next candidate
    }
  }
  return newest;
}

function loadIndexHtml() {
  try {
    return fs.readFileSync(INDEX_HTML_PATH, 'utf8');
  } catch {
    return '<!doctype html><html lang="en"><head><meta charset="utf-8" /><title>Android Native Project - Build Ready</title></head><body><h1>Android Native Project - Build Ready</h1></body></html>';
  }
}

const server = http.createServer((req, res) => {
  const urlPath = (req.url || '/').split('?')[0];

  if (urlPath === '/health') {
    const body = JSON.stringify({ status: 'ok', app: 'com.flowcut.app' });
    res.writeHead(200, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(body)
    });
    res.end(req.method === 'HEAD' ? undefined : body);
    return;
  }

  if (urlPath === '/download/app-debug.apk') {
    const apk = findBuiltApk();
    if (!apk) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end(req.method === 'HEAD' ? undefined : 'Debug APK not found. Run ./gradlew assembleDebug first.');
      return;
    }
    res.writeHead(200, {
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Length': apk.sizeBytes,
      'Content-Disposition': 'attachment; filename="FlowCut-debug.apk"',
      'Cache-Control': 'no-cache'
    });
    if (req.method === 'HEAD') {
      res.end();
      return;
    }
    const stream = fs.createReadStream(apk.filePath);
    stream.on('error', () => {
      if (!res.headersSent) {
        res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
      }
      res.end();
    });
    stream.pipe(res);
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
  console.error(`FlowCut Android preview server error: ${err.message}`);
  process.exit(1);
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`FlowCut Android preview server running at http://0.0.0.0:${PORT}`);
});

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    server.close(() => process.exit(0));
  });
}
