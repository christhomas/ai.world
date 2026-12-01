import { describe, expect, it } from 'vitest';
import type { FrameDescription, ScenePlacement } from '../core/scene';
import { SCENERY_ID_BASE, SceneryMerger } from './flutter-scenery';

type Node = FrameDescription['nodes'][number];
const identity = [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1];
const tree = [{ shape: 'box', size: [1, 2, 1], colour: 0x336633 }] as unknown as NonNullable<Node['parts']>;
const batch = (id: number, placements: ScenePlacement[], overrides: Partial<Node> = {}): Node => ({
  id, parent: -1, kind: 'prop-batch', world: [...identity], visible: true, castShadow: true, receiveShadow: true,
  parts: tree, placements, ...overrides,
});
const at = (x: number, z: number): ScenePlacement => ({ x, y: 0, z, rot: 0 });
const frame = (nodes: Node[]): FrameDescription => ({
  camera: { projection: [...identity], world: [...identity], orthographic: true },
  background: 0, fog: null, renderTimeMs: 0, nodes,
});

describe('still scenery joined a cell at a time', () => {
  it('joins batches of one kind in one cell, keeping every placement and the joined array', () => {
    const merger = new SceneryMerger(32);
    const a = [at(1, 1), at(2, 2)], b = [at(10, 10)], far = [at(100, 100)];
    const nodes = [batch(1, a), batch(2, b), batch(3, far)];
    const first = merger.merge(frame(nodes)).nodes;
    const joined = first.find((node) => node.id >= SCENERY_ID_BASE)!;
    expect(joined.placements).toEqual([...a, ...b]);
    expect(first.map((node) => node.id).sort()).toEqual([3, joined.id].sort());
    // nothing changed: the same node, the same placements array, so nothing new goes to the app
    const again = merger.merge(frame(nodes)).nodes.find((node) => node.id === joined.id)!;
    expect(again.placements).toBe(joined.placements);
  });

  it('leaves a batch alone once it moves, and one another node hangs from', () => {
    const merger = new SceneryMerger(32);
    const boat = batch(1, [at(1, 1)]);
    merger.merge(frame([boat, batch(2, [at(2, 2)])]));
    const moved = merger.merge(frame([{ ...boat, placements: [at(3, 3)] }, batch(2, [at(2, 2)])])).nodes;
    expect(moved.map((node) => node.id).sort()).toEqual([1, 2]);
    const parent = batch(5, [at(1, 1)]);
    const child: Node = { id: 6, parent: 0, kind: 'group', world: [...identity], visible: true, castShadow: false, receiveShadow: false };
    const hung = merger.merge(frame([parent, child, batch(7, [at(2, 2)])])).nodes;
    expect(hung.find((node) => node.id === 6)!.parent).toBe(hung.findIndex((node) => node.id === 5));
  });
});
