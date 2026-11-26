import assert from "node:assert/strict";
import { world, system, __test as T } from "@minecraft/server";

const O = "minecraft:overworld";
// world: chunks -3..3 loaded, solid stone y -64..0, air above 0
for (let cx = -3; cx <= 3; cx++) for (let cz = -3; cz <= 3; cz++) T.loadedChunks.add(`${O}|${cx}|${cz}`);
for (let x = -48; x < 64; x++) for (let z = -48; z < 64; z++) for (let y = -64; y <= 0; y++) T.set(O, x, y, z, y < -8 ? "minecraft:deepslate" : "minecraft:stone");

// buried diamond (enclosed), exposed iron at surface, deep diamond vein of 2
T.set(O, 5, -20, 5, "minecraft:deepslate_diamond_ore");
T.set(O, 5, -21, 5, "minecraft:deepslate_diamond_ore");
T.set(O, 8, 0, 8, "minecraft:iron_ore"); // top face touches air
T.set(O, 3, -5, 3, "minecraft:coal_ore");
// cave: air pocket next to gold
T.set(O, 10, -30, 10, "minecraft:air");
T.set(O, 11, -30, 10, "minecraft:deepslate_gold_ore");

world.players.push({ dimension: T.dims[O], location: { x: 0, y: 1, z: 0 }, sendMessage: (m) => console.log("  msg:", m.replace(/§./g, "")) });

await import("../XryGuard_BP/scripts/main.js");
world.afterEvents.worldLoad.fire({});
system.afterEvents.scriptEventReceive.fire({ id: "xry:radius", message: "2", sourceEntity: world.players[0] });
T.tick(400);

assert.equal(T.get(O, 5, -20, 5), "minecraft:deepslate", "buried diamond hidden");
assert.equal(T.get(O, 5, -21, 5), "minecraft:deepslate", "vein hidden");
assert.equal(T.get(O, 3, -5, 3), "minecraft:stone", "coal hidden as stone");
assert.equal(T.get(O, 8, 0, 8), "minecraft:iron_ore", "exposed iron stays");
assert.equal(T.get(O, 11, -30, 10), "minecraft:deepslate_gold_ore", "cave gold stays");
console.log("✓ hiding works");

// player breaks block above diamond -> top diamond revealed, lower stays hidden
T.set(O, 5, -19, 5, "minecraft:air");
world.afterEvents.playerBreakBlock.fire({ block: { dimension: T.dims[O], location: { x: 5, y: -19, z: 5 } } });
assert.equal(T.get(O, 5, -20, 5), "minecraft:deepslate_diamond_ore");
assert.equal(T.get(O, 5, -21, 5), "minecraft:deepslate");
T.set(O, 5, -20, 5, "minecraft:air");
world.afterEvents.playerBreakBlock.fire({ block: { dimension: T.dims[O], location: { x: 5, y: -20, z: 5 } } });
assert.equal(T.get(O, 5, -21, 5), "minecraft:deepslate_diamond_ore");
console.log("✓ reveal on break works");

// healer: gravel-like removal without event near player
world.players[0].location = { x: 3, y: -4, z: 3 };
T.set(O, 3, -4, 3, "minecraft:air");
T.tick(80);
assert.equal(T.get(O, 3, -5, 3), "minecraft:coal_ore", "healer reveals coal");
console.log("✓ healer works");

// explosion keeps hidden blocks out of impact list
T.set(O, 20, -40, 20, "minecraft:deepslate_emerald_ore");
// already processed chunk -> manually not hidden; test with a known hidden one instead
const hiddenCount = [...T.props.entries()].filter(([k]) => k.startsWith("xry:c:")).length;
assert.ok(hiddenCount > 0);

// persistence: values saved
const raw = T.props.get("xry:c:o:0:0");
assert.ok(raw.startsWith("D|"), "chunk saved as done: " + raw.slice(0, 10));
console.log("✓ persistence ok:", hiddenCount, "chunk records");

// prescan far area with no players nearby
T.set(O, 200, -30, 200, "minecraft:deepslate_diamond_ore");
for (const [x, y, z] of [[201,-30,200],[199,-30,200],[200,-29,200],[200,-31,200],[200,-30,201],[200,-30,199]]) T.set(O, x, y, z, "minecraft:deepslate");
const far = { dimension: T.dims[O], location: { x: 200, y: 0, z: 200 }, sendMessage: (m) => console.log("  msg:", m.replace(/§./g, "")) };
system.afterEvents.scriptEventReceive.fire({ id: "xry:prescan", message: "20", sourceEntity: far });
T.tick(300);
assert.equal(T.get(O, 200, -30, 200), "minecraft:deepslate", "prescan hid far diamond");
console.log("✓ prescan works");

// reload from saved data (simulates server restart) + explosion filter
const store = await import("../XryGuard_BP/scripts/store.js");
const hider = await import("../XryGuard_BP/scripts/hider.js");
store.init();
assert.ok(hider.isHidden(O, { x: 200, y: -30, z: 200 }), "hidden survives reload");
let kept = null;
world.beforeEvents.explosion.fire({ dimension: T.dims[O],
  getImpactedBlocks: () => [{ location: { x: 200, y: -30, z: 200 } }, { location: { x: 201, y: -30, z: 200 } }],
  setImpactedBlocks: (b) => { kept = b; } });
assert.equal(kept.length, 1, "hidden ore excluded from explosion");
console.log("✓ reload + explosion ok");

// restore all
system.afterEvents.scriptEventReceive.fire({ id: "xry:restore", message: "confirm", sourceEntity: world.players[0] });
T.tick(200);
assert.equal(T.get(O, 3, -5, 3), "minecraft:coal_ore");
assert.equal(T.get(O, 200, -30, 200), "minecraft:deepslate_diamond_ore", "far diamond restored");
const left = [...T.props.keys()].filter((k) => k.startsWith("xry:c:"));
assert.equal(left.length, 0, "records cleared");
console.log("✓ restore works, ticking cmds:", T.dims[O].commands.length);
console.log("ALL TESTS PASSED");
