import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const publicDir = path.join(__dirname, 'public');
const port = Number(process.env.PORT || 8787);
const PKG = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
const VIEWER_TYPES = new Set(['auth', 'start', 'stop', 'touch', 'key', 'text', 'keyframe']);

const server = http.createServer(serveStatic);
const wss = new WebSocketServer({ server, maxPayload: 2 * 1024 * 1024 });

let agent = null;
let viewer = null;
let agentPin = null;
let authed = false;
let device = '';
let apps = [];
let lastState = null;
let lastVideo = null;
let viewerWindow = 0;
let viewerCount = 0;

function samePin(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

function cleanText(value, max) {
  return String(value).replace(/[\u0000-\u001f]/g, '').trim().slice(0, max);
}

function sanitizeApps(list) {
  if (!Array.isArray(list)) return [];
  const out = [];
  for (const app of list) {
    if (!app || typeof app.package !== 'string' || typeof app.label !== 'string') continue;
    if (!PKG.test(app.package)) continue;
    out.push({ package: app.package, label: cleanText(app.label, 80) || app.package });
  }
  return out;
}

function tellViewer(message) {
  if (!viewer || viewer.readyState !== 1) return;
  viewer.send(JSON.stringify(message));
}

function sendToAgent(message) {
  if (!agent || agent.readyState !== 1) return;
  agent.send(JSON.stringify(message));
}

function snapshotForViewer() {
  if (!agent || agent.readyState !== 1) return { t: 'waiting' };
  return { t: 'agent', device, apps };
}

function allowViewerTraffic() {
  const now = Date.now();
  if (now - viewerWindow > 1000) {
    viewerWindow = now;
    viewerCount = 0;
  }
  viewerCount += 1;
  return viewerCount <= 200;
}

function takeAgent(ws, msg) {
  if (!msg || typeof msg.pin !== 'string' || !/^\d{6}$/.test(msg.pin)) {
    ws.close();
    return;
  }
  const same = samePin(msg.pin, agentPin);
  if (agent && agent !== ws && agent.readyState === 1 && !same) {
    ws.close();
    return;
  }
  const keepAuth = authed && same;
  const previous = agent;
  agent = ws;
  agentPin = msg.pin;
  device = cleanText(msg.device || 'Android', 60) || 'Android';
  apps = sanitizeApps(msg.apps);
  authed = keepAuth;
  if (!keepAuth) {
    lastState = null;
    lastVideo = null;
  }
  if (previous && previous !== ws) previous.close();
  console.log(`Celular conectado: ${device}`);
  if (!authed) {
    tellViewer({ t: 'agent', device, apps });
    return;
  }
  tellViewer({ t: 'auth_ok', device, apps });
  if (lastVideo) tellViewer(lastVideo);
  if (lastState) tellViewer(lastState);
  sendToAgent({ t: 'keyframe' });
}

function handleAgent(ws, msg) {
  if (!msg || typeof msg.t !== 'string') return;
  if (msg.t === 'hello') {
    takeAgent(ws, msg);
    return;
  }
  if (ws !== agent) return;
  if (msg.t === 'apps') {
    apps = sanitizeApps(msg.apps);
    if (authed) tellViewer({ t: 'apps', apps });
    else tellViewer({ t: 'agent', device, apps });
    return;
  }
  if (!authed) return;
  if (msg.t === 'state') {
    lastState = msg;
    tellViewer(msg);
    return;
  }
  if (msg.t === 'video') {
    const w = Number(msg.w);
    const h = Number(msg.h);
    if (!Number.isInteger(w) || !Number.isInteger(h) || w < 2 || h < 2 || w > 1920 || h > 1920) return;
    lastVideo = { t: 'video', w, h };
    tellViewer(lastVideo);
    return;
  }
  if (msg.t === 'error') {
    tellViewer({ t: 'error', message: cleanText(msg.message || 'Erro no celular', 240) });
  }
}

function handleViewer(msg) {
  if (!msg || typeof msg.t !== 'string' || !VIEWER_TYPES.has(msg.t)) return;
  if (!allowViewerTraffic()) return;
  if (msg.t === 'auth') {
    if (!agent || agent.readyState !== 1) {
      tellViewer({ t: 'auth_fail', message: 'O celular ainda não conectou.' });
      return;
    }
    if (!samePin(String(msg.pin || ''), agentPin)) {
      tellViewer({ t: 'auth_fail', message: 'PIN incorreto.' });
      return;
    }
    authed = true;
    tellViewer({ t: 'auth_ok', device, apps });
    if (lastVideo) tellViewer(lastVideo);
    if (lastState) tellViewer(lastState);
    sendToAgent({ t: 'keyframe' });
    return;
  }
  if (!authed || !agent || agent.readyState !== 1) return;
  if (msg.t === 'start') {
    if (typeof msg.package !== 'string' || !PKG.test(msg.package)) return;
    if (!apps.some((app) => app.package === msg.package)) return;
    sendToAgent({ t: 'start', package: msg.package });
    return;
  }
  if (msg.t === 'touch') {
    const action = Number(msg.a);
    const x = Number(msg.x);
    const y = Number(msg.y);
    if (![0, 1, 2].includes(action) || !Number.isFinite(x) || !Number.isFinite(y)) return;
    if (x < 0 || x > 1 || y < 0 || y > 1) return;
    sendToAgent({ t: 'touch', a: action, x, y });
    return;
  }
  if (msg.t === 'key') {
    const code = Number(msg.code);
    if (!Number.isInteger(code)) return;
    sendToAgent({ t: 'key', code });
    return;
  }
  if (msg.t === 'text') {
    if (typeof msg.value !== 'string' || msg.value.length === 0 || msg.value.length > 500) return;
    sendToAgent({ t: 'text', value: msg.value });
    return;
  }
  if (msg.t === 'stop' || msg.t === 'keyframe') sendToAgent({ t: msg.t });
}

wss.on('connection', (ws, req) => {
  const url = new URL(req.url || '/', 'http://localhost');
  ws.isAlive = true;
  ws.on('pong', () => {
    ws.isAlive = true;
  });

  if (url.pathname === '/agent') {
    ws.on('message', (data, isBinary) => {
      if (ws !== agent && isBinary) return;
      if (isBinary) {
        if (ws === agent && authed && viewer && viewer.readyState === 1) viewer.send(data);
        return;
      }
      let msg;
      try {
        msg = JSON.parse(data.toString());
      } catch {
        return;
      }
      handleAgent(ws, msg);
    });
    ws.on('close', () => {
      if (agent === ws) {
        agent = null;
        agentPin = null;
        authed = false;
        apps = [];
        device = '';
        lastState = null;
        lastVideo = null;
        tellViewer({ t: 'waiting' });
        console.log('Celular desconectou.');
      }
    });
    return;
  }

  if (url.pathname === '/viewer') {
    if (viewer && viewer !== ws) viewer.close();
    viewer = ws;
    authed = false;
    tellViewer(snapshotForViewer());
    ws.on('message', (data, isBinary) => {
      if (ws !== viewer || isBinary) return;
      let msg;
      try {
        msg = JSON.parse(data.toString());
      } catch {
        return;
      }
      handleViewer(msg);
    });
    ws.on('close', () => {
      if (viewer === ws) {
        viewer = null;
        authed = false;
      }
    });
    return;
  }

  ws.close();
});

const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 15000);
wss.on('close', () => clearInterval(heartbeat));

function serveStatic(req, res) {
  const requestUrl = new URL(req.url || '/', 'http://localhost');
  if (requestUrl.pathname === '/favicon.ico') {
    res.writeHead(204);
    res.end();
    return;
  }
  const requested = requestUrl.pathname === '/'
    ? 'index.html'
    : requestUrl.pathname.replace(/^\/+/, '');
  const filePath = path.normalize(path.join(publicDir, requested));
  const relative = path.relative(publicDir, filePath);
  if (relative.startsWith('..') || path.isAbsolute(relative)) {
    res.writeHead(403);
    res.end();
    return;
  }
  fs.readFile(filePath, (error, body) => {
    if (error) {
      res.writeHead(404);
      res.end('Não encontrado');
      return;
    }
    const type = filePath.endsWith('.css')
      ? 'text/css; charset=utf-8'
      : filePath.endsWith('.js')
        ? 'text/javascript; charset=utf-8'
        : 'text/html; charset=utf-8';
    res.writeHead(200, {
      'Content-Type': type,
      'Cache-Control': 'no-cache',
    });
    res.end(body);
  });
}

function lanAddresses() {
  const found = [];
  for (const entries of Object.values(os.networkInterfaces())) {
    for (const entry of entries || []) {
      if (entry.family === 'IPv4' && !entry.internal) found.push(entry.address);
    }
  }
  return found;
}

server.on('error', (error) => {
  if (error.code === 'EADDRINUSE') {
    console.error(`A porta ${port} já está em uso. Feche o outro RVC ou defina PORT.`);
  } else {
    console.error(error.message);
  }
  process.exit(1);
});

server.listen(port, '0.0.0.0', () => {
  const addresses = lanAddresses();
  console.log(`RVC controller em http://localhost:${port}`);
  if (addresses.length === 0) {
    console.log('Nenhum IPv4 de rede local encontrado. Conecte o computador ao Wi-Fi.');
  } else {
    for (const address of addresses) {
      console.log(`No celular, use ${address}:${port}`);
    }
  }
  console.log('O PIN aparece no celular. A rede local enxerga o tráfego; use uma rede confiável.');
});
