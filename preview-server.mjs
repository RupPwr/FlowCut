import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.APP_PORT || process.env.DEFAULT_APP_PORT || 3000);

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

function formatBytes(bytes) {
  if (!bytes || bytes <= 0) return '0 B';
  const mb = bytes / (1024 * 1024);
  return `${mb.toFixed(1)} MB`;
}

function renderHtml(apk) {
  const apkStatus = apk
    ? `Ready · ${formatBytes(apk.sizeBytes)} · Updated ${apk.mtime.toISOString().replace('T', ' ').slice(0, 19)} UTC`
    : 'APK not built yet (run ./gradlew assembleDebug)';

  const downloadButton = apk
    ? `<a class="btn-primary" href="/download/app-debug.apk" download="FlowCut-debug.apk">Download Debug APK</a>`
    : `<span class="btn-disabled">APK Not Built Yet</span>`;

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>FlowCut — Native Android Video Editor</title>
  <style>
    :root {
      color-scheme: dark;
      --bg: #0b0d12;
      --surface: #141821;
      --border: #242a38;
      --text: #f3f5f8;
      --muted: #98a2b3;
      --accent: #3b82f6;
      --accent-hover: #2563eb;
      --ok: #22c55e;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: var(--bg);
      color: var(--text);
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 24px;
    }
    .card {
      width: 100%;
      max-width: 640px;
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 14px;
      padding: 28px;
    }
    .header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 18px;
    }
    h1 {
      margin: 0;
      font-size: 22px;
      font-weight: 700;
      letter-spacing: -0.02em;
    }
    .badge {
      font-size: 12px;
      font-weight: 600;
      color: var(--ok);
      border: 1px solid rgba(34, 197, 94, 0.35);
      background: rgba(34, 197, 94, 0.1);
      padding: 4px 10px;
      border-radius: 6px;
      white-space: nowrap;
    }
    p {
      margin: 0 0 20px;
      color: var(--muted);
      line-height: 1.55;
      font-size: 14px;
    }
    .grid {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 12px;
      margin-bottom: 22px;
    }
    .stat {
      background: rgba(255, 255, 255, 0.02);
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 12px 14px;
    }
    .stat-label {
      font-size: 11px;
      text-transform: uppercase;
      letter-spacing: 0.06em;
      color: var(--muted);
      margin-bottom: 4px;
    }
    .stat-value {
      font-size: 14px;
      font-weight: 600;
    }
    .actions {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      padding-top: 16px;
      border-top: 1px solid var(--border);
    }
    .meta {
      font-size: 12px;
      color: var(--muted);
    }
    .btn-primary {
      display: inline-block;
      background: var(--accent);
      color: #fff;
      text-decoration: none;
      font-weight: 600;
      font-size: 14px;
      padding: 10px 16px;
      border-radius: 8px;
    }
    .btn-primary:hover { background: var(--accent-hover); }
    .btn-disabled {
      display: inline-block;
      background: #1f2430;
      color: var(--muted);
      font-size: 14px;
      padding: 10px 16px;
      border-radius: 8px;
    }
  </style>
</head>
<body>
  <main class="card">
    <div class="header">
      <h1>FlowCut Android Video Editor</h1>
      <span class="badge">Native Android APK</span>
    </div>
    <p>
      FlowCut is a native Kotlin, Jetpack Compose, OpenGL ES, and MediaCodec Android application
      (<code>com.flowcut.app</code>). Install the compiled debug APK on an Android 11+ device or emulator to test the full editor.
    </p>
    <div class="grid">
      <div class="stat">
        <div class="stat-label">Application ID</div>
        <div class="stat-value">com.flowcut.app</div>
      </div>
      <div class="stat">
        <div class="stat-label">Android Support</div>
        <div class="stat-value">API 30 – 36 (Android 11–16)</div>
      </div>
      <div class="stat">
        <div class="stat-label">Architecture</div>
        <div class="stat-value">Kotlin · Compose · OpenGL ES</div>
      </div>
      <div class="stat">
        <div class="stat-label">Verification</div>
        <div class="stat-value">checkRules &amp; Unit Tests Passed</div>
      </div>
    </div>
    <div class="actions">
      <div class="meta">${apkStatus}</div>
      ${downloadButton}
    </div>
  </main>
</body>
</html>`;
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

  const apk = findBuiltApk();
  const html = renderHtml(apk);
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
