// A TV owns its renderer and saves. This loopback endpoint owns each connected game's engine.
import { randomUUID, timingSafeEqual } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { endianness } from 'node:os';
import { runInNewContext } from 'node:vm';
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads';
import { WebSocket, WebSocketServer } from 'ws';
import { jobThread } from '../mobile-frame-proof/job-thread.mjs';

const MAX_WIRE = 32 * 1024 * 1024;
const MAX_WORLD_PARCEL = 1024 * 1024;
const littleEndian = endianness() === 'LE';

function packInstanceMatrices(matrices) {
  const bytes = Buffer.from(matrices.buffer, matrices.byteOffset, matrices.byteLength);
  return 'f32le:' + (littleEndian ? bytes : Buffer.from(bytes).swap32()).toString('base64');
}

/** Geometry for an app that asked for it packed: element type, little-endian bytes, base64. */
function packArray(values) {
  // the arrays come from the engine's own context, where instanceof this context's types is false
  const type = { '[object Float32Array]': 'f32le', '[object Uint32Array]': 'u32le',
    '[object Uint16Array]': 'u16le' }[Object.prototype.toString.call(values)];
  if (!type) throw new Error('Only float32, uint16 and uint32 geometry is packed');
  let bytes = Buffer.from(values.buffer, values.byteOffset, values.byteLength);
  if (!littleEndian) bytes = values.BYTES_PER_ELEMENT === 2 ? Buffer.from(bytes).swap16() : Buffer.from(bytes).swap32();
  return `${type}:${bytes.toString('base64')}`;
}

/** The development host may own one explicitly configured world link on the simulation worker. */
function worldLink(address, events) {
  const socket = new WebSocket(address, { maxPayload: MAX_WORLD_PARCEL, followRedirects: false });
  let closed = false;
  socket.on('open', () => { if (!closed) events.onOpen(); });
  socket.on('message', (data, binary) => {
    if (closed) return;
    const parcel = binary ? data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength) : data.toString();
    events.onMessage(parcel);
  });
  socket.on('error', () => socket.terminate());
  socket.on('close', () => {
    if (closed) return;
    closed = true;
    events.onClose('The Ryzen connection to the shared world closed');
  });
  return {
    get ready() { return !closed && socket.readyState === WebSocket.OPEN; },
    send(parcel) {
      if (closed || socket.readyState !== WebSocket.OPEN) return;
      if (socket.bufferedAmount > MAX_WORLD_PARCEL) socket.terminate();
      else socket.send(parcel);
    },
    close() {
      closed = true;
      socket.terminate();
    },
  };
}

if (!isMainThread) {
  const { source, jobSource, sourceSha, hostedWorld } = workerData;
  const sandbox = { crypto: { randomUUID } };
  const run = (code) => runInNewContext(code, sandbox, { timeout: 60_000 });
  run(source);
  const jobs = await jobThread(jobSource);
  let opened = false;
  parentPort.on('message', (text) => {
    if (!opened) {
      const { session, options, instanceMatrixEncoding, geometryEncoding } = JSON.parse(text);
      if (typeof session !== 'string' || !session.length || session.length > 256 || !options || typeof options !== 'object') {
        throw new Error('Invalid game handshake');
      }
      sandbox.session = session;
      sandbox.options = JSON.stringify({ ...options, jobs: 'host' });
      if (hostedWorld && options.server === hostedWorld) {
        sandbox.worldLink = (address, events) => address === hostedWorld ? worldLink(address, events) : null;
      }
      if (instanceMatrixEncoding === 'f32le') sandbox.packInstances = packInstanceMatrices;
      if (geometryEncoding === 'packed') sandbox.packArray = packArray;
      run('globalThis.engine = AiWorldGameEngine.create(session, options, globalThis.worldLink, globalThis.packInstances, globalThis.packArray)');
      opened = true;
      parentPort.postMessage(JSON.stringify({ version: 1, sourceSha }));
      return;
    }
    sandbox.jobReplies = jobs.take();
    sandbox.request = text;
    const reply = JSON.parse(run('if (jobReplies) engine.deliverJobs(jobReplies); engine.request(request)'));
    jobs.send(reply.jobs);
    delete reply.jobs;
    parentPort.postMessage(JSON.stringify(reply));
  });
} else {
  const dir = new URL('../../client/flutter/assets/engine/', import.meta.url);
  const read = (name) => readFile(new URL(name, dir), 'utf8');
  const [source, jobSource, manifest, jobManifest] = await Promise.all([
    read('game.js'), read('jobs.js'), read('game-manifest.json'), read('jobs-manifest.json'),
  ]);
  const { sourceSha } = JSON.parse(manifest);
  if (!/^[a-f0-9]{40}$/.test(sourceSha) || JSON.parse(jobManifest).sourceSha !== sourceSha) {
    throw new Error('Build matching game and jobs bundles before starting the TV host');
  }
  if (!process.env.TV_GAME_TOKEN) throw new Error('TV_GAME_TOKEN is required');
  const hostedWorld = process.env.TV_GAME_WORLD;
  if (hostedWorld) {
    const url = new URL(hostedWorld);
    if ((url.protocol !== 'wss:' && (url.protocol !== 'ws:' || url.hostname !== '127.0.0.1'))
        || url.username || url.password || url.hash) {
      throw new Error('TV_GAME_WORLD must name one secure world or a loopback development world');
    }
  }
  const authorization = Buffer.from(`Bearer ${process.env.TV_GAME_TOKEN}`);
  let active = false;
  const server = new WebSocketServer({ host: '127.0.0.1', port: Number(process.env.TV_GAME_PORT ?? '8792'),
    path: '/game', maxPayload: 16 * 1024 * 1024,
    // Compressing replies costs the TV, whose one busy thread inflates every one; the link carries a
    // scene uncompressed easily. TV_GAME_DEFLATE=on compresses them again, to compare the two.
    perMessageDeflate: process.env.TV_GAME_DEFLATE === 'on' ? { zlibDeflateOptions: { level: 1 }, threshold: 1024 } : false,
    verifyClient: ({ req }) => {
      const candidate = Buffer.from(req.headers.authorization ?? '');
      return !active && candidate.length === authorization.length && timingSafeEqual(candidate, authorization);
    },
  });
  server.on('listening', () => console.log('TV game host listening on loopback'));
  server.on('connection', (socket) => {
    active = true;
    let busy = false;
    const timing = process.env.TV_GAME_TIMINGS === '1';
    const samples = new Map();
    let receivedAt = 0, reportAt = performance.now(), kind = 'open';
    const worker = new Worker(new URL(import.meta.url), { workerData: { source, jobSource, sourceSha, hostedWorld } });
    socket.on('message', (bytes, binary) => {
      if (binary || busy) { socket.close(1008, 'Expected one text request at a time'); return; }
      busy = true;
      const request = bytes.toString();
      if (timing) {
        // The host envelope's type precedes the payload, which can contain large world parcels.
        kind = request.slice(0, 512).match(/"type":"(step|parcel|action|resync|start|dispose|lifecycle)"/)?.[1] ?? 'open';
        if (kind === 'step' && request.includes('"scene":true')) kind = 'scene';
        receivedAt = performance.now();
      }
      worker.postMessage(request);
    });
    worker.on('message', (text) => {
      busy = false;
      if (socket.readyState !== WebSocket.OPEN) return;
      if (Buffer.byteLength(text) > MAX_WIRE) { socket.close(1009, 'Scene reply too large'); return; }
      if (timing) {
        const now = performance.now();
        if (!samples.has(kind)) samples.set(kind, []);
        samples.get(kind).push(now - receivedAt);
        if (now - reportAt >= 5000) {
          const stages = [...samples].map(([name, times]) => {
            times.sort((a, b) => a - b);
            return `${name}=${times.length}x/${times[times.length >> 1].toFixed(1)}ms/${times[Math.ceil(times.length * .95) - 1].toFixed(1)}ms`;
          });
          console.log(`TV_PIPELINE host ${Math.round(now - reportAt)}ms ${stages.join(' ')}`);
          reportAt = now;
          samples.clear();
        }
      }
      socket.send(text);
    });
    worker.on('error', (error) => {
      console.error(`TV game worker stopped: ${error.name}`);
      socket.close(1011, 'Game engine stopped');
    });
    socket.on('error', () => socket.terminate());
    socket.on('close', () => {
      active = false;
      void worker.terminate();
    });
  });
}
