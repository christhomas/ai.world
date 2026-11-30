// Direct development session. Chrome runs the game in a private offscreen tab.
import { randomUUID, timingSafeEqual } from 'node:crypto';
import { createRequire } from 'node:module';
import { once } from 'node:events';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { chromium } from 'playwright';
import { WebSocket, WebSocketServer } from 'ws';

const { build, preview } = await import(createRequire(import.meta.url).resolve('vite'));
const width = 960, height = 540;
const token = process.env.TV_GAME_TOKEN;
if (!token) throw new Error('TV_GAME_TOKEN is required');
const producerPath = `/capture/${randomUUID()}`;
const pagePort = Number(process.env.TV_PAGE_PORT ?? '8795');
const port = Number(process.env.TV_VIDEO_PORT ?? '8794');
const outDir = await mkdtemp(join(tmpdir(), 'ai-world-video-page-'));
const pageConfig = { base: '/', logLevel: 'error', build: { outDir, emptyOutDir: true, sourcemap: false } };
await build(pageConfig);
const app = await preview({ ...pageConfig, preview: { host: '127.0.0.1', port: pagePort, strictPort: true } });

let browser;
let viewer = null;
let producer = null;
let page;
const held = new Set();
let inputQueue = Promise.resolve();
const moves = ['w', 's', 'a', 'd', 'q', 'e', 'c', 'Shift'];
const actions = new Map([['interact', 'Enter'], ['attack', 'x'], ['pack', 'i'], ['map', 'm'], ['options', 'o']]);
const authorization = Buffer.from(`Bearer ${token}`);
const listener = new WebSocketServer({ host: '127.0.0.1', port, maxPayload: 2 * 1024 * 1024,
  verifyClient: ({ req }) => {
    if (req.url === producerPath) return viewer !== null && producer === null;
    if (req.url !== '/video' || viewer !== null) return false;
    const sent = Buffer.from(req.headers.authorization ?? '');
    return sent.length === authorization.length && timingSafeEqual(sent, authorization);
  },
});

function setInput(socket, update) {
  const { move, look, held: buttons, actions: taps } = update ?? {};
  if (!Array.isArray(move) || !Array.isArray(look) || !Array.isArray(taps) || taps.length > 8) return;
  const [x, z] = move;
  const turn = look[0];
  const next = [z > .26, z < -.26, x < -.26, x > .26, turn < -.5, turn > .5, buttons?.guard === true, buttons?.run === true];
  inputQueue = inputQueue.then(async () => {
    if (viewer !== socket || !page) return;
    for (const [i, key] of moves.entries()) {
      if (next[i] && !held.has(key)) { held.add(key); await page.keyboard.down(key); }
      else if (!next[i] && held.delete(key)) await page.keyboard.up(key);
    }
    for (const tap of taps) {
      const key = actions.get(tap);
      if (key) await page.keyboard.press(key);
    }
  }).catch(() => socket.close(1011));
}

async function startCapture() {
  browser = await chromium.launch({
    headless: true,
    ...(process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : { channel: 'chromium' }),
    args: ['--use-gl=angle', '--use-angle=vulkan', '--enable-features=Vulkan', '--disable-vulkan-surface',
      '--disable-software-rasterizer', '--enable-gpu', '--disable-gpu-sandbox', '--ozone-platform=headless',
      '--allow-http-screen-capture', '--enable-usermedia-screen-capturing',
      '--auto-select-tab-capture-source-by-title=AI World'],
  });
  page = await browser.newPage({ viewport: { width, height }, deviceScaleFactor: 1 });
  // Keep shadows at a smaller map size so moving the camera has room to meet the stream cadence.
  await page.addInitScript(() => localStorage.setItem('ai.world/quality', 'medium'));
  page.on('pageerror', (error) => console.error(`Offscreen game: ${error.message}`));
  await page.goto(`http://127.0.0.1:${pagePort}/?world=road&seed=3`, {
    waitUntil: 'domcontentloaded', timeout: 65_000,
  });
  await page.waitForFunction(() => document.querySelector('#gameContainer canvas') && document.querySelector('#loading').style.display === 'none',
    null, { timeout: 65_000 });
  await page.addStyleTag({ content: 'html { filter: saturate(1.18) contrast(1.06); }' });
  console.log('The offscreen game is drawing');
  const cdp = await page.context().newCDPSession(page);
  const endpoint = `ws://127.0.0.1:${port}${producerPath}`;
  const reply = await cdp.send('Runtime.evaluate', {
    awaitPromise: true, userGesture: true, returnByValue: true,
    expression: `(async (endpoint) => {
      const capture = await navigator.mediaDevices.getDisplayMedia({preferCurrentTab:true, audio:false,
        video:{displaySurface:'browser',width:innerWidth,height:innerHeight,frameRate:{ideal:38,max:38}}});
      const track = capture.getVideoTracks()[0];
      if (track.getSettings().displaySurface !== 'browser') {
        track.stop();
        throw Error('Only the game tab can be captured');
      }
      const socket = new WebSocket(endpoint);
      await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
      const reader = new MediaStreamTrackProcessor({track}).readable.getReader();
      const encoder = new VideoEncoder({output(chunk){
        if (socket.readyState !== WebSocket.OPEN) return;
        const bytes = new Uint8Array(chunk.byteLength);
        chunk.copyTo(bytes);
        socket.send(bytes);
      }, error(){socket.close();}});
      encoder.configure({codec:'avc1.42001f',width:innerWidth,height:innerHeight,framerate:38,bitrate:2500000,
        avc:{format:'annexb'},latencyMode:'realtime'});
      let sent = 0;
      (async () => {
        try {
          while (socket.readyState === WebSocket.OPEN) {
            const {value,done} = await reader.read();
            if (done) break;
            if (encoder.encodeQueueSize < 3 && socket.bufferedAmount < 524288) {
              encoder.encode(value,{keyFrame:sent++%38===0});
            }
            value.close();
          }
        } finally {
          track.stop();
          if (encoder.state !== 'closed') encoder.close();
          socket.close();
        }
      })().catch(() => socket.close());
      return true;
    })(${JSON.stringify(endpoint)})`,
  });
  if (reply.result.value !== true) throw new Error('Offscreen tab capture did not start');
}

listener.on('connection', (socket, request) => {
  if (request.url === producerPath) {
    producer = socket;
    viewer.send(JSON.stringify({ width, height }));
    socket.on('message', (bytes, binary) => {
      if (!binary || viewer?.readyState !== WebSocket.OPEN) return;
      if (viewer.bufferedAmount > 1_048_576) { viewer.close(1011, 'Video fell behind'); return; }
      viewer.send(bytes, { binary: true });
    });
    socket.on('close', () => { producer = null; viewer?.close(1011, 'Video capture stopped'); });
  } else {
    viewer = socket;
    socket.on('message', (bytes, binary) => {
      if (binary || bytes.length > 4096) return;
      try { setInput(socket, JSON.parse(bytes.toString()).input); } catch { socket.close(1008); }
    });
    socket.on('close', () => {
      inputQueue = inputQueue.then(async () => {
        if (page) for (const key of held) await page.keyboard.up(key);
        held.clear();
      }).catch(() => {});
      viewer = null;
      producer?.close();
      void browser?.close();
    });
    void startCapture().catch((error) => {
      console.error(`TV video startup failed: ${error.message}`);
      socket.close(1011, 'Video could not start');
    });
  }
  socket.on('error', () => socket.terminate());
});
await once(listener, 'listening');
console.log('TV H.264 host is listening on loopback');

async function close() {
  for (const socket of listener.clients) socket.terminate();
  listener.close();
  await browser?.close();
  await app.close();
  await rm(outDir, { recursive: true, force: true });
}
process.once('SIGTERM', () => void close());
process.once('SIGINT', () => void close());
