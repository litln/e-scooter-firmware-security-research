#!/usr/bin/env node
// Tiny zero-dependency static file server for this app's own files, serving on
// http://localhost -- that matters because Web Bluetooth requires a "secure context", and a
// bare file:// page does not count as one in Chrome/Edge, but http://localhost does. There is
// no other reason for this file to exist: it never talks to the scooter, only the page's own
// JS (over Web Bluetooth, in-browser) does that.
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const { exec } = require('node:child_process');

// When this file runs as a plain Node script (dev mode, start.sh/start.bat), __dirname is the
// web/ folder itself, which is correct. When it runs as a Node "single executable application"
// (the packaged .exe), there is no module/__dirname -- the only thing that identifies "where
// the app lives" is the .exe's own path, and index.html/css/js are shipped as plain files
// sitting next to it (see dist/README.txt). So: SEA mode -> next to the .exe, else -> __dirname.
let isSea = false;
try {
  isSea = require('node:sea').isSea();
} catch {
  isSea = false;
}
const ROOT = isSea ? path.dirname(process.execPath) : __dirname;
const PORT = Number(process.env.PORT) || 8743;

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.ico': 'image/x-icon',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
};

const server = http.createServer((req, res) => {
  let urlPath = decodeURIComponent(req.url.split('?')[0]);
  if (urlPath === '/') urlPath = '/index.html';

  const filePath = path.normalize(path.join(ROOT, urlPath));
  if (!filePath.startsWith(ROOT)) {
    res.writeHead(403); res.end('Forbidden'); return;
  }

  fs.readFile(filePath, (err, data) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain' });
      res.end('Not found: ' + urlPath);
      return;
    }
    const ext = path.extname(filePath);
    res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' });
    res.end(data);
  });
});

server.listen(PORT, '127.0.0.1', () => {
  const url = `http://localhost:${PORT}/`;
  console.log('Ninebot BLE Toolkit (web) running at ' + url);
  console.log('Needs Chrome or Edge for Web Bluetooth. Close this window to stop the server.');
  openBrowser(url);
});

function openBrowser(url) {
  if (process.platform === 'win32') {
    // `start chrome "<url>"` resolves via the "App Paths" registry key Chrome's installer
    // registers, so this opens Chrome specifically rather than whatever the OS default
    // browser is set to (which can be a different browser entirely). If Chrome isn't
    // installed/registered, fall back to the OS default so the page still opens somehow.
    exec(`start chrome "${url}"`, (err) => {
      if (err) exec(`start "" "${url}"`, () => {});
    });
    return;
  }
  const cmd = process.platform === 'darwin'
    ? `open -a "Google Chrome" "${url}" || open "${url}"`
    : `xdg-open "${url}"`;
  exec(cmd, () => {}); // best-effort; if it fails, the console message above still has the URL
}
