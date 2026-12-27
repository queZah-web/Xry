"""Respawn anchors, with the resource pack alone. Needs Pillow and the Inter font.

An anchor is ordinary terrain, so it has no material to override. But a charged one makes the client play
`minecraft:portal_reverse_particle` for 10 seconds at a time (that is also why its particles outlive it,
MCPE-133046). That effect is replaced by one marker that ignores walls: a frame, a name and the distance.
The block itself is repainted too, so an uncharged anchor in plain sight stands out.
"""
import json, os
from PIL import Image, ImageDraw
import labels

ORANGE = (255, 140, 0)
TILE, GRID = 192, 8         # one tile per whole block of distance, 0..63
FRAME = 90                  # px, the square around the block
HALF = 1.2 * TILE / FRAME / 2   # billboard half size that makes the frame 1.2 blocks wide
MATERIAL = {"esp_particle:particles_blend": {"+states": ["DisableDepthTest", "DisableDepthWrite"], "depthFunc": "Always"}}


def atlas():
    im = Image.new("RGBA", (TILE * GRID,) * 2, (*ORANGE, 0))
    for n in range(GRID * GRID):
        t = Image.new("RGBA", (TILE, TILE), (*ORANGE, 0))
        d, a = ImageDraw.Draw(t), (TILE - FRAME) // 2
        d.rectangle((a, a, a + FRAME - 1, a + FRAME - 1), (*ORANGE, 60), (*ORANGE, 255), 3)
        text, f = f"Anchor {n}m" if n < GRID * GRID - 1 else f"Anchor {n}m+", labels.font(round(max(15, 26 * min(1, n / 25))))    # near tiles look bigger
        half, high, mid = f.getlength(text) / 2 + 5, f.size * 1.25, TILE / 2
        d.rectangle((mid - half, a - 4 - high, mid + half, a - 4), labels.BACK)
        top = Image.new("RGBA", t.size, (255, 255, 255, 0))
        ImageDraw.Draw(top).text((mid, a - 4 - high / 2), text, (255, 255, 255, 255), f, anchor="mm")
        im.paste(Image.alpha_composite(t, top), (n % GRID * TILE, n // GRID * TILE))
    return im


def particle():
    far = "query.distance_from_camera"
    tile = f"math.min(math.floor({far}), {GRID * GRID - 1})"
    # Hidden within 2.5 blocks, where it would cover the anchor being used.
    size = f"{far} < 2.5 ? 0.0 : math.max({HALF}, {far} * 0.05)"
    return {"format_version": "1.10.0", "particle_effect": {
        "description": {"identifier": "minecraft:portal_reverse_particle", "basic_render_parameters": {
            "material": "esp_particle", "texture": "textures/esp/anchor_marker"}},
        "components": {
            "minecraft:emitter_lifetime_once": {"active_time": 10},
            "minecraft:emitter_rate_instant": {"num_particles": 1},
            # The vanilla effect starts at the corner of the block's top face; the marker sits in the block's centre.
            "minecraft:emitter_shape_point": {"offset": [0.5, -0.5, 0.5]},
            "minecraft:particle_initial_speed": 0,
            "minecraft:particle_lifetime_expression": {"max_lifetime": 10.5},
            "minecraft:particle_appearance_billboard": {
                "size": [size, size], "facing_camera_mode": "rotate_xyz",
                "uv": {"texture_width": TILE * GRID, "texture_height": TILE * GRID,
                       "uv": [f"math.mod({tile}, {GRID}) * {TILE}", f"math.floor({tile} / {GRID}) * {TILE}"],
                       "uv_size": [TILE, TILE]}}}}}


def build(rp, out):
    os.makedirs(out + "/particles", exist_ok=True)
    with open(out + "/particles/portal_reverse.json", "w") as f:
        json.dump(particle(), f, indent=1)
    os.makedirs(out + "/textures/esp", exist_ok=True)
    atlas().save(out + "/textures/esp/anchor_marker.png", optimize=True)
    os.makedirs(out + "/textures/blocks", exist_ok=True)
    for name in ("bottom", "top", "top_off", *(f"side{n}" for n in range(5))):
        im = Image.open(f"{rp}/textures/blocks/respawn_anchor_{name}.png").convert("RGBA")
        d = ImageDraw.Draw(im)
        for y in range(0, im.height, 16):   # the lit top is a strip of 16x16 frames
            d.rectangle((0, y, 15, y + 15), None, (*ORANGE, 255))
        im.save(f"{out}/textures/blocks/respawn_anchor_{name}.png", optimize=True)
