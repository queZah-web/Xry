// Sends each player the nearest other player in the same dimension.
// The XRY resource pack catches titles starting with PREFIX and shows them in its HUD panel.
import { world, system, EntityComponentTypes, GameMode } from "@minecraft/server";
import "./anchors.js";

const PREFIX = "xry:";          // must match PREFIX in tools/labels.py
const EVERY = 10;               // ticks between updates
const REFRESH = 200;            // resend unchanged text this often, in case the HUD was rebuilt
const HIDE_TAG = "xry_hide";    // players with this tag never appear on anyone's panel
const ARROWS = ["↑", "↗", "→", "↘", "↓", "↙", "←", "↖"];
const TITLE = { fadeInDuration: 10, stayDuration: 70, fadeOutDuration: 20 };    // vanilla defaults

const sent = new Map();

function arrow(viewer, from, to) {
  const yaw = Math.atan2(from.x - to.x, to.z - from.z) * 180 / Math.PI;
  const turn = yaw - viewer.getRotation().y;    // 0 = straight ahead, 90 = right
  return ARROWS[((Math.round(turn / 45) % 8) + 8) % 8];
}

function panel(viewer, me, others) {
  let best, bestSq = Infinity;
  for (const o of others) {
    if (o.player.id === viewer.id || o.hidden || o.dimension !== me.dimension) continue;
    const sq = (o.at.x - me.at.x) ** 2 + (o.at.y - me.at.y) ** 2 + (o.at.z - me.at.z) ** 2;
    if (sq < bestSq) [best, bestSq] = [o, sq];
  }
  if (!best) return "§7Nearest Player\n§8No one here";
  const health = Math.ceil(best.player.getComponent(EntityComponentTypes.Health)?.currentValue ?? 0);
  const dy = Math.round(best.at.y - me.at.y);
  const level = dy > 1 ? `§e▲ ${dy}m above` : dy < -1 ? `§e▼ ${-dy}m below` : "§7Same level";
  return `§7Nearest Player\n§b${best.player.name}\n§c❤ §f${health}\n`
    + `§a${arrow(viewer, me.at, best.at)} §f${Math.floor(Math.sqrt(bestSq))}m\n${level}`;
}

system.runInterval(() => {
  const all = world.getAllPlayers().filter((p) => p.isValid).map((player) => ({
    player, at: player.location, dimension: player.dimension.id,
    hidden: player.hasTag(HIDE_TAG) || player.getGameMode() === GameMode.Spectator || !!player.getEffect("invisibility"),
  }));
  for (const me of all) {
    const text = panel(me.player, me, all), last = sent.get(me.player.id);
    if (last?.text === text && system.currentTick - last.tick < REFRESH) continue;
    me.player.onScreenDisplay.setTitle(PREFIX + text, TITLE);
    sent.set(me.player.id, { text, tick: system.currentTick });
  }
}, EVERY);

world.afterEvents.playerSpawn.subscribe(({ player }) => sent.delete(player.id));
world.afterEvents.playerLeave.subscribe(({ playerId }) => sent.delete(playerId));
