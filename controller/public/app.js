const statusNode = document.querySelector('#linkStatus');
const deviceNode = document.querySelector('#device');
const pinInput = document.querySelector('#pin');
const unlockButton = document.querySelector('#unlock');
const appsSelect = document.querySelector('#apps');
const startButton = document.querySelector('#start');
const stopButton = document.querySelector('#stop');
const backButton = document.querySelector('#back');
const keyframeButton = document.querySelector('#keyframe');
const textInput = document.querySelector('#text');
const sendTextButton = document.querySelector('#sendText');
const canvas = document.querySelector('#screen');
const videoMeta = document.querySelector('#videoMeta');
const ctx = canvas.getContext('2d', { alpha: false });

const controls = [appsSelect, startButton, stopButton, backButton, keyframeButton, textInput, sendTextButton];
let socket = null;
let authed = false;
let decoder = null;
let configuredCodec = '';
let cachedSps = null;
let cachedPps = null;
let timestamp = 0;
let pointerDown = false;
let lastPoint = null;
let lastMove = 0;
let frames = 0;
let fpsStamp = performance.now();
let aspectW = 720;
let aspectH = 1280;

function setStatus(text, isError) {
  statusNode.textContent = text;
  statusNode.classList.toggle('error', Boolean(isError));
}

function setControls(enabled) {
  for (const node of controls) node.disabled = !enabled;
}

function send(message) {
  if (!socket || socket.readyState !== WebSocket.OPEN) return;
  socket.send(JSON.stringify(message));
}

function fillApps(apps) {
  const current = appsSelect.value;
  appsSelect.replaceChildren();
  if (!apps || apps.length === 0) {
    const option = document.createElement('option');
    option.value = '';
    option.textContent = 'Nenhum app marcado no celular';
    appsSelect.appendChild(option);
    return;
  }
  for (const app of apps) {
    const option = document.createElement('option');
    option.value = app.package;
    option.textContent = app.label;
    appsSelect.appendChild(option);
  }
  if (current && [...appsSelect.options].some((option) => option.value === current)) {
    appsSelect.value = current;
  }
}

function closeDecoder() {
  if (!decoder) return;
  try { decoder.close(); } catch { /* já fechado */ }
  decoder = null;
  configuredCodec = '';
}

function resetVideo() {
  closeDecoder();
  cachedSps = null;
  cachedPps = null;
  timestamp = 0;
  ctx.fillStyle = '#000';
  ctx.fillRect(0, 0, canvas.width, canvas.height);
}

function nalList(data) {
  const ranges = [];
  let i = 0;
  while (i + 3 < data.length) {
    const three = data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 1;
    const four = data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 0 && data[i + 3] === 1;
    if (three || four) {
      const header = i + (four ? 4 : 3);
      if (ranges.length) ranges[ranges.length - 1].end = i;
      ranges.push({ start: header, end: data.length });
      i = header;
    } else {
      i += 1;
    }
  }
  return ranges
    .map((range) => data.subarray(range.start, range.end))
    .filter((nal) => nal.length > 0);
}

function codecString(sps) {
  const hex = (value) => value.toString(16).padStart(2, '0').toUpperCase();
  return `avc1.${hex(sps[1])}${hex(sps[2])}${hex(sps[3])}`;
}

function avcDescription(sps, pps) {
  const body = new Uint8Array(11 + sps.length + pps.length);
  body[0] = 1;
  body[1] = sps[1];
  body[2] = sps[2];
  body[3] = sps[3];
  body[4] = 0xff;
  body[5] = 0xe1;
  body[6] = sps.length >> 8;
  body[7] = sps.length & 0xff;
  body.set(sps, 8);
  let offset = 8 + sps.length;
  body[offset++] = 1;
  body[offset++] = pps.length >> 8;
  body[offset++] = pps.length & 0xff;
  body.set(pps, offset);
  return body;
}

function ensureDecoder() {
  if (!cachedSps || !cachedPps || cachedSps.length < 4) return false;
  const codec = codecString(cachedSps);
  if (decoder && configuredCodec === codec) return true;
  closeDecoder();
  decoder = new VideoDecoder({
    output(frame) {
      if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
        canvas.width = frame.displayWidth;
        canvas.height = frame.displayHeight;
      }
      ctx.drawImage(frame, 0, 0);
      frame.close();
      frames += 1;
      const now = performance.now();
      if (now - fpsStamp >= 1000) {
        const fps = Math.round((frames * 1000) / (now - fpsStamp));
        videoMeta.textContent = `${canvas.width}×${canvas.height} · ${fps} fps`;
        frames = 0;
        fpsStamp = now;
      }
    },
    error(error) {
      closeDecoder();
      setStatus(`Falha ao decodificar: ${error.message}`, true);
    },
  });
  decoder.configure({
    codec,
    description: avcDescription(cachedSps, cachedPps),
    optimizeForLatency: true,
    hardwareAcceleration: 'prefer-hardware',
  });
  configuredCodec = codec;
  return true;
}

function lengthPrefixed(nals) {
  const kept = nals.filter((nal) => {
    const type = nal[0] & 0x1f;
    return type === 1 || type === 5;
  });
  if (kept.length === 0) return null;
  const size = kept.reduce((sum, nal) => sum + 4 + nal.length, 0);
  const out = new Uint8Array(size);
  let offset = 0;
  for (const nal of kept) {
    out[offset++] = (nal.length >>> 24) & 0xff;
    out[offset++] = (nal.length >>> 16) & 0xff;
    out[offset++] = (nal.length >>> 8) & 0xff;
    out[offset++] = nal.length & 0xff;
    out.set(nal, offset);
    offset += nal.length;
  }
  return out;
}

function handleVideo(packet) {
  if (!(packet instanceof Uint8Array) || packet.length < 5 || packet[0] !== 1) return;
  const nals = nalList(packet.subarray(1));
  let key = false;
  for (const nal of nals) {
    const type = nal[0] & 0x1f;
    if (type === 7) cachedSps = nal;
    if (type === 8) cachedPps = nal;
    if (type === 5) key = true;
  }
  if (!ensureDecoder() || !decoder || decoder.state === 'closed') return;
  const sample = lengthPrefixed(nals);
  if (!sample) return;
  if (decoder.decodeQueueSize > 12 && !key) return;
  try {
    decoder.decode(new EncodedVideoChunk({
      type: key ? 'key' : 'delta',
      timestamp,
      data: sample,
    }));
    timestamp += 33000;
  } catch (error) {
    closeDecoder();
    setStatus(`Falha ao decodificar: ${error.message}`, true);
  }
}

function rememberAspect(w, h) {
  aspectW = w;
  aspectH = h;
  if (!decoder) {
    canvas.width = w;
    canvas.height = h;
    ctx.fillStyle = '#000';
    ctx.fillRect(0, 0, w, h);
  }
}

function handleMessage(msg) {
  if (msg.t === 'waiting') {
    authed = false;
    setControls(false);
    deviceNode.textContent = 'Aguardando o celular. Inicie a sessão no aparelho.';
    setStatus('Celular desconectado', true);
    resetVideo();
    return;
  }
  if (msg.t === 'agent') {
    authed = false;
    setControls(false);
    fillApps(msg.apps);
    deviceNode.textContent = msg.device || 'Android';
    setStatus('Digite o PIN que está na tela do celular.');
    return;
  }
  if (msg.t === 'auth_ok') {
    authed = true;
    setControls(true);
    fillApps(msg.apps);
    deviceNode.textContent = msg.device || deviceNode.textContent;
    setStatus('Conectado. Escolha o app e transmita.');
    return;
  }
  if (msg.t === 'auth_fail') {
    authed = false;
    setControls(false);
    setStatus(msg.message || 'PIN incorreto.', true);
    return;
  }
  if (msg.t === 'apps') {
    fillApps(msg.apps);
    return;
  }
  if (msg.t === 'video') {
    rememberAspect(msg.w, msg.h);
    resetVideo();
    videoMeta.textContent = `${msg.w}×${msg.h}`;
    return;
  }
  if (msg.t === 'state') {
    if (msg.streaming) {
      setStatus(`Transmitindo ${msg.label || msg.package || 'app'}`);
      videoMeta.textContent = msg.label || 'Transmitindo';
    } else {
      setStatus('Nenhum app na tela remota.');
      resetVideo();
    }
    return;
  }
  if (msg.t === 'error') setStatus(msg.message || 'Erro no celular', true);
}

function connect() {
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  socket = new WebSocket(`${protocol}//${location.host}/viewer`);
  socket.binaryType = 'arraybuffer';
  socket.onopen = () => setStatus('Ligado ao controlador.');
  socket.onclose = () => {
    authed = false;
    setControls(false);
    setStatus('Ligação caiu. Recarregue a página.', true);
  };
  socket.onmessage = (event) => {
    if (typeof event.data === 'string') {
      try { handleMessage(JSON.parse(event.data)); } catch { /* ignora lixo */ }
      return;
    }
    handleVideo(new Uint8Array(event.data));
  };
}

function pointFromEvent(event) {
  const rect = canvas.getBoundingClientRect();
  const scale = Math.min(rect.width / canvas.width, rect.height / canvas.height);
  const drawnW = canvas.width * scale;
  const drawnH = canvas.height * scale;
  const offsetX = (rect.width - drawnW) / 2;
  const offsetY = (rect.height - drawnH) / 2;
  const x = (event.clientX - rect.left - offsetX) / drawnW;
  const y = (event.clientY - rect.top - offsetY) / drawnH;
  if (x < 0 || y < 0 || x > 1 || y > 1) return null;
  return { x, y };
}

function sendTouch(action, point) {
  lastPoint = point;
  send({ t: 'touch', a: action, x: point.x, y: point.y });
}

canvas.addEventListener('pointerdown', (event) => {
  if (!authed) return;
  event.preventDefault();
  canvas.focus();
  canvas.setPointerCapture(event.pointerId);
  const point = pointFromEvent(event);
  if (!point) return;
  pointerDown = true;
  sendTouch(0, point);
});

canvas.addEventListener('pointermove', (event) => {
  if (!pointerDown) return;
  const now = performance.now();
  if (now - lastMove < 16) return;
  lastMove = now;
  const point = pointFromEvent(event);
  if (point) sendTouch(2, point);
});

function endPointer(event) {
  if (!pointerDown) return;
  pointerDown = false;
  const point = pointFromEvent(event) || lastPoint;
  if (point) sendTouch(1, point);
}

canvas.addEventListener('pointerup', endPointer);
canvas.addEventListener('pointercancel', endPointer);
canvas.addEventListener('contextmenu', (event) => {
  event.preventDefault();
  if (authed) send({ t: 'key', code: 4 });
});

canvas.addEventListener('wheel', (event) => {
  if (!authed) return;
  event.preventDefault();
  const point = pointFromEvent(event);
  if (!point) return;
  const next = {
    x: point.x,
    y: Math.min(1, Math.max(0, point.y + Math.sign(event.deltaY) * 0.12)),
  };
  sendTouch(0, point);
  sendTouch(2, next);
  sendTouch(1, next);
}, { passive: false });

window.addEventListener('keydown', (event) => {
  if (!authed) return;
  const tag = document.activeElement && document.activeElement.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
  const code = androidKey(event);
  if (!code) return;
  event.preventDefault();
  if (event.repeat && code !== 67 && code < 19) return;
  send({ t: 'key', code });
});

function androidKey(event) {
  const arrows = { ArrowUp: 19, ArrowDown: 20, ArrowLeft: 21, ArrowRight: 22 };
  if (arrows[event.key]) return arrows[event.key];
  if (event.key === 'Backspace') return 67;
  if (event.key === 'Enter') return 66;
  if (event.key === 'Escape') return 4;
  if (event.key === 'Tab') return 61;
  if (event.key === ' ') return 62;
  if (/^[a-z]$/i.test(event.key)) return event.key.toUpperCase().charCodeAt(0) - 65 + 29;
  if (/^[0-9]$/.test(event.key)) return event.key === '0' ? 7 : 7 + Number(event.key);
  return 0;
}

unlockButton.addEventListener('click', () => {
  send({ t: 'auth', pin: pinInput.value.trim() });
});
pinInput.addEventListener('keydown', (event) => {
  if (event.key === 'Enter') unlockButton.click();
});
startButton.addEventListener('click', () => {
  if (!appsSelect.value) return;
  send({ t: 'start', package: appsSelect.value });
});
stopButton.addEventListener('click', () => send({ t: 'stop' }));
backButton.addEventListener('click', () => send({ t: 'key', code: 4 }));
keyframeButton.addEventListener('click', () => send({ t: 'keyframe' }));
sendTextButton.addEventListener('click', () => {
  const value = textInput.value;
  if (!value) return;
  send({ t: 'text', value });
  textInput.value = '';
});

if (!('VideoDecoder' in window)) {
  setStatus('Abra esta página no Chrome ou no Edge.', true);
} else {
  setControls(false);
  connect();
}
