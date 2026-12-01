import { engineClock } from './host-globals';
import {
  HOST_CONTRACT_VERSION, RequestGate, parkedInput, type HostResult, type Json, type NormalizedInput,
} from '../../shared/mobile/host-contract';
import { composeGame, type GameHandle } from '../game/compose';
import type { WorldLinkFactory } from '../game/portable-online';
import { PLAYER_ACTION_KEYS, type PlayerAction } from '../game/player-actions';
import { headlessGame, type HeadlessGame } from '../platform/headless-game';
import { savedInMemory } from '../save/memory';
import { kindOf, type SessionSave } from '../save/store';
import { joinNamed } from './named-world';
import type { WorldInvite } from '../../server/protocol';
import type { WorldKind } from '../world/countries';
import type { Vault } from '../../server/vault';
import { ScenePackets, plainArrays, type PackArray, type PackInstanceMatrices } from './scene-packet';
import { SceneryMerger } from '../render/flutter-scenery';
import { Portraits } from './portraits';
import { ParcelLink } from './parcel-link';
import { MapModels } from './map-model';
import { SEASON_NAMES, seasonOf } from '../game/seasons';
import { packView } from '../game/pack';
import { SLOTS, type EquipSlot } from '../game/items';
import { ROSTER_ORDERS, type RosterOrder } from '../game/roster-view';
import { EngineJobs } from './engine-jobs';

/** What an app asks for when it opens a game: which world, which save, and how big the picture is. */
export interface EngineOptions {
  seed: number;
  kind: WorldKind;
  /** The save slot this game is kept in. */
  slot: string;
  name?: string;
  viewport: { width: number; height: number };
  /** What the slot held, to continue from; a new game has none. */
  saved?: SessionSave;
  /** The private world's records as the app last kept them, by name; a new world has none. */
  world?: Record<string, string>;
  /** A shared world's address to join instead of the private one (#565); `start` then says `remote`. */
  server?: string;
  /**
   * A named shared world, as its server described it when the app asked for it by name: the seed,
   * the country and what it was authored with, which the save is joined to as the page joins it.
   */
  invite?: WorldInvite;
  /** Installed apps own a second native context; bare hosts may still run jobs on the step clock. */
  jobs?: 'host';
  /** The client requests the country picture when its map opens. */
  deferMapPicture?: boolean;
  /** A legacy renderer uses flat water and needs no coast samples. */
  coast?: boolean;
}

function optionsFrom(text: string): EngineOptions {
  const value = JSON.parse(text) as Partial<EngineOptions>;
  const positive = (n: unknown) => typeof n === 'number' && Number.isFinite(n) && n > 0;
  if (!value || typeof value !== 'object' || !Number.isSafeInteger(value.seed) || (value.kind !== 'road' && value.kind !== 'endless')
    || typeof value.slot !== 'string' || !value.slot || !value.viewport || !positive(value.viewport.width) || !positive(value.viewport.height)
    || (value.name !== undefined && typeof value.name !== 'string')
    || (value.jobs !== undefined && value.jobs !== 'host')
    || (value.deferMapPicture !== undefined && typeof value.deferMapPicture !== 'boolean')
    || (value.coast !== undefined && typeof value.coast !== 'boolean')
    || (value.server !== undefined && (typeof value.server !== 'string' || !/^wss?:\/\/[^\s]+$/.test(value.server)))
    || (value.world !== undefined && (typeof value.world !== 'object' || value.world === null
      || Object.values(value.world).some((text) => typeof text !== 'string')))
    // a named world is somebody's server's, and is the seed and the country that server said it is
    || (value.invite !== undefined && (typeof value.invite !== 'object' || value.invite === null || value.server === undefined
      || typeof value.invite.name !== 'string' || !value.invite.name || value.invite.seed !== value.seed
      || kindOf(value.invite.kind) !== value.kind))) {
    throw new Error('Invalid game options');
  }
  return value as EngineOptions;
}

/**
 * The private world's records, kept where the app keeps things (#564, #577).
 *
 * The world saves itself through a vault of named strings, synchronously, as it always has. Here the
 * vault starts from what the app kept last time, and everything the world writes is handed back to
 * the app in the next reply for it to keep durably: the world's own records, beside the hero's save.
 */
export class KeptWorld implements Vault {
  private readonly kept: Map<string, string>;
  private readonly changed = new Set<string>();
  constructor(records: Record<string, string> = {}) { this.kept = new Map(Object.entries(records)); }
  read(name: string): string | null { return this.kept.get(name) ?? null; }
  write(name: string, text: string): void {
    if (this.kept.get(name) === text) return;
    this.kept.set(name, text);
    this.changed.add(name);
  }
  list(prefix: string): string[] { return [...this.kept.keys()].filter((name) => name.startsWith(prefix)); }
  /** What has been written since the last time this was asked, or null if nothing has. */
  takeChanges(): Record<string, string> | null {
    if (!this.changed.size) return null;
    const changes: Record<string, string> = {};
    for (const name of this.changed) changes[name] = this.kept.get(name)!;
    this.changed.clear();
    return changes;
  }
}

/** How far a stick must lean before the hero walks: the page's stick's dead zone over its range. */
const DEAD_ZONE = 14 / 54;
const WALK_KEYS = ['w', 'a', 's', 'd'] as const;

/**
 * A stick as the keys the hero walks by: the eight sectors the page's touch stick has, so a thumb on
 * a phone and a thumb on the page are the same press. `move` is right and forward, each -1 to 1.
 */
export function walkKeysFor(move: readonly [number, number]): Set<string> {
  const [right, forward] = move;
  const held = new Set<string>();
  if (Math.hypot(right, forward) <= DEAD_ZONE) return held;
  const sector = Math.round(Math.atan2(right, forward) / (Math.PI / 4));
  if (Math.abs(sector) <= 1) held.add('w');
  if (Math.abs(sector) >= 3) held.add('s');
  if (sector >= 1 && sector <= 3) held.add('d');
  if (sector <= -1 && sector >= -3) held.add('a');
  return held;
}

const json = (value: unknown): Json => JSON.parse(JSON.stringify(value, plainArrays)) as Json;

/**
 * The whole game, as an installed app's JavaScript engine runs it (#563).
 *
 * The app makes requests in the shared host contract (`shared/mobile/host-contract.ts`) and gets a
 * reply to each; nothing happens between them, and time moves only when a step says it has. Each
 * reply carries what the game has said (the HUD, the conversation, where the hero is) and, when the
 * app asked for one with `resync` `scene`, the next scene changes: new geometry, node additions,
 * removals and changed transforms or visibility. `resync renderer` starts a full scene again.
 *
 * - `start` opens the game the options named, against the world in this engine;
 * - `step` moves time on by `dtSeconds`, with the stick, the camera turning (`look[0]`), the held
 *   buttons and any one-shot actions;
 * - `action` is a player action by name (`interact`, `attack`, `inventory`…), `choose` a row of the
 *   conversation by index, `zoom` the camera by a pinch's wheel distance (`args.by`), `nudge` a row's
 *   number (`row:1` or `row:-1`), `read` the roster or the
 *   travellers while a page shows them (`roster:<order>` or `company`, or nothing to stop), `say` a line typed into the
 *   console (`args.text`), `take` a carried thing out of the pack by id or `stow` what a slot wears
 *   (`slot:id`, refused unless the slot still wears that);
 * - `lifecycle` parks and resumes the game as the app goes to and from the background;
 * - `parcel` is what the app's socket to a shared world did: opened, a message, or closed (#565);
 * - `resync` `scene` asks for the next frame, and `renderer` says the app's renderer has forgotten
 *   everything it was sent;
 * - `dispose` saves nothing more and lets everything go.
 */
export function create(session: string, optionsText: string, worldLink?: WorldLinkFactory,
  packInstances?: PackInstanceMatrices, packArray?: PackArray, mergeScenery?: boolean):
    { request(text: string): string; deliverJobs(text: string): void } {
  const options = optionsFrom(optionsText);
  const gate = new RequestGate(session);
  const store = savedInMemory();
  const packets = new ScenePackets(undefined, undefined, packInstances, packArray);
  // an app that draws every node with a call of its own asks for still scenery a cell at a time
  const scenery = mergeScenery ? new SceneryMerger() : null;
  const portraits = new Portraits();
  const parcels = new ParcelLink();
  const world = new KeptWorld(options.world);
  const jobs = options.jobs === 'host' ? new EngineJobs(() => engineClock.now()) : null;
  let host: HeadlessGame | null = null;
  let game: GameHandle | null = null;
  let revision = 0;
  let tick = -1;
  let renderTimeMs = 0;
  let wantScene = false;
  let lastSave = '';
  let lastJournal = '';
  let lastPerf = '';
  let lastPerfAt = -Infinity;
  /**
   * The roster and the travellers are long, so each is sent only while the app's page for it is
   * open: the roster in its order.
   */
  let rosterOrder: RosterOrder | null = null;
  let readingCompany = false;
  let lastRoster = '';
  let lastCompany = '';
  let lastKin = 0;
  let mapDrawn = false;
  const mapModels = new MapModels();

  const presentation = (scene: Json | null) => {
    const shown = host!.presentation;
    const talk = host!.conversation;
    const { player, state } = host!.handles();
    const models: Record<string, Json> = {
      hud: json(shown),
      conversation: json(talk.node ? {
        speaker: talk.node.speaker, emoji: talk.node.emoji, shown: talk.shown, done: talk.done,
        page: talk.page, pages: talk.node.pages.length, choice: talk.choice, atChoices: talk.atChoices,
        choices: (talk.node.choices ?? []).map((c) => ({ label: c.label, note: c.note ?? null, adjusts: !!c.adjust })),
        waiting: talk.waiting,
        // drawn faces, by the key `models.portraits` sent them under; no face is the emoji
        face: portraits.name(talk.node.face), heroFace: portraits.name(shown.hero),
      } : null),
      pack: json(packView(state)),
      hero: json({ x: player.x, z: player.z, yaw: player.entity.yaw, hp: state.hp, maxHp: state.maxHpTotal, gold: state.inventory.gold,
        day: state.day, time: state.time, season: SEASON_NAMES[seasonOf(state.day)], playerId: state.playerId }),
      // whoever is in reach, where they stand on the screen, for the app to ring (#571)
      subject: json(host!.subject()),
    };
    if (scene) models.scene = scene;
    // the sounds the game made since the last reply, as the voices each is made of (#578)
    const sounds = host!.takeSounds();
    if (sounds.length > 0) models.sounds = json(sounds);
    // a shared world's socket: what the app is asked to open or close, and the parcels to send on it
    Object.assign(models, parcels.take());
    const faces = portraits.take();
    if (faces) models.portraits = json(faces);
    // the journal changes when an errand, a find or a tile walked does, and is sent only then
    const journal = JSON.stringify(host!.journal());
    if (journal !== lastJournal) { lastJournal = journal; models.journal = JSON.parse(journal) as Json; }
    if (rosterOrder) {
      const roster = JSON.stringify(host!.roster(rosterOrder));
      if (roster !== lastRoster) { lastRoster = roster; models.roster = JSON.parse(roster) as Json; }
    }
    if (readingCompany) {
      const company = JSON.stringify(host!.company());
      if (company !== lastCompany) { lastCompany = company; models.company = JSON.parse(company) as Json; }
    }
    // a descent the clerk has just unrolled, once each time he does: the app opens its kin page on it
    const kin = host!.kin();
    if (kin && kin.unrolled !== lastKin) { lastKin = kin.unrolled; models.kin = json({ unrolled: kin.unrolled, ...kin.view }); }
    // where the time went on this phone's engine (#559): each kind of job's runs, total and longest,
    // at most every two seconds and only when it has changed
    if (renderTimeMs - lastPerfAt >= 2000) {
      const perf = JSON.stringify({ jobs: host!.jobTimes() });
      if (perf !== lastPerf) { lastPerf = perf; lastPerfAt = renderTimeMs; models.perf = JSON.parse(perf) as Json; }
    }
    // the map: the floor underground, and the country's markers and what has been found of it
    Object.assign(models, mapModels.take(host!, state, renderTimeMs));
    // a save the game has written since the last reply, for the app to keep where it keeps things
    const saved = store.read(options.slot);
    if (saved !== undefined && saved !== lastSave) { lastSave = saved; models.save = JSON.parse(saved) as Json; }
    // and the world's own records, written since the last reply
    const records = world.takeChanges();
    if (records) models.world = records;
    return {
      revision: ++revision, tick, renderTimeMs,
      owner: talk.isOpen || shown.panel ? 'BOOK' as const : 'WORLD' as const,
      busy: talk.isOpen ? 'talking' as const : shown.panel ? 'reading' as const : null,
      models,
    };
  };

  const steer = (input: NormalizedInput) => {
    const parked = parkedInput(input);
    const walk = walkKeysFor(parked.move);
    for (const key of WALK_KEYS) {
      if (walk.has(key)) host!.input.hold(key);
      else host!.input.release(key);
    }
    if (parked.held.guard) host!.input.hold('c'); else host!.input.release('c');
    if (parked.held.run) host!.input.hold('shift'); else host!.input.release('shift');
    // two fingers twisting on the world turn the camera, as the page's twist does: by holding the
    // keys a keyboard turns it with, for as long as the hand keeps turning (`ui/twist.ts`)
    const turn = parked.look[0];
    if (turn <= -0.5) host!.input.hold('q'); else host!.input.release('q');
    if (turn >= 0.5) host!.input.hold('e'); else host!.input.release('e');
    for (const action of parked.actions) act(action);
  };

  const act = (action: string): void => {
    if (!Object.hasOwn(PLAYER_ACTION_KEYS, action)) throw new Error(`No such player action: ${action}`);
    game!.act(action as PlayerAction);
  };

  return {
    deliverJobs(text) { jobs?.deliver(text); },
    request(text) {
      const request = gate.accept(JSON.parse(text));
      const base = { version: HOST_CONTRACT_VERSION, session, sequence: request.sequence, requestId: request.id };
      const reply = (payload: HostResult['payload'], type: 'result' | 'error' = 'result') =>
        JSON.stringify({ ...({ ...base, type, payload } satisfies HostResult),
          ...(jobs ? { jobs: jobs.take() } : {}) }, plainArrays);
      try {
        if (request.type === 'start') {
          // a private world, or the shared one the options named: the app says which it expects
          if (host || request.payload.mode !== (options.server ? 'remote' : 'local') || request.payload.world !== options.slot) {
            throw new Error('This engine opens one game, in the slot and the world it was created for');
          }
          host = headlessGame({ viewport: options.viewport, coast: options.coast, clock: engineClock, now: () => engineClock.now(),
            random: Math.random, name: options.name, vault: world,
            jobs: jobs ?? undefined,
            server: options.server ? { url: options.server, link: worldLink ?? parcels.connect } : undefined });
          game = composeGame({ store, slotKey: options.slot, seed: options.seed, world: options.kind,
            saved: options.invite ? joinNamed(options.invite, options.saved) : options.saved,
            worldName: options.invite?.name }, host.platform);
          return reply({ full: true, state: presentation(null) });
        }
        if (request.type === 'dispose') {
          game?.dispose();
          jobs?.dispose();
          game = null;
          host = null;
          return reply({});
        }
        if (!host || !game) throw new Error('Start the game first');
        switch (request.type) {
          case 'step': {
            const p = request.payload;
            steer(p.input);
            tick = p.tick;
            renderTimeMs = p.renderTimeMs;
            const ms = p.dtSeconds * 1000;
            // the world and the jobs first, so what they answered is there for the frame to draw
            engineClock.advanceTo(engineClock.now() + ms);
            const capturing = wantScene || p.scene === true;
            if (capturing) host.recording.captureNext();
            host.frame(ms);
            wantScene = false;
            const frame = capturing ? host.recording.last : null;
            // the packet is serialised once, by the reply below, in this same call: copying it through
            // JSON first only doubled the most expensive part of a step on the TV host
            const shaped = frame && scenery ? scenery.merge(frame) : frame;
            const packet = shaped ? packets.packet(options.coast === false ? { ...shaped, coast: null } : shaped) : null;
            const shown = presentation(packet as unknown as Json | null);
            if (!options.deferMapPicture && !mapDrawn) {
              shown.models.mapPicture = json(host.mapPicture());
              mapDrawn = true;
            }
            return reply({ state: shown });
          }
          case 'action': {
            const { action, target } = request.payload;
            if (action === 'mapPicture') {
              const picture = json(host.mapPicture());
              mapDrawn = true;
              const shown = presentation(null);
              shown.models.mapPicture = picture;
              return reply({ state: shown });
            } else if (action === 'choose') {
              const row = Number(target);
              if (!Number.isSafeInteger(row) || !host.conversation.isOpen) throw new Error('Nothing to choose from');
              host.conversation.choose(row);
            } else if (action === 'dismissDialogue') {
              if (host.conversation.isOpen) host.conversation.close();
            } else if (action === 'nudge') {
              // `row:dir`, the − or + on a row that carries a number
              const [row, dir] = String(target).split(':').map(Number);
              if (!Number.isSafeInteger(row) || (dir !== 1 && dir !== -1) || !host.conversation.isOpen) {
                throw new Error('Nothing to change');
              }
              host.conversation.nudgeAt(row, dir);
            } else if (action === 'volume') {
              // how loud the game is, nought to one, as the page's options slider sets it
              const level = (request.payload.args as { level?: unknown } | null)?.level;
              if (typeof level !== 'number' || !Number.isFinite(level)) throw new Error('volume needs a level');
              host.setVolume(level);
            } else if (action === 'zoom') {
              // a pinch, as the wheel a page's pinch turns into: positive is out, as a wheel scrolled down
              const by = (request.payload.args as { by?: unknown } | null)?.by;
              if (typeof by !== 'number' || !Number.isFinite(by) || Math.abs(by) > 5000) throw new Error('zoom needs a wheel distance');
              host.input.wheelDelta += by;
            } else if (action === 'read') {
              // `roster:<order>` or `company` while the app's page for it is open; nothing when it closes
              const order = target?.startsWith('roster:') ? target.slice('roster:'.length) : null;
              if (target !== null && target !== 'company' && !(ROSTER_ORDERS as readonly string[]).includes(order ?? '')) {
                throw new Error(`Nothing to read called ${target}`);
              }
              rosterOrder = order as RosterOrder | null;
              readingCompany = target === 'company';
              lastRoster = '';
              lastCompany = '';
            } else if (action === 'say') {
              // a line typed into the console: the text is the action's argument
              const text = (request.payload.args as { text?: unknown } | null)?.text;
              if (typeof text !== 'string' || text.length > 500) throw new Error('say needs a line of at most 500 characters');
              host.say(text);
            } else if (action === 'take') {
              if (typeof target !== 'string') throw new Error('take needs a thing to take');
              host.pack().take(target);
            } else if (action === 'stow') {
              // `slot:id`, the slot and what the app showed worn in it. The page's rucksack is
              // redrawn the moment anything changes, so a click there stows what it shows; the app's
              // page is as old as the last reply, and a cell tapped after the slot changed stows
              // nothing rather than something the player never saw there (#562)
              const [slot, shown, ...rest] = typeof target === 'string' ? target.split(':') : [];
              if (!slot || !shown || rest.length) throw new Error('stow needs a slot and what is worn in it');
              if ((SLOTS as readonly string[]).includes(slot) && host.handles().state.equipped[slot as EquipSlot] === shown) {
                host.pack().stow(slot);
              }
            } else act(action);
            return reply({ state: presentation(null) });
          }
          case 'parcel':
            // what the app's socket to the shared world did; a stale socket's news is dropped
            parcels.deliver(request.payload);
            return reply({ state: presentation(null) });
          case 'lifecycle':
            host.setVisible(request.payload.state === 'active');
            renderTimeMs = request.payload.renderTimeMs;
            return reply({ state: presentation(null) });
          case 'resync':
            if (request.payload.reason === 'scene') wantScene = true;
            else if (request.payload.reason === 'renderer') { packets.forget(); wantScene = true; }
            else if (request.payload.reason === 'save') {
              void game.save().catch((error: unknown) => host?.presentation.toasts.push(`Could not save: ${String(error)}`));
            }
            return reply({ full: true, state: presentation(null) });
          default:
            throw new Error(`${request.type} is not something this engine does`);
        }
      } catch (error) {
        return reply({ code: 'port-failed', message: (error as Error).message }, 'error');
      }
    },
  };
}
