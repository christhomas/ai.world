import type { FrameDescription, ScenePlacement } from '../core/scene';

type Node = FrameDescription['nodes'][number];

/** Where merged scenery's node ids start: far above any the scene graph hands out. */
export const SCENERY_ID_BASE = 2 ** 30;

/**
 * Static scenery for an app that draws every node with a call of its own (the TV's GLES2).
 *
 * The country stands hundreds of prop batches on the ground, one tree kind or stone kind in one
 * chunk each, and almost none of them ever changes. As nodes they cost the app a record, a place in
 * the draw order and a draw call apiece every frame. Here the batches of one kind that stand in the
 * same cell of ground are joined into one batch: the same parts, all their placements. It is still
 * a batch of instances, so its shape goes to the app once and each tree costs only where it stands,
 * but the app sees a few batches per cell instead of one per chunk and kind.
 *
 * A cell's batch is kept while the same batches, holding the same placements, fall in it, so the
 * app is sent nothing new for it. A batch whose placements change is moving scenery (a boat) and is
 * left as it was from then on, as is one some other node hangs from, so that node keeps its parent.
 */
export class SceneryMerger {
  private seen = new Map<number, readonly ScenePlacement[]>();
  private readonly moving = new Set<number>();
  private readonly cells = new Map<string, { members: readonly unknown[]; placements: ScenePlacement[] }>();
  private readonly ids = new Map<string, number>();

  constructor(private readonly cell = 32) {}

  merge(frame: FrameDescription): FrameDescription {
    const parents = new Set<number>();
    for (const node of frame.nodes) if (node.parent >= 0) parents.add(node.parent);
    const groups = new Map<string, Node[]>();
    const kept: Node[] = [];
    const remap: number[] = [];
    // only the batches in this frame are remembered, so one that leaves and comes back is not moving
    const seen = new Map<number, readonly ScenePlacement[]>();
    for (const [at, node] of frame.nodes.entries()) {
      const placements = node.placements;
      if (node.kind === 'prop-batch' && placements) {
        const before = this.seen.get(node.id);
        if (before !== undefined && before !== placements) this.moving.add(node.id);
        seen.set(node.id, placements);
      }
      const mergeable = node.kind === 'prop-batch' && !!placements?.length && node.visible && node.parent < 0
        && !parents.has(at) && !this.moving.has(node.id);
      if (!mergeable) {
        remap[at] = kept.length;
        kept.push({ ...node, parent: node.parent < 0 ? -1 : remap[node.parent] });
        continue;
      }
      const key = this.key(node, placements!);
      const group = groups.get(key);
      if (group) group.push(node); else groups.set(key, [node]);
    }
    const live = new Set<string>();
    for (const [key, members] of groups) {
      live.add(key);
      kept.push(members.length === 1 ? { ...members[0], parent: -1 } : this.joined(key, members));
    }
    for (const key of this.cells.keys()) if (!live.has(key)) this.cells.delete(key);
    this.seen = seen;
    return { ...frame, nodes: kept };
  }

  /**
   * The cell a batch's placements stand in, by their middle, and everything its two materials are
   * drawn from: its parts (shared, so compared by identity), shadows and effects. The glow's colour
   * is the daylight's, the same for every batch, so it is not part of the key.
   */
  private key(node: Node, placements: readonly ScenePlacement[]): string {
    let x = 0, z = 0;
    for (const placement of placements) { x += placement.x; z += placement.z; }
    const cx = Math.floor(x / placements.length / this.cell), cz = Math.floor(z / placements.length / this.cell);
    return `${cx},${cz}|${this.shape(node.parts)}|${this.shape(node.glowParts)}`
      + `|${node.castShadow ? 1 : 0}${node.receiveShadow ? 1 : 0}|${node.effects?.join(',') ?? 'default'}`
      + `|${node.world.join(',')}`;
  }

  private readonly shapes = new Map<unknown, number>();
  private shape(parts: unknown): number {
    if (!parts) return -1;
    let id = this.shapes.get(parts);
    if (id === undefined) { id = this.shapes.size; this.shapes.set(parts, id); }
    return id;
  }

  private joined(key: string, members: Node[]): Node {
    // the same batches in the same order, holding the same placements: the same placements array,
    // so the app's copy of this batch is unchanged
    const identity = members.map((node) => node.placements);
    let cell = this.cells.get(key);
    if (!cell || cell.members.length !== identity.length || !cell.members.every((value, i) => value === identity[i])) {
      cell = { members: identity, placements: members.flatMap((node) => [...node.placements!]) };
      this.cells.set(key, cell);
    }
    let id = this.ids.get(key);
    if (id === undefined) { id = SCENERY_ID_BASE + this.ids.size; this.ids.set(key, id); }
    const first = members[0];
    return { ...first, id, parent: -1, visible: true, placements: cell.placements };
  }
}
