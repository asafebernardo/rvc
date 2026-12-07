import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocket } from 'ws';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const port = 8799;

function waitFor(stream, text) {
  return new Promise((resolve, reject) => {
    let buffer = '';
    const timer = setTimeout(() => reject(new Error('o controlador não subiu')), 8000);
    const onData = (chunk) => {
      buffer += chunk.toString();
      if (buffer.includes(text)) {
        clearTimeout(timer);
        stream.off('data', onData);
        resolve();
      }
    };
    stream.on('data', onData);
  });
}

function connect(pathname) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}${pathname}`);
    ws.once('open', () => resolve(ws));
    ws.once('error', reject);
  });
}

function nextMessage(ws, pred) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('tempo esgotado esperando mensagem')), 4000);
    const onMessage = (data, isBinary) => {
      if (isBinary) {
        if (pred(null, true, data)) {
          clearTimeout(timer);
          ws.off('message', onMessage);
          resolve(data);
        }
        return;
      }
      const msg = JSON.parse(data.toString());
      if (pred(msg, false)) {
        clearTimeout(timer);
        ws.off('message', onMessage);
        resolve(msg);
      }
    };
    ws.on('message', onMessage);
  });
}

const child = spawn(process.execPath, ['server.js'], {
  cwd: __dirname,
  env: { ...process.env, PORT: String(port) },
  stdio: ['ignore', 'pipe', 'pipe'],
});

try {
  await waitFor(child.stdout, 'RVC controller');
  const page = await fetch(`http://127.0.0.1:${port}/`);
  if (!page.ok) throw new Error('página não abriu');
  const html = await page.text();
  if (!html.includes('id="screen"')) throw new Error('página sem a tela remota');
  const agent = await connect('/agent');
  const viewer = await connect('/viewer');
  const waiting = await nextMessage(viewer, (msg) => msg && msg.t === 'waiting');
  if (waiting.t !== 'waiting') throw new Error('viewer não ficou aguardando');

  agent.send(JSON.stringify({
    t: 'hello',
    pin: '123456',
    device: 'Teste',
    apps: [{ package: 'com.android.settings', label: 'Configurações' }],
  }));
  const intro = await nextMessage(viewer, (msg) => msg && msg.t === 'agent');
  if (intro.apps[0].package !== 'com.android.settings') throw new Error('lista de apps não chegou');
  if (JSON.stringify(intro).includes('123456')) throw new Error('o PIN vazou para o navegador');

  viewer.send(JSON.stringify({ t: 'auth', pin: '000000' }));
  const denied = await nextMessage(viewer, (msg) => msg && msg.t === 'auth_fail');
  if (denied.t !== 'auth_fail') throw new Error('PIN errado foi aceito');

  viewer.send(JSON.stringify({ t: 'auth', pin: '123456' }));
  await nextMessage(viewer, (msg) => msg && msg.t === 'auth_ok');
  viewer.send(JSON.stringify({ t: 'start', package: 'com.android.settings' }));
  const start = await nextMessage(agent, (msg) => msg && msg.t === 'start');
  if (start.package !== 'com.android.settings') throw new Error('comando não chegou ao celular');

  const packet = Buffer.from([1, 0, 0, 0, 1, 0x65]);
  agent.send(packet);
  const video = await nextMessage(viewer, (_msg, isBinary) => isBinary);
  if (!video.equals(packet)) throw new Error('vídeo não foi encaminhado');

  viewer.send(JSON.stringify({ t: 'start', package: 'com.nao.autorizado' }));
  const leaked = await new Promise((resolve) => {
    const timer = setTimeout(() => {
      agent.off('message', onMessage);
      resolve('bloqueado');
    }, 400);
    function onMessage(data, isBinary) {
      if (isBinary) return;
      const msg = JSON.parse(data.toString());
      if (msg && msg.t === 'start') {
        clearTimeout(timer);
        agent.off('message', onMessage);
        resolve(msg.package);
      }
    }
    agent.on('message', onMessage);
  });
  if (leaked !== 'bloqueado') throw new Error('app fora da lista foi encaminhado');

  agent.close();
  viewer.close();
  console.log('controlador ok');
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
} finally {
  child.kill();
  setTimeout(() => process.exit(process.exitCode || 0), 200);
}
