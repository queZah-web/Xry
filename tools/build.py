#!/usr/bin/env python3
"""Builds the XRY Mob ESP resource pack from Mojang's bedrock-samples.

  git clone --depth 1 -b v1.26.70.3 https://github.com/Mojang/bedrock-samples samples
  python3 tools/build.py samples

How it sees through walls. Each mob is drawn in two passes:
  1. depth pass: material with depthFunc=Always, so it ignores walls and writes
     the mob's own depth over the wall's.
  2. the normal vanilla pass, which now wins the depth test, so the mob has
     correct texturing and self-occlusion instead of looking inside-out.
A 3D box and segmented health pillars are then drawn on top.
"""
import copy, glob, json, math, os, re, shutil, struct, sys, zipfile, zlib

import containers

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT, DIST = os.path.join(ROOT, "pack"), os.path.join(ROOT, "dist")
VERSION, ENGINE = [1, 2, 0], [1, 26, 70]
UUIDS = "7c0f4b1e-5a0d-4d39-9f5e-2b8c61d7a401", "e3a9d6f2-18c7-4b62-8d14-90f5b7c3e602"

CATEGORY = {}
for cat, names in {
    "boss": "warden wither ender_dragon elder_guardian ravager evocation_illager",
    "creeper": "creeper",
    "hostile": "blaze bogged breeze cave_spider creaking drowned endermite ghast guardian hoglin husk "
               "magma_cube parched phantom piglin_brute pillager shulker silverfish skeleton slime spider stray "
               "vex vindicator witch wither_skeleton zoglin zombie zombie_nautilus zombie_villager zombie_villager_v2 camel_husk",
    "neutral": "enderman piglin zombie_pigman",
    # only shown by the "all" subpack
    "passive": "allay armadillo axolotl bat bee camel cat chicken cod copper_golem cow dolphin donkey fox frog "
               "glow_squid goat happy_ghast horse iron_golem llama mooshroom mule nautilus ocelot panda parrot pig "
               "polar_bear pufferfish rabbit salmon sheep skeleton_horse sniffer snow_golem squid strider sulfur_cube "
               "tadpole trader_llama tropicalfish turtle villager villager_v2 wandering_trader wolf zombie_horse",
}.items():
    for n in names.split():
        CATEGORY["minecraft:" + n] = cat

COLORS = {"boss": (255, 40, 220), "creeper": (120, 255, 40), "hostile": (255, 40, 50),
          "neutral": (255, 170, 20), "passive": (40, 200, 255), "player": (255, 255, 255)}
HP = {"high": (60, 255, 90), "mid": (255, 220, 40), "low": (255, 60, 40), "back": (12, 12, 18)}
SEGMENTS = 10

# Translucent shells around a mob: drawn once, ignoring walls (no double blending).
SHELL = {"slime_outer", "sulfur_cube_outer", "charged_creeper", "wither_boss_armor", "guardian_ghost", "breeze_wind"}
# Layers lying on the body: vanilla draw is enough once the body owns the depth.
LAYER = {"breeze_eyes", "creaking_eyes", "warden_bioluminescent_layer", "copper_golem_eyes", "villager_v2_masked",
         "zombie_villager_v2_masked"}
# Mobs whose animations move them away from the bind pose: model-space box, by hand.
POSED = {"geometry.humanoid.custom": ((-8, 0, -4), (8, 32, 4)),
         "geometry.phantom": ((-23, -3, -13), (22, 11, 14)), "geometry.blaze": ((-10, 0, -10), (10, 29, 10)),
         "geometry.enderman.v1.8": ((-4, 0, -4), (4, 45, 4)), "geometry.enderman": ((-4, 0, -4), (4, 45, 4)),
         "geometry.breeze": ((-8, 0, -8), (8, 29, 8)), "geometry.dragon": ((-72, 0, -72), (72, 64, 72)),
         "geometry.squid": ((-7, -17, -5), (7, 16, 9)), "geometry.squid.baby": ((-4, -7, -4), (4, 9, 6))}
UNTOUCHED = {"controller.render.ender_dragon_death_pre_pass", "controller.render.ender_dragon_death_main_pass"}


def load(path):
    s = open(path, encoding="utf-8-sig").read()
    s = re.sub(r'("(?:\\.|[^"\\])*")|//[^\n]*|/\*.*?\*/', lambda m: m[1] or "", s, flags=re.S)
    return json.loads(re.sub(r",(\s*[}\]])", r"\1", s))


def save(rel, data):
    path = os.path.join(OUT, rel)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
        f.write("\n")


def png(rel, size, pixel):
    raw = b"".join(b"\0" + b"".join(bytes(pixel(x, y)) for x in range(size)) for y in range(size))
    chunk = lambda t, d: struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d))
    path = os.path.join(OUT, rel)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))


# ---------------------------------------------------------------- geometry
def load_geometry(rp):
    geo = {}
    for f in glob.glob(rp + "/models/**/*.json", recursive=True):
        d = load(f)
        for g in d.get("minecraft:geometry", []):
            geo[g["description"]["identifier"]] = (g.get("bones", []), None)
        for k, v in d.items():
            if k.startswith("geometry."):
                name, _, parent = k.partition(":")
                geo.setdefault(name, (v.get("bones", []), parent or None))
    return geo


def bones_of(geo, name):
    bones, parent = geo[name]
    merged = {b["name"].lower(): b for b in bones_of(geo, parent)} if parent else {}
    for b in bones:
        merged[b["name"].lower()] = {**merged.get(b["name"].lower(), {}), **b}
    return list(merged.values())


def rotate(p, pivot, r):
    x, y, z = (p[i] - pivot[i] for i in range(3))
    a, b, c = (math.radians(v) for v in (-r[0], -r[1], r[2]))
    y, z = y * math.cos(a) - z * math.sin(a), y * math.sin(a) + z * math.cos(a)
    x, z = x * math.cos(b) + z * math.sin(b), -x * math.sin(b) + z * math.cos(b)
    x, y = x * math.cos(c) - y * math.sin(c), x * math.sin(c) + y * math.cos(c)
    return x + pivot[0], y + pivot[1], z + pivot[2]


def bounds(geo, name):
    if name in POSED:
        return POSED[name]
    bones = {b["name"].lower(): b for b in bones_of(geo, name)}
    pts = []
    for b in bones.values():
        if b.get("neverRender"):
            continue
        for c in b.get("cubes", []):
            if not all(k in c for k in ("origin", "size")):
                continue
            o, s, i = c["origin"], c["size"], c.get("inflate", b.get("inflate", 0))
            for n in range(8):
                p = tuple(o[k] - i + (s[k] + 2 * i) * (n >> k & 1) for k in range(3))
                if "rotation" in c:
                    p = rotate(p, c.get("pivot", [o[k] + s[k] / 2 for k in range(3)]), c["rotation"])
                # bind_pose_rotation turns only the bone's own cubes; rotation is inherited by children.
                if "bind_pose_rotation" in b:
                    p = rotate(p, b.get("pivot", [0, 0, 0]), b["bind_pose_rotation"])
                q = b
                while q:
                    if "rotation" in q:
                        p = rotate(p, q.get("pivot", [0, 0, 0]), q["rotation"])
                    q = bones.get(q.get("parent", "").lower())
                pts.append(p)
    lo, hi = ([fn(p[k] for p in pts) for k in range(3)] for fn in (min, max))
    if -6 <= lo[1] <= 8 and hi[1] > 10:  # standing mobs: rest the box on the ground
        lo[1] = 0
    return lo, hi


def box_geometry(name, lo, hi, root=False):
    pad = 1.0
    x0, y0, z0 = (v - pad for v in lo)
    x1, y1, z1 = (v + pad for v in hi)
    w, h, d = x1 - x0, y1 - y0, z1 - z0
    t = min(3.0, max(0.5, 0.03 * max(w, h, d)))
    face = {s: {"uv": [0, 0], "uv_size": [1, 1]} for s in ("north", "south", "east", "west", "up", "down")}
    cube = lambda o, s: {"origin": [round(v, 3) for v in o], "size": [round(v, 3) for v in s], "uv": face}
    frame, back, segs = [], [], [[] for _ in range(SEGMENTS)]
    for y in (y0, y1 - t):
        frame += [cube((x0, y, z), (w, t, t)) for z in (z0, z1 - t)]
        frame += [cube((x, y, z0 + t), (t, t, d - 2 * t)) for x in (x0, x1 - t)]
    col, step = h - 2 * t, (h - 2 * t) / SEGMENTS
    for x in (x0, x1 - t):
        for z in (z0, z1 - t):
            back.append(cube((x + t * .3, y0 + t, z + t * .3), (t * .4, col, t * .4)))
            for i in range(SEGMENTS):
                segs[i].append(cube((x, y0 + t + i * step + step * .1, z), (t, step * .8, t)))
    size = math.ceil(max(w, d) / 16) + 1
    desc = lambda n: {"identifier": n, "texture_width": 16, "texture_height": 16, "visible_bounds_width": size,
                      "visible_bounds_height": math.ceil(h / 16) + 1,
                      "visible_bounds_offset": [0, round((y0 + y1) / 32, 3), 0]}
    # A bone named root picks up the player's swimming, crawling and sleeping animations.
    base = [{"name": "root", "pivot": [0, 0, 0]}] if root else []
    bone = lambda n, c: {"name": n, **({"parent": "root"} if root else {}), "pivot": [0, 0, 0], "cubes": c}
    return [{"description": desc(name), "bones": base + [bone("esp_frame", frame), bone("esp_back", back)]},
            {"description": desc(name + ".hp"), "bones": base + [bone(f"esp_hp_{i}", s) for i, s in enumerate(segs)]}]


# ---------------------------------------------------------------- render controllers
def rewrite(node, fn):
    if isinstance(node, dict):
        return {k: rewrite(v, fn) for k, v in node.items()}
    if isinstance(node, list):
        return [rewrite(v, fn) for v in node]
    return fn(node) if isinstance(node, str) else node


def with_materials(rc, fn):
    """Clone rc, passing every Material.x key through fn."""
    rc = copy.deepcopy(rc)
    sub = lambda s: re.sub(r"\bMaterial\.(\w+)", lambda m: "Material." + fn(m[1]), s)
    rc["materials"] = rewrite(rc["materials"], sub)
    if "materials" in rc.get("arrays", {}):
        rc["arrays"]["materials"] = rewrite(rc["arrays"]["materials"], sub)
    return rc


def used_materials(rc):
    text = json.dumps([rc["materials"], rc.get("arrays", {}).get("materials", {})])
    return set(re.findall(r"\bMaterial\.(\w+)", text))


class Builder:
    def __init__(self, samples):
        self.rp = os.path.join(samples, "resource_pack")
        self.geo = load_geometry(self.rp)
        self.vanilla_rc, self.rc, self.materials, self.boxes = {}, {}, {}, {}
        for f in glob.glob(self.rp + "/render_controllers/**/*.json", recursive=True):
            self.vanilla_rc.update(load(f)["render_controllers"])
        # Referenced by iron_golem.entity.json but absent from the samples; the plain default controller.
        self.vanilla_rc.setdefault("controller.render.iron_golem", self.vanilla_rc["controller.render.default"])
        for rc in self.vanilla_rc.values():  # iron_golem_cracks lists no material
            rc.setdefault("materials", [{"*": "Material.default"}])

    def entity(self, doc, cat, mode, boxes):
        doc = copy.deepcopy(doc)
        d = doc["minecraft:client_entity"]["description"]
        mats, first, second = dict(d["materials"]), [], []

        def material(key):
            base = mats[key]
            self.materials[f"esp_{base}:{base}"] = {"depthFunc": "Always"}
            d["materials"]["esp_" + key] = "esp_" + base
            return "esp_" + key

        for entry in d["render_controllers"]:
            name, cond = (entry, None) if isinstance(entry, str) else next(iter(entry.items()))
            ref = lambda n: n if cond is None else {n: cond}
            if name in UNTOUCHED:
                second.append(entry)
                continue
            rc, short = self.vanilla_rc[name], name.replace("controller.render.", "")
            keys = {k.lower(): k for k in mats}
            real = {keys[k.lower()] for k in used_materials(rc)}
            solid = [k for k in real if mats[k] not in SHELL | LAYER]
            if mode == "solid" and solid:
                n = f"controller.render.esp.depth.{short}"
                # A ghost/shell state sharing this controller is swapped too; it is Always either way.
                self.rc[n] = {**with_materials(rc, lambda k: material(keys[k.lower()])), "ignore_lighting": True}
                first.append(ref(n))
            if mode == "chams" and solid:
                n = f"controller.render.esp.chams.{cat}.{short}"
                r, g, b = (round(v / 255, 3) for v in COLORS[cat])
                self.rc[n] = {**with_materials(rc, lambda k: "esp_chams"), "ignore_lighting": True,
                              "overlay_color": {"r": r, "g": g, "b": b, "a": 0.8}}
                d["materials"]["esp_chams"] = "esp_chams"
                first.append(ref(n))
            n = f"controller.render.esp.main.{short}"
            shells = {k for k in real if mats[k] in SHELL}
            self.rc[n] = {**with_materials(rc, lambda k: material(keys[k.lower()]) if keys[k.lower()] in shells else k),
                          "ignore_lighting": True}
            second.append(ref(n))
        # The flat colour must sit over the mob; the depth pass must come before it.
        d["render_controllers"] = first + second if mode == "solid" else second + first

        if boxes:
            shell = d["geometry"].get("armor") if cat == "hostile" and "outer" in mats else None  # slime
            volume = lambda g: math.prod(b - a for a, b in zip(*bounds(self.geo, g)))
            ages = {"": d["geometry"].get("default") or max(d["geometry"].values(), key=volume)}
            if shell:
                ages[""] = shell
            if "baby" in d["geometry"]:
                ages["_baby"] = d["geometry"]["baby"]
            self.add_box(d, cat, ages)
            d["render_controllers"] += d.pop("esp_boxes")
        return doc

    def player(self, doc, mode, boxes):
        """Only other players change: hands, own body, inventory doll and map icons stay vanilla.
        Invisible players and spectators stay hidden."""
        doc = copy.deepcopy(doc)
        d = doc["minecraft:client_entity"]["description"]
        third = "controller.render.player.third_person"
        rc, out = self.vanilla_rc[third], []
        others = "!query.is_local_player && !query.is_in_ui"
        for entry in d["render_controllers"]:
            (name, cond), = entry.items()
            if name != third:
                out.append(entry)
                continue
            seen = f"{cond} && {others} && !query.is_invisible"
            main = "controller.render.esp.main.player"
            self.rc[main] = {**copy.deepcopy(rc), "ignore_lighting": True}
            # The complement of `seen`, so exactly one of the two draws the body.
            out += [{name: f"{cond} && !({others} && !query.is_invisible)"}]
            if mode == "solid":
                base = d["materials"]["default"]
                self.materials[f"esp_{base}:{base}"] = {"depthFunc": "Always"}
                d["materials"]["esp_default"] = "esp_" + base
                self.rc["controller.render.esp.depth.player"] = {
                    **with_materials(rc, lambda k: "esp_" + k), "ignore_lighting": True}
                out += [{"controller.render.esp.depth.player": seen}, {main: seen}]
            else:
                red, green, blue = (round(v / 255, 3) for v in COLORS["player"])
                d["materials"]["esp_chams"] = "esp_chams"
                self.rc["controller.render.esp.chams.player"] = {
                    **with_materials(rc, lambda k: "esp_chams"), "ignore_lighting": True,
                    "overlay_color": {"r": red, "g": green, "b": blue, "a": 0.6}}
                out += [{main: seen}, {"controller.render.esp.chams.player": seen}]
            if boxes:
                self.add_box(d, "player", {"": d["geometry"]["default"]}, seen)
                out += d.pop("esp_boxes")
        d["render_controllers"] = out
        return doc

    def add_box(self, d, cat, ages, cond=None):
        for age, g in ages.items():
            name = "geometry.esp." + g.replace("geometry.", "")
            self.boxes[name] = box_geometry(name, *bounds(self.geo, g), root=cat == "player")
            d["geometry"]["esp_box" + age], d["geometry"]["esp_hp" + age] = name, name + ".hp"
        d["materials"]["esp_box"] = "esp_box"
        d["textures"]["esp_box"] = f"textures/esp/{cat}"
        for k in HP:
            d["textures"]["esp_hp_" + k] = f"textures/esp/hp_{k}"
        kind = "aged" if len(ages) == 2 else "single"
        names = [f"controller.render.esp.box.{kind}", f"controller.render.esp.hp.{kind}"]
        d["esp_boxes"] = names if cond is None else [{n: cond} for n in names]

    def overlay_controllers(self):
        ratio = "(query.max_health > 0.0 ? query.health / query.max_health : 1.0)"
        for kind in ("single", "aged"):
            pick = lambda g: f"query.is_baby ? Geometry.{g}_baby : Geometry.{g}" if kind == "aged" else f"Geometry.{g}"
            self.rc[f"controller.render.esp.box.{kind}"] = {
                "geometry": pick("esp_box"), "materials": [{"*": "Material.esp_box"}],
                "textures": ["Texture.esp_box"], "part_visibility": [{"*": "query.is_alive"}], "ignore_lighting": True}
            self.rc[f"controller.render.esp.hp.{kind}"] = {
                "geometry": pick("esp_hp"), "materials": [{"*": "Material.esp_box"}],
                "textures": [f"{ratio} > 0.6 ? Texture.esp_hp_high : ({ratio} > 0.3 ? Texture.esp_hp_mid : Texture.esp_hp_low)"],
                "part_visibility": [{f"esp_hp_{i}": f"query.is_alive && {ratio} > {i / SEGMENTS}"} for i in range(SEGMENTS)],
                "ignore_lighting": True}

    def run(self):
        shutil.rmtree(OUT, ignore_errors=True)
        docs, found = {}, set()
        for f in sorted(glob.glob(self.rp + "/entity/*.json")):
            doc = load(f)
            i = doc["minecraft:client_entity"]["description"]["identifier"]
            if i in CATEGORY:
                docs[os.path.basename(f)] = doc
                found.add(i)
        if missing := set(CATEGORY) - found:
            sys.exit(f"not in vanilla: {missing}")
        for name, doc in docs.items():
            cat = CATEGORY[doc["minecraft:client_entity"]["description"]["identifier"]]
            if cat == "passive":
                save(f"subpacks/all/entity/{name}", self.entity(doc, cat, "solid", True))
            else:
                save(f"entity/{name}", self.entity(doc, cat, "solid", True))
                save(f"subpacks/clean/entity/{name}", self.entity(doc, cat, "solid", False))
                save(f"subpacks/chams/entity/{name}", self.entity(doc, cat, "chams", True))
        doc, name = load(self.rp + "/entity/player.entity.json"), "player.entity.json"
        save(f"entity/{name}", self.player(doc, "solid", True))
        save(f"subpacks/clean/entity/{name}", self.player(doc, "solid", False))
        save(f"subpacks/chams/entity/{name}", self.player(doc, "chams", True))
        save(f"subpacks/no_players/entity/{name}", doc)
        self.overlay_controllers()
        save("render_controllers/esp.render_controllers.json",
             {"format_version": "1.8.0", "render_controllers": dict(sorted(self.rc.items()))})
        save("models/entity/esp_boxes.geo.json",
             {"format_version": "1.16.0", "minecraft:geometry": [g for k in sorted(self.boxes) for g in self.boxes[k]]})
        save("materials/entity.material", {"materials": {
            "version": "1.0.0", **containers.MATERIALS, **dict(sorted(self.materials.items())),
            "esp_box:entity_alphablend": {"+states": ["DisableDepthTest", "DisableDepthWrite"], "depthFunc": "Always"},
            "esp_chams:entity_alphablend": {"+states": ["DisableDepthTest", "DisableDepthWrite"], "depthFunc": "Always"}}})
        for k, c in {**COLORS, **{"hp_" + k: c for k, c in HP.items()}}.items():
            png(f"textures/esp/{k}.png", 16, lambda x, y: (*c, 255))
        painted = containers.build(self.rp, OUT)
        save("manifest.json", {
            "format_version": 2,
            "header": {"name": "§l§cXRY §fMob ESP", "description": "§7See mobs, players, chests & shulkers through walls §8| §f1.26.70+",
                       "uuid": UUIDS[0], "version": VERSION, "min_engine_version": ENGINE},
            "modules": [{"type": "resources", "uuid": UUIDS[1], "version": VERSION}],
            "subpacks": [
                {"folder_name": "monsters", "name": "§cMonsters + players §7(box + health)", "memory_tier": 0},
                {"folder_name": "all", "name": "§bAll mobs + players §7(box + health)", "memory_tier": 0},
                {"folder_name": "clean", "name": "§fClean §7(monsters + players, no box)", "memory_tier": 0},
                {"folder_name": "no_players", "name": "§eNo players §7(monsters only, fair PvP)", "memory_tier": 0},
                {"folder_name": "chams", "name": "§dChams §7(solid colour, max compatibility)", "memory_tier": 0}]})
        save("subpacks/monsters/info.json", {"note": "Uses the main pack files unchanged."})
        icon = os.path.join(ROOT, "tools", "pack_icon.png")
        if os.path.exists(icon):
            shutil.copy(icon, os.path.join(OUT, "pack_icon.png"))
        os.makedirs(DIST, exist_ok=True)
        with zipfile.ZipFile(os.path.join(DIST, "XRY-Mob-ESP.mcpack"), "w", zipfile.ZIP_DEFLATED) as z:
            for f in sorted(glob.glob(OUT + "/**/*", recursive=True)):
                if os.path.isfile(f):
                    info = zipfile.ZipInfo(os.path.relpath(f, OUT), (2026, 1, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    z.writestr(info, open(f, "rb").read())
        print(len(docs) + 1, "entity files,", len(self.rc), "controllers,", len(self.materials) + 2, "materials,",
              len(self.boxes), "boxes,", painted, "container textures")


if __name__ == "__main__":
    Builder(sys.argv[1]).run()
