// Finds respawn anchors around players and keeps an invisible marker entity on each one.
// The XRY resource pack draws the marker through walls.
import { world, system, BlockVolume } from "@minecraft/server";

const BLOCK = "minecraft:respawn_anchor", MARKER = "xry:anchor";
const RADIUS = 3, HEIGHT = 2;       // 16-block cells around each player: 48 blocks sideways, 32 up and down
const CELLS_PER_TICK = 8;
const RESCAN = 100;                 // ticks before a cell is searched again
const MAX_MARKERS = 200;

const markers = new Map();          // "dimension x y z" -> { entity, dimension, at }
const scanned = new Map();          // "dimension cx cy cz" -> tick
let queue = [];

const key = (dimension, p) => `${dimension.id} ${p.x} ${p.y} ${p.z}`;

// Halve the volume until single blocks are left; empty halves cost one call.
function* find(dimension, a, b) {
  if (!dimension.containsBlock(new BlockVolume(a, b), { includeTypes: [BLOCK] })) return;
  const axis = ["x", "y", "z"].reduce((m, k) => (b[k] - a[k] > b[m] - a[m] ? k : m));
  if (a[axis] === b[axis]) return yield a;
  const mid = Math.floor((a[axis] + b[axis]) / 2);
  yield* find(dimension, a, { ...b, [axis]: mid });
  yield* find(dimension, { ...a, [axis]: mid + 1 }, b);
}

function mark(dimension, at) {
  const id = key(dimension, at), old = markers.get(id);
  if (old?.entity.isValid || (!old && markers.size >= MAX_MARKERS)) return;
  const entity = dimension.spawnEntity(MARKER, { x: at.x + 0.5, y: at.y, z: at.z + 0.5 });
  entity.setRotation({ x: 0, y: 0 });
  markers.set(id, { entity, dimension, at });
}

function scan({ dimension, cell }) {
  const { min, max } = dimension.heightRange;
  const a = { x: cell.x * 16, y: Math.max(min, cell.y * 16), z: cell.z * 16 };
  const b = { x: a.x + 15, y: Math.min(max - 1, cell.y * 16 + 15), z: a.z + 15 };
  if (a.y > b.y) return;
  try {
    for (const at of [...find(dimension, a, b)]) mark(dimension, at);
  } catch { /* chunk not loaded yet: the next pass tries again */ }
}

function plan() {
  const now = system.currentTick, jobs = new Map();
  for (const [id, tick] of scanned) if (now - tick >= RESCAN) scanned.delete(id);
  for (const player of world.getAllPlayers()) {
    const { dimension, location: l } = player;
    const c = { x: Math.floor(l.x / 16), y: Math.floor(l.y / 16), z: Math.floor(l.z / 16) };
    for (let x = -RADIUS; x <= RADIUS; x++) for (let y = -HEIGHT; y <= HEIGHT; y++) for (let z = -RADIUS; z <= RADIUS; z++) {
      const cell = { x: c.x + x, y: c.y + y, z: c.z + z }, id = key(dimension, cell), order = x * x + y * y + z * z;
      if (!scanned.has(id) && !(jobs.get(id)?.order <= order)) jobs.set(id, { id, dimension, cell, order });
    }
  }
  queue = [...jobs.values()].sort((p, q) => q.order - p.order);     // nearest cells are popped first
}

system.runInterval(() => {
  for (let n = 0; n < CELLS_PER_TICK && queue.length; n++) {
    const job = queue.pop();
    scanned.set(job.id, system.currentTick);
    scan(job);
  }
}, 1);

system.runInterval(() => {
  plan();
  for (const [id, m] of markers) {
    let block;
    try { block = m.dimension.getBlock(m.at); } catch { /* unloaded */ }
    if (block?.typeId === BLOCK && m.entity.isValid) continue;
    if (m.entity.isValid) m.entity.remove();
    markers.delete(id);
    if (block?.typeId === BLOCK) mark(m.dimension, m.at);           // removed by a /kill or a cleanup plugin
  }
}, 20);

world.afterEvents.playerPlaceBlock.subscribe(({ block }) => {
  if (block.typeId === BLOCK) mark(block.dimension, { x: block.x, y: block.y, z: block.z });
});

// Markers saved with the world by an earlier run are replaced by fresh ones.
world.afterEvents.entityLoad.subscribe(({ entity }) => {
  if (entity.isValid && entity.typeId === MARKER && ![...markers.values()].some((m) => m.entity.id === entity.id)) entity.remove();
});
