"""Chests, ender chests and shulker boxes. Needs Pillow.

The engine draws these itself, always with the vanilla materials `chest` and
`shulker_box`, so there is no entity file to add a second pass to: the vanilla
material is overridden, and the textures are repainted so the single pass still
looks right (neon edges per type, and no black interior showing through the lid).
"""
import colorsys, json, os
from PIL import Image

MATERIALS = {
    "chest:entity": {"depthFunc": "Always"},
    # Back faces would otherwise be drawn over the front ones.
    "shulker_box:entity_alphatest": {"-states": ["DisableCulling"], "depthFunc": "Always"},
}
GOLD, RED, PURPLE, ORANGE = (255, 205, 40), (255, 50, 60), (200, 70, 255), (255, 125, 45)
CHESTS = {"normal": GOLD, "double_normal": GOLD, "trapped": RED, "trapped_double": RED, "ender": PURPLE,
          **{f"copper_{s}{d}": ORANGE for s in ("default", "exposed", "weathered", "oxidized") for d in ("", "_double")}}
SHULKERS = ("black blue brown cyan gray green light_blue lime magenta orange pink purple red silver undyed "
            "white yellow").split()


def faces(u, v, w, h, d):
    """Box-UV rectangles (x, y, width, height)."""
    return {"top": (u + d, v, w, d), "bottom": (u + d + w, v, w, d),
            "sides": [(u, v + d, d, h), (u + d, v + d, w, h), (u + d + w, v + d, d, h), (u + 2 * d + w, v + d, w, h)]}


def paint(im, rect, color, border=True):
    x0, y0, w, h = rect
    for y in range(y0, y0 + h):
        for x in range(x0, x0 + w):
            r, g, b, a = im.getpixel((x, y))
            if a < 128:
                continue
            if border and (x in (x0, x0 + w - 1) or y in (y0, y0 + h - 1)):
                im.putpixel((x, y), (*color, a))
            else:  # lift the art so it stays readable in the dark
                im.putpixel((x, y), (*(min(255, int(c * 1.2 + k * .15)) for c, k in zip((r, g, b), color)), a))


def neon(im):
    px = [p for p in im.crop((16, 0, 32, 16)).getdata() if p[3] > 128]
    h, s, v = colorsys.rgb_to_hsv(*(sum(p[i] for p in px) / len(px) / 255 for i in range(3)))
    if s < .25:  # black, grays, white
        v = .55 + v * .45
        return tuple(int(255 * v * k) for k in (.95, .97, 1))
    return tuple(int(255 * c) for c in colorsys.hsv_to_rgb(h, min(1, s * 1.1), 1))


def build(rp, out):
    def write(rel, im):
        path = os.path.join(out, "textures/entity", rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        im.save(path + ".png", optimize=True)
        with open(path + ".texture_set.json", "w", newline="\n") as f:  # makes them glow in Vibrant Visuals
            json.dump({"format_version": "1.16.100", "minecraft:texture_set": {
                "color": os.path.basename(rel), "metalness_emissive_roughness": [0, 150, 255]}}, f, indent=2)
            f.write("\n")

    source = lambda rel: Image.open(os.path.join(rp, "textures/entity", rel + ".png")).convert("RGBA")
    for name, color in CHESTS.items():
        im = source("chest/" + name)
        width = 30 if im.width == 128 else 14
        lid, base = faces(0, 0, width, 5, 14), faces(0, 19, width, 10, 14)
        for part in (lid, base):
            for rect in part["sides"]:
                paint(im, rect, color)
        paint(im, lid["top"], color)
        paint(im, base["bottom"], color)
        # Hidden faces: with no depth test they can land on top, so they copy the visible face.
        copy = lambda a, b: im.paste(im.crop((a[0], a[1], a[0] + a[2], a[1] + a[3])), b[:2])
        copy(lid["top"], base["top"])
        copy(base["bottom"], lid["bottom"])
        write("chest/" + name, im)
    for name in SHULKERS:
        im = source("shulker/shulker_" + name)
        color, lid, base = neon(im), faces(0, 0, 16, 12, 16), faces(0, 28, 16, 8, 16)
        for part in (lid, base):
            for rect in part["sides"]:
                paint(im, rect, color)
        paint(im, lid["top"], color)
        paint(im, base["bottom"], color)
        write("shulker/shulker_" + name, im)
    return len(CHESTS) + len(SHULKERS)
