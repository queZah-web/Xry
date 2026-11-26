// Minimal fake of @minecraft/server for offline tests.
const blocks = new Map(); // "dim|x|y|z" -> typeId
const loadedChunks = new Set(); // "dim|cx|cz"
const props = new Map();
const intervals = [];
const timeouts = [];
let tick = 0;
const k = (d, x, y, z) => `${d}|${x}|${y}|${z}`;
const mkEvent = () => { const subs = []; return { subs, subscribe(f) { subs.push(f); return f; }, fire(e) { for (const f of subs) f(e); } }; };

export class BlockPermutation {
  constructor(type) { this.type = { id: type }; }
  static resolve(id) { return new BlockPermutation(id); }
}
export class BlockVolume {
  constructor(from, to) { this.from = from; this.to = to; }
}
class Block {
  constructor(dim, loc) { this.dimension = dim; this.location = loc; }
  get typeId() { return blocks.get(k(this.dimension.id, this.location.x, this.location.y, this.location.z)) ?? "minecraft:air"; }
  get permutation() { return new BlockPermutation(this.typeId); }
  setType(id) { blocks.set(k(this.dimension.id, this.location.x, this.location.y, this.location.z), id); }
  setPermutation(p) { this.setType(p.type.id); }
}
class Dimension {
  constructor(id) { this.id = id; this.commands = []; }
  loaded(x, z) { return loadedChunks.has(`${this.id}|${Math.floor(x / 16)}|${Math.floor(z / 16)}`); }
  getBlock(loc) {
    if (!this.loaded(loc.x, loc.z)) throw new Error("LocationInUnloadedChunkError");
    return new Block(this, { x: loc.x, y: loc.y, z: loc.z });
  }
  getBlocks(vol, filter) {
    const out = [];
    for (let x = vol.from.x; x <= vol.to.x; x++) for (let y = vol.from.y; y <= vol.to.y; y++) for (let z = vol.from.z; z <= vol.to.z; z++) {
      if (!this.loaded(x, z)) throw new Error("unloaded");
      const t = blocks.get(k(this.id, x, y, z)) ?? "minecraft:air";
      if (filter.includeTypes.includes(t)) out.push({ x, y, z });
    }
    return { getBlockLocationIterator: () => out[Symbol.iterator]() };
  }
  runCommand(c) {
    this.commands.push(c);
    const m = c.match(/^tickingarea add (-?\d+) -?\d+ (-?\d+) (-?\d+) -?\d+ (-?\d+)/);
    if (m) {
      const [x0, z0, x1, z1] = m.slice(1).map(Number);
      for (let cx = Math.floor(x0 / 16); cx <= Math.floor(x1 / 16); cx++)
        for (let cz = Math.floor(z0 / 16); cz <= Math.floor(z1 / 16); cz++) loadedChunks.add(`${this.id}|${cx}|${cz}`);
    }
  }
}
const dims = { "minecraft:overworld": new Dimension("minecraft:overworld"), "minecraft:nether": new Dimension("minecraft:nether") };
export const world = {
  players: [],
  getDimension: (id) => dims[id],
  getAllPlayers() { return this.players; },
  getDynamicPropertyIds: () => [...props.keys()],
  getDynamicProperty: (key) => props.get(key),
  setDynamicProperty: (key, v) => { if (v === undefined) props.delete(key); else props.set(key, v); },
  afterEvents: { worldLoad: mkEvent(), playerBreakBlock: mkEvent(), blockExplode: mkEvent(), pistonActivate: mkEvent() },
  beforeEvents: { playerBreakBlock: mkEvent(), explosion: mkEvent() },
};
export const system = {
  get currentTick() { return tick; },
  runInterval(f, n = 1) { intervals.push({ f, n }); },
  runTimeout(f, n = 1) { timeouts.push({ f, at: tick + n }); },
  run(f) { timeouts.push({ f, at: tick + 1 }); },
  afterEvents: { scriptEventReceive: mkEvent() },
};
export const __test = {
  blocks, loadedChunks, props, dims,
  set(d, x, y, z, t) { blocks.set(k(d, x, y, z), t); },
  get(d, x, y, z) { return blocks.get(k(d, x, y, z)) ?? "minecraft:air"; },
  tick(n = 1) {
    for (let i = 0; i < n; i++) {
      tick++;
      for (const t of timeouts.splice(0)) { if (t.at <= tick) t.f(); else timeouts.push(t); }
      for (const iv of intervals) if (tick % iv.n === 0) iv.f();
    }
  },
  reset() { intervals.length = 0; timeouts.length = 0; },
};
