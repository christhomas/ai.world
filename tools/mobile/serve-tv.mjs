// A TV owns its renderer and saves. This loopback endpoint owns each connected game's engine.
import { randomUUID, timingSafeEqual } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { runInNewContext } from 'node:vm';
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads';
import { WebSocket, WebSocketServer } from 'ws';
import { jobThread } from '../mobile-frame-proof/job-thread.mjs';

const MAX_WIRE = 32 * 1024 * 1024;

if (!isMainThread) {
  const { source, jobSource, sourceSha } = workerData;
  const sandbox = { crypto: { randomUUID } };
  const run = (code) => runInNewContext(code, sandbox, { timeout: 60_000 });
  run(source);
  const jobs = await jobThread(jobSource);
  let opened = false;
  parentPort.on('message', (text) => {
    if (!opened) {
      const { session, options } = JSON.parse(text);
      if (typeof session !== 'string' || !session.length || session.length > 256 || !options || typeof options !== 'object') {
        throw new Error('Invalid game handshake');
      }
      sandbox.session = session;
      sandbox.options = JSON.stringify({ ...options, jobs: 'host' });
      run('globalThis.engine = AiWorldGameEngine.create(session, options)');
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
  const authorization = Buffer.from(`Bearer ${process.env.TV_GAME_TOKEN}`);
  let active = false;
  const server = new WebSocketServer({ host: '127.0.0.1', port: Number(process.env.TV_GAME_PORT ?? '8792'),
    path: '/game', maxPayload: 16 * 1024 * 1024,
    perMessageDeflate: { zlibDeflateOptions: { level: 1 }, threshold: 1024 },
    verifyClient: ({ req }) => {
      const candidate = Buffer.from(req.headers.authorization ?? '');
      return !active && candidate.length === authorization.length && timingSafeEqual(candidate, authorization);
    },
  });
  server.on('listening', () => console.log('TV game host listening on loopback'));
  server.on('connection', (socket) => {
    active = true;
    let busy = false;
    const worker = new Worker(new URL(import.meta.url), { workerData: { source, jobSource, sourceSha } });
    socket.on('message', (bytes, binary) => {
      if (binary || busy) { socket.close(1008, 'Expected one text request at a time'); return; }
      busy = true;
      worker.postMessage(bytes.toString());
    });
    worker.on('message', (text) => {
      busy = false;
      if (socket.readyState !== WebSocket.OPEN) return;
      if (Buffer.byteLength(text) > MAX_WIRE) { socket.close(1009, 'Scene reply too large'); return; }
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
