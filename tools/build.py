#!/usr/bin/env python3
"""Builds the XRY Mob ESP resource pack from Mojang's bedrock-samples.

  git clone --depth 1 -b v1.26.70.3 https://github.com/Mojang/bedrock-samples samples
  python3 tools/build.py samples

How it sees through walls. Each mob is drawn in two passes:
  1. depth pass: material with depthFunc=Always, so it ignores walls and writes
     the mob's own depth over the wall's.
  2. the normal vanilla pass, which now wins the depth test, so the mob has
     correct texturing and self-occlusion instead of looking inside-out.
A thin 3D box and an info plate (labels.py) are then drawn on top.
"""
import copy, glob, json, math, os, re, shutil, struct, sys, zipfile, zlib

import containers, labels, tracers

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT, DIST = os.path.join(ROOT, "pack"), os.path.join(ROOT, "dist")
VERSION, ENGINE = [2, 2, 0], [1, 26, 70]
BP_UUIDS = ("9783bf19-cadc-4341-9f83-84d860550577", "1d9df3d2-6234-4b02-94ed-159e0115ea86",
            "81ef9b0f-bf73-4c92-85f4-8da7d177f313")
UUIDS = "7c0f4b1e-5a0d-4d39-9f5e-2b8c61d7a401", "e3a9d6f2-18c7-4b62-8d14-90f5b7c3e602"

CATEGORY = {}
for cat, names in {
    "hostile": "warden wither ender_dragon elder_guardian ravager evocation_illager creeper blaze bogged breeze cave_spider creaking drowned endermite ghast guardian hoglin husk "
               "magma_cube parched phantom piglin_brute pillager shulker silverfish skeleton slime spider stray "
               "vex vindicator witch wither_skeleton zoglin zombie zombie_nautilus zombie_villager zombie_villager_v2 "
               "camel_husk enderman piglin zombie_pigman",
    "passive": "allay armadillo axolotl bat bee camel cat chicken cod copper_golem cow dolphin donkey fox frog "
               "glow_squid goat happy_ghast horse iron_golem llama mooshroom mule nautilus ocelot panda parrot pig "
               "polar_bear pufferfish rabbit salmon sheep skeleton_horse sniffer snow_golem squid strider sulfur_cube "
               "tadpole trader_llama tropicalfish turtle villager villager_v2 wandering_trader wolf zombie_horse",
}.items():
    for n in names.split():
        CATEGORY["minecraft:" + n] = cat

COLORS = {"player": (0, 229, 255), "hostile": (255, 40, 45), "passive": (60, 235, 70), "anchor": (255, 140, 0)}
# Wireframe edge thickness by distance, so lines look equally thin near and far: bone, thickness, visible range.
EDGES = (("esp_near", .35, 0, 18), ("esp_mid", .9, 18, 45), ("esp_far", 2.0, 45, 100000))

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
    face = {s: {"uv": [0, 0], "uv_size": [1, 1]} for s in ("north", "south", "east", "west", "up", "down")}
    cube = lambda o, s: {"origin": [round(v, 3) for v in o], "size": [round(v, 3) for v in s], "uv": face}
    # A bone named root picks up the player's swimming, crawling and sleeping animations.
    bones = [{"name": "root", "pivot": [0, 0, 0]}] if root else []
    for bone, t, *_ in EDGES:
        xs, ys, zs = ((a - t / 2, b - t / 2) for a, b in ((x0, x1), (y0, y1), (z0, z1)))
        cubes = [cube((xs[0], y, z), (w + t, t, t)) for y in ys for z in zs]
        cubes += [cube((x, y, zs[0] + t), (t, t, d - t)) for x in xs for y in ys]
        cubes += [cube((x, ys[0] + t, z), (t, h - t, t)) for x in xs for z in zs]
        bones.append({"name": bone, **({"parent": "root"} if root else {}), "pivot": [0, 0, 0], "cubes": cubes})
    size = math.ceil(max(w, d) / 16) + 1
    return {"description": {"identifier": name, "texture_width": 16, "texture_height": 16, "visible_bounds_width": size,
                            "visible_bounds_height": math.ceil(h / 16) + 1,
                            "visible_bounds_offset": [0, round((y0 + y1) / 32, 3), 0]}, "bones": bones}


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


def archive(folder, name):
    os.makedirs(DIST, exist_ok=True)
    with zipfile.ZipFile(os.path.join(DIST, name), "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(glob.glob(folder + "/**/*", recursive=True)):
            if os.path.isfile(f):
                info = zipfile.ZipInfo(os.path.relpath(f, folder), (2026, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                with open(f, "rb") as src:
                    z.writestr(info, src.read())


class Builder:
    def __init__(self, samples):
        self.rp = os.path.join(samples, "resource_pack")
        self.geo = load_geometry(self.rp)
        self.vanilla_rc, self.rc, self.materials, self.boxes = {}, {}, {}, {}
        self.plates, self.names = {}, {}
        for line in open(self.rp + "/texts/en_US.lang", encoding="utf-8-sig"):
            if m := re.match(r"entity\.(\w+)\.name=([^\t\n]+)", line):
                self.names[m[1]] = m[2].strip()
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
            shell = d["geometry"].get("armor") if "outer" in mats else None  # slime
            volume = lambda g: math.prod(b - a for a, b in zip(*bounds(self.geo, g)))
            ages = {"": d["geometry"].get("default") or max(d["geometry"].values(), key=volume)}
            if shell:
                ages[""] = shell
            if "baby" in d["geometry"]:
                ages["_baby"] = d["geometry"]["baby"]
            d["render_controllers"] += self.add_box(doc, cat, ages)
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
                out += self.add_box(doc, "player", {"": d["geometry"]["default"]}, seen)
                d["geometry"]["esp_tracer"] = "geometry.esp.tracer"
                d["animations"]["esp_tracer"] = "animation.esp.tracer"
                d["scripts"]["animate"].append("esp_tracer")
                d["scripts"]["pre_animation"] += tracers.script(d["scripts"].get("scale", "1.0"))
                out.append({"controller.render.esp.tracer": seen})
        d["render_controllers"] = out
        return doc

    def add_box(self, doc, cat, ages, cond=None):
        """Wireframe box and info plate."""
        d = doc["minecraft:client_entity"]["description"]
        tops = []
        for age, g in ages.items():
            name = "geometry.esp." + g.replace("geometry.", "")
            lo, hi = bounds(self.geo, g)
            self.boxes[name] = box_geometry(name, lo, hi, root=cat == "player")
            tops.append(round(hi[1] + 1 + (11 if cat == "player" else 0), 2))  # players: clear the name tag
            d["geometry"]["esp_box" + age] = name
        d["geometry"].update({"esp_label": "geometry.esp.label", "esp_label_hp": "geometry.esp.label.hp",
                              "esp_label_dist": "geometry.esp.label.dist"})
        d["materials"].update({"esp_box": "esp_box", "esp_label": "esp_label"})
        mob = d["identifier"].split(":")[1]
        labelled = labels.controllers()
        if cat == "player":     # the game's own name tag stays
            del labelled["controller.render.esp.label.0_plate"], d["geometry"]["esp_label"]
        else:
            self.plates[mob] = self.names[mob]
            d["textures"]["esp_plate"] = f"textures/esp/plate/{mob}"
        d["textures"].update({"esp_box": f"textures/esp/{cat}", "esp_glyphs": "textures/esp/glyphs"})
        scripts = d.setdefault("scripts", {})
        top = str(tops[0]) if len(tops) == 1 else f"(query.is_baby ? {tops[1]} : {tops[0]})"
        scale = scripts.get("scale", scripts.get("scaleY", "1.0"))
        scripts["pre_animation"] = scripts.get("pre_animation", []) + labels.script(top, scale)
        # Before format 1.10 there is no scripts.animate; animations start through a controller.
        d.setdefault("animations", {})["esp_label"] = "animation.esp.label"
        if [int(v) for v in doc["format_version"].split(".")] >= [1, 10, 0]:
            scripts["animate"] = scripts.get("animate", []) + ["esp_label"]
        else:
            d["animation_controllers"] = d.get("animation_controllers", []) + [
                {"esp_label_controller": "controller.animation.esp.label"}]
        names = ["controller.render.esp.box." + ("aged" if len(ages) == 2 else "single"), *sorted(labelled)]
        return names if cond is None else [{n: cond} for n in names]

    def anchor(self):
        """Marker entity the behaviour pack puts on respawn anchors: tinted cube, wireframe, name and distance."""
        self.boxes["geometry.esp.anchor"] = box_geometry("geometry.esp.anchor", (-8, 0, -8), (8, 16, 8))
        face = {s: {"uv": [0, 0], "uv_size": [1, 1]} for s in ("north", "south", "east", "west", "up", "down")}
        self.boxes["geometry.esp.anchor.fill"] = {
            "description": {"identifier": "geometry.esp.anchor.fill", "texture_width": 16, "texture_height": 16,
                            "visible_bounds_width": 3, "visible_bounds_height": 3, "visible_bounds_offset": [0, .5, 0]},
            "bones": [{"name": "fill", "pivot": [0, 0, 0], "cubes": [{"origin": [-8, 0, -8], "size": [16, 16, 16], "inflate": .05, "uv": face}]}]}
        self.plates["anchor"] = "Respawn Anchor"
        self.rc["controller.render.esp.anchor.fill"] = {
            "geometry": "Geometry.default", "materials": [{"*": "Material.esp_box"}], "textures": ["Texture.default"],
            "ignore_lighting": True}
        return {"format_version": "1.10.0", "minecraft:client_entity": {"description": {
            "identifier": "xry:anchor",
            "materials": {"default": "esp_box", "esp_box": "esp_box", "esp_label": "esp_label"},
            "textures": {"default": "textures/esp/anchor_fill", "esp_box": "textures/esp/anchor",
                         "esp_plate": "textures/esp/plate/anchor", "esp_glyphs": "textures/esp/glyphs"},
            "geometry": {"default": "geometry.esp.anchor.fill", "esp_box": "geometry.esp.anchor",
                         "esp_label": "geometry.esp.label.low", "esp_label_dist": "geometry.esp.label.dist"},
            "animations": {"esp_label": "animation.esp.label"},
            "scripts": {"pre_animation": labels.script("17.0", "1.0"), "animate": ["esp_label"]},
            "render_controllers": ["controller.render.esp.anchor.fill", "controller.render.esp.box.single",
                                   "controller.render.esp.label.0_plate", "controller.render.esp.label.2_dist"]}}}

    def overlay_controllers(self):
        for kind in ("single", "aged"):
            self.rc[f"controller.render.esp.box.{kind}"] = {
                "geometry": "query.is_baby ? Geometry.esp_box_baby : Geometry.esp_box" if kind == "aged" else "Geometry.esp_box",
                "materials": [{"*": "Material.esp_box"}], "textures": ["Texture.esp_box"],
                "part_visibility": [{bone: f"query.is_alive && !query.is_in_ui && variable.esp_far >= {a}.0 && variable.esp_far < {b}.0"}
                                    for bone, _, a, b in EDGES],
                "ignore_lighting": True}
        self.rc.update(labels.controllers())
        self.rc["controller.render.esp.tracer"] = tracers.CONTROLLER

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
            save(f"entity/{name}", self.entity(doc, cat, "solid", True))
            save(f"subpacks/clean/entity/{name}", self.entity(doc, cat, "solid", False))
            save(f"subpacks/chams/entity/{name}", self.entity(doc, cat, "chams", True))
            if cat == "passive":
                save(f"subpacks/monsters/entity/{name}", doc)
        doc, name = load(self.rp + "/entity/player.entity.json"), "player.entity.json"
        save(f"entity/{name}", self.player(doc, "solid", True))
        save(f"subpacks/clean/entity/{name}", self.player(doc, "solid", False))
        save(f"subpacks/chams/entity/{name}", self.player(doc, "chams", True))
        save(f"subpacks/no_players/entity/{name}", doc)
        save("entity/xry_anchor.entity.json", self.anchor())
        self.overlay_controllers()
        save("render_controllers/esp.render_controllers.json",
             {"format_version": "1.8.0", "render_controllers": dict(sorted(self.rc.items()))})
        save("models/entity/esp_boxes.geo.json",
             {"format_version": "1.16.0", "minecraft:geometry": [self.boxes[k] for k in sorted(self.boxes)] + labels.geometry() + [tracers.geometry()]})
        save("materials/entity.material", {"materials": {
            "version": "1.0.0", **containers.MATERIALS, **dict(sorted(self.materials.items())),
            "esp_box:entity_alphablend": {"+states": ["DisableDepthTest", "DisableDepthWrite"], "depthFunc": "Always"},
            "esp_label:entity_alphablend": {"+states": ["DisableDepthTest", "DisableDepthWrite"], "depthFunc": "Always",
                                            "+samplerStates": [{"samplerIndex": 0, "textureFilter": "Bilinear"}]},
            "esp_chams:entity_alphablend": {"+states": ["DisableDepthTest", "DisableDepthWrite"], "depthFunc": "Always"}}})
        anims = labels.animations()
        anims["animations"]["animation.esp.tracer"] = tracers.animation()
        save("animations/esp.animation.json", anims)
        save("animation_controllers/esp.animation_controllers.json", {"format_version": "1.10.0", "animation_controllers": {
            "controller.animation.esp.label": {"initial_state": "default", "states": {"default": {"animations": ["esp_label"]}}}}})
        labels.textures(OUT, self.plates)
        rows = {"Players": COLORS["player"], "Hostile Mobs": COLORS["hostile"], "Passive Mobs": COLORS["passive"],
                "Chests": containers.YELLOW, "Ender Chests": containers.PURPLE,
                "Anchors": COLORS["anchor"]}
        for path, hidden in (("", None), ("subpacks/monsters/", "Passive Mobs"), ("subpacks/no_players/", "Players")):
            save(path + "ui/hud_screen.json", labels.legend([r for r in rows.items() if r[0] != hidden]))
        for k, c in COLORS.items():
            png(f"textures/esp/{k}.png", 16, lambda x, y: (*c, 255))
        png("textures/esp/anchor_fill.png", 16, lambda x, y: (*COLORS["anchor"], 80))
        painted = containers.build(self.rp, OUT)
        save("manifest.json", {
            "format_version": 2,
            "header": {"name": "§l§cXRY §fMob ESP", "description": "§7See mobs, players, chests & shulkers through walls §8| §f1.26.70+",
                       "uuid": UUIDS[0], "version": VERSION, "min_engine_version": ENGINE},
            "modules": [{"type": "resources", "uuid": UUIDS[1], "version": VERSION}],
            "subpacks": [{"folder_name": f, "name": n, "memory_tier": 0} for f, n in (
                ("all", "§bEverything §7(players, monsters, animals)"),
                ("monsters", "§cPlayers + monsters §7(no animals)"),
                ("no_players", "§eNo players §7(fair PvP)"),
                ("clean", "§fClean §7(no boxes, plates or tracers)"),
                ("chams", "§dChams §7(solid colour, max compatibility)"))]})
        save("subpacks/all/info.json", {"note": "Uses the main pack files unchanged."})
        icon = os.path.join(ROOT, "tools", "pack_icon.png")
        if os.path.exists(icon):
            shutil.copy(icon, os.path.join(OUT, "pack_icon.png"))
        archive(OUT, "XRY-Mob-ESP.mcpack")
        behavior = os.path.join(ROOT, "pack_bp")
        shutil.rmtree(behavior, ignore_errors=True)
        shutil.copytree(os.path.join(ROOT, "behavior"), behavior)
        if os.path.exists(icon):
            shutil.copy(icon, behavior)
        with open(behavior + "/manifest.json", "w", encoding="utf-8") as f:
            json.dump({"format_version": 2,
                       "header": {"name": "§l§cXRY §fServer Side", "uuid": BP_UUIDS[0], "version": VERSION,
                                  "description": "§7Nearest-player panel and respawn anchors for XRY Mob ESP", "min_engine_version": ENGINE},
                       "modules": [{"type": "data", "uuid": BP_UUIDS[2], "version": VERSION},
                                   {"type": "script", "language": "javascript", "entry": "scripts/main.js",
                                    "uuid": BP_UUIDS[1], "version": VERSION}],
                       "dependencies": [{"module_name": "@minecraft/server", "version": "2.0.0"}]}, f, ensure_ascii=False, indent=1)
        archive(behavior, "XRY-Nearest-Player-BP.mcpack")
        print(len(docs) + 1, "entity files,", len(self.rc), "controllers,", len(self.materials) + 3, "materials,",
              len(self.boxes), "boxes,", painted, "container textures")


if __name__ == "__main__":
    Builder(sys.argv[1]).run()
