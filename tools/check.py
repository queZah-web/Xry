#!/usr/bin/env python3
"""Checks that every reference in the built .mcpack resolves. Usage: check.py <bedrock-samples>"""
import glob, json, os, re, sys, tempfile, zipfile
from build import DIST, Builder, load

b, errors, files = Builder(sys.argv[1]), [], 0
with tempfile.TemporaryDirectory() as t:
    zipfile.ZipFile(os.path.join(DIST, "XRY-Mob-ESP.mcpack")).extractall(t)
    rcs = load(t + "/render_controllers/esp.render_controllers.json")["render_controllers"]
    geo = set(b.geo) | {g["description"]["identifier"] for g in load(t + "/models/entity/esp_boxes.geo.json")["minecraft:geometry"]}
    vanilla_mats = set()
    for f in glob.glob(b.rp + "/entity/*.json"):
        vanilla_mats |= set(load(f)["minecraft:client_entity"]["description"].get("materials", {}).values())
    mats = load(t + "/materials/entity.material")["materials"]
    for k in mats:
        if ":" in k and k.split(":")[1] not in vanilla_mats | {"entity_alphablend", "entity", "entity_alphatest"}:
            errors.append(f"material parent {k}")
    known = vanilla_mats | {k.split(":")[0] for k in mats}
    anims = {}
    for r in (t, b.rp):
        for f in glob.glob(r + "/animation*/**/*.json", recursive=True):
            d = load(f)
            anims.update({**d.get("animations", {}), **d.get("animation_controllers", {})})
    label_bones = {x["name"] for g in load(t + "/models/entity/esp_boxes.geo.json")["minecraft:geometry"] for x in g["bones"]}
    for r in (r for n, r in rcs.items() if ".esp.label." in n or ".esp.box." in n):
        errors += [f"part_visibility {k}" for v in r["part_visibility"] for k in v if k != "*" and k not in label_bones]
    for f in glob.glob(t + "/particles/*.json"):
        d = load(f)["particle_effect"]["description"]
        if d["identifier"] not in {load(v)["particle_effect"]["description"]["identifier"] for v in glob.glob(b.rp + "/particles/*.json")}:
            errors.append(f"particle {d['identifier']} is not vanilla")
        r = d["basic_render_parameters"]
        if r["material"] not in {k.split(":")[0] for k in load(t + "/materials/particles.material")["materials"]}:
            errors.append(f"particle material {r['material']}")
        if not os.path.isfile(f"{t}/{r['texture']}.png"):
            errors.append(f"particle texture {r['texture']}")
    manifest = load(t + "/manifest.json")
    for s in manifest["subpacks"]:
        if not os.path.isdir(f"{t}/subpacks/{s['folder_name']}"):
            errors.append(f"subpack {s}")
    for f in glob.glob(t + "/**/entity/*.entity*.json", recursive=True):
        files += 1
        d, name = load(f)["minecraft:client_entity"]["description"], os.path.relpath(f, t)
        errors += [f"{name}: material {m}" for m in d["materials"].values() if m not in known]
        errors += [f"{name}: geometry {g}" for g in d["geometry"].values() if g not in geo]
        errors += [f"{name}: texture {x}" for x in d["textures"].values()
                   if not any(glob.glob(f"{r}/{x}.*") for r in (t, b.rp))]
        errors += [f"{name}: animation {a}" for k, a in d.get("animations", {}).items() if k.startswith("esp") and a not in anims]
        started = json.dumps([d.get("scripts", {}).get("animate"), d.get("animation_controllers")])
        if "esp_label" in d["geometry"] and "esp_label" not in started:
            errors.append(f"{name}: label animation never starts")
        script = "\n".join(x for x in d.get("scripts", {}).get("pre_animation", []) if "esp_" in x)
        if "model_scale" in script:     # 1/16 for a normal mob: makes labels 16 times too big
            errors.append(f"{name}: query.model_scale")
        if script.count("(") != script.count(")"):
            errors.append(f"{name}: unbalanced Molang")
        for r in d["render_controllers"]:
            r = r if isinstance(r, str) else next(iter(r))
            rc = rcs.get(r) or b.vanilla_rc.get(r)
            if not rc:
                errors.append(f"{name}: controller {r}")
                continue
            for kind, table in (("Material", "materials"), ("Geometry", "geometry"), ("Texture", "textures")):
                have = {k.lower() for k in d[table]}
                errors += [f"{name}: {r} -> {kind}.{k}" for k in re.findall(rf"\b{kind}\.(\w+)", json.dumps(rc), re.I) if k.lower() not in have]
print(files, "entity files checked,", len(errors), "problems")
print("\n".join(sorted(set(errors))))
sys.exit(bool(errors))
