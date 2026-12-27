"""Floating labels (name, health, distance) and the HUD colour legend. Needs Pillow and the Inter font.

A label is up to three strips sharing one billboard bone, `esp_label`: the mob's name, health, distance.
Every tile carries its own piece of dark background and no two tiles overlap, because the game does not
promise to draw text after a separate background. Each digit slot has ten bones; part_visibility picks one.
"""
import json, os
from PIL import Image, ImageDraw, ImageFont

FONT = "/usr/share/fonts/opentype/inter/Inter-{}.otf"
PREFIX = "xry:"                  # titles starting with this feed the nearest-player panel
PX = 8                          # texture pixels per model unit
PLATE = (256, 40)               # px; 32 x 5 units
BACK = (8, 10, 16, 165)
CELL = (32, 48)                 # digit tile in the glyph atlas; every tile is 48 px high
ATLAS = (512, 64)
HEART, METRE, ARROW = (320, 0, 52, 48), (372, 0, 40, 48), (412, 0, 40, 48)
ROW_DIST, ROW_HP, ROW_NAME = (0.0, 4.0), (4.0, 4.6), 8.6        # bottom edge, height
HP_DIGIT, DIST_DIGIT = (32 / 48 * ROW_HP[1], ROW_HP[1]), (32 / 48 * ROW_DIST[1], ROW_DIST[1])
# Size: constant on screen up to NEAR blocks, then shrinking gently.
SIZE, NEAR, FAR_SLOPE, SMALLEST = 0.065, 20.0, 0.035, 0.25


def font(size, weight="SemiBold"):
    return ImageFont.truetype(FONT.format(weight), size)


def plate(name):
    im = Image.new("RGBA", PLATE, (*BACK[:3], 0))
    size = 30
    while font(size).getlength(name) > 236:
        size -= 1
    half = font(size).getlength(name) / 2 + 8
    d = ImageDraw.Draw(im)
    d.rectangle((round(128 - half), 0, round(127 + half), 39), BACK)
    layer = Image.new("RGBA", PLATE, (255, 255, 255, 0))
    ImageDraw.Draw(layer).text((128, 20), name, (255, 255, 255, 255), font(size), anchor="mm")
    return Image.alpha_composite(im, layer)


def glyphs():
    s = 4                       # supersample the shapes
    im, top = Image.new("RGBA", ATLAS, BACK), Image.new("RGBA", ATLAS, (255, 255, 255, 0))
    d = ImageDraw.Draw(top)
    for n in range(10):
        d.text((n * CELL[0] + CELL[0] / 2, CELL[1] / 2), str(n), (255, 255, 255, 255), font(40, "Bold"), anchor="mm")
    x, y, w, h = METRE
    d.text((x + w / 2, y + h / 2 + 1), "m", (255, 255, 255, 255), font(34), anchor="mm")

    def shape(tile, size, draw):
        big = Image.new("RGBA", (size * s, size * s), (0, 0, 0, 0))
        draw(ImageDraw.Draw(big), size * s, size * s)
        x, y, w, h = tile
        top.paste(big.resize((size, size), Image.LANCZOS), (x + (w - size) // 2 - 1, y + (h - size) // 2))

    def heart(q, w, h):
        red = (255, 45, 55, 255)
        r = w * .27
        for cx in (w * .29, w * .71):
            q.ellipse((cx - r, h * .1, cx + r, h * .1 + 2 * r), red)
        q.polygon([(w * .055, h * .47), (w * .945, h * .47), (w * .5, h * .95)], red)
        q.rectangle((w * .3, h * .3, w * .7, h * .5), red)
    shape(HEART, 38, heart)
    shape(ARROW, 26, lambda q, w, h: q.polygon([(w * .06, h * .2), (w * .94, h * .2), (w * .5, h * .88)], (60, 235, 90, 255)))
    return Image.alpha_composite(im, top)


def quad(x, y, w, h, uv, z=0):
    """A flat card, readable from both sides (back faces are culled, so only one is ever drawn)."""
    f = {"uv": list(uv[:2]), "uv_size": list(uv[2:])}
    return {"origin": [round(x, 3), round(y, 3), z], "size": [round(w, 3), round(h, 3), 0], "uv": {"north": f, "south": f}}


def row(name, place, icons):
    """Three digit slots followed by icon tiles, edge to edge."""
    y, h = place
    unit = h / CELL[1]
    x, bones, cubes = -(3 * CELL[0] + sum(i[2] for i in icons)) * unit / 2, [], []
    for slot in range(3):
        for n in range(10):
            bones.append({"name": f"esp_{name}{slot}_{n}", "parent": f"esp_row_{name}", "pivot": [0, 0, 0],
                          "cubes": [quad(x, y, CELL[0] * unit, h, (n * CELL[0], 0, *CELL))]})
        x += CELL[0] * unit
    for i in icons:
        cubes.append(quad(x, y, i[2] * unit, h, i))
        x += i[2] * unit
    return [{"name": f"esp_row_{name}", "parent": "esp_label", "pivot": [0, 0, 0], "cubes": cubes}] + bones


def geometry():
    def geo(name, size, bones):
        return {"description": {"identifier": "geometry.esp.label" + name, "texture_width": size[0],
                                "texture_height": size[1], "visible_bounds_width": 16, "visible_bounds_height": 24,
                                "visible_bounds_offset": [0, 4, 0]},
                "bones": [{"name": "esp_label", "pivot": [0, 0, 0]}] + bones}
    w, h = PLATE
    name = lambda y: [{"name": "esp_plate", "parent": "esp_label", "pivot": [0, 0, 0],
                       "cubes": [quad(-w / PX / 2, y, w / PX, h / PX, (0, 0, w, h))]}]
    return [geo("", PLATE, name(ROW_NAME)), geo(".low", PLATE, name(ROW_HP[0])),     # low: nothing with health below it
            geo(".hp", ATLAS, row("h", ROW_HP, [HEART])), geo(".dist", ATLAS, row("d", ROW_DIST, [METRE, ARROW]))]


def animations():
    shift = lambda v, w: f"variable.{v} < 10.0 ? {-w} : (variable.{v} < 100.0 ? {-w / 2} : 0.0)"
    return {"format_version": "1.8.0", "animations": {"animation.esp.label": {"loop": True, "bones": {
        "esp_label": {
            "position": [0, "variable.esp_y", 0],
            "rotation": ["-query.camera_rotation(0)", "180.0 + query.camera_rotation(1) - query.body_y_rotation", 0],
            "scale": "variable.esp_s"},
        "esp_row_h": {"position": [shift("esp_h", HP_DIGIT[0]), 0, 0]},
        "esp_row_d": {"position": [shift("esp_d", DIST_DIGIT[0]), 0, 0]}}}}}


def script(top, scale):
    """pre_animation lines. top: model-space height (number or Molang); scale: the entity's own scale script."""
    digits = lambda v: [
        f"variable.{v}0 = variable.{v} >= 100.0 ? math.mod(math.floor(variable.{v} / 100.0), 10.0) : -1.0;",
        f"variable.{v}1 = variable.{v} >= 10.0 ? math.mod(math.floor(variable.{v} / 10.0), 10.0) : -1.0;",
        f"variable.{v}2 = math.mod(variable.{v}, 10.0);"]
    return ["variable.esp_far = query.distance_from_camera;",
            "variable.esp_d = math.min(math.floor(variable.esp_far), 999.0);",
            "variable.esp_h = math.clamp(math.ceil(query.health), 0.0, 999.0);",
            *digits("esp_d"), *digits("esp_h"),
            # Do not use query.model_scale here: it is 1/16 for a normal mob, not 1.
            f"variable.esp_s = (variable.esp_far < {NEAR} ? math.max({SMALLEST}, variable.esp_far * {SIZE}) : "
            f"{round(NEAR * SIZE, 3)} + (variable.esp_far - {NEAR}) * {FAR_SLOPE}) / ({scale});",
            f"variable.esp_y = {top} + 2.0 * variable.esp_s;"]


def controllers():
    show = "query.is_alive && !query.is_in_ui"
    base = lambda geo, tex, vis: {"geometry": f"Geometry.{geo}", "materials": [{"*": "Material.esp_label"}],
                                  "textures": [f"Texture.{tex}"], "part_visibility": vis, "ignore_lighting": True}
    digits = lambda v: [{"*": show}] + [{f"esp_{v}{s}_{n}": f"{show} && variable.esp_{v}{s} == {n}.0"}
                                        for s in range(3) for n in range(10)]
    return {"controller.render.esp.label.0_plate": base("esp_label", "esp_plate", [{"*": show}]),
            "controller.render.esp.label.1_hp": base("esp_label_hp", "esp_glyphs", digits("h")),
            "controller.render.esp.label.2_dist": base("esp_label_dist", "esp_glyphs", digits("d"))}


def nearest():
    """Panel beside the legend. The behaviour pack sends its text as a title; data_control keeps the last one."""
    return {"type": "label", "text": "#text", "localize": False, "shadow": True, "color": [1, 1, 1], "layer": 3,
            "size": ["default", "default"], "anchor_from": "top_left", "anchor_to": "top_left", "offset": [108, 6],
            "controls": [
                {"data_control": {"type": "panel", "size": [0, 0], "property_bag": {"#preserved_text": ""}, "bindings": [
                    {"binding_name": "#hud_title_text_string"},
                    {"binding_name": "#hud_title_text_string", "binding_name_override": "#preserved_text",
                     "binding_condition": "visibility_changed"},
                    {"binding_type": "view", "target_property_name": "#visible", "source_property_name":
                     "(not (#hud_title_text_string = #preserved_text) and not "
                     f"((#hud_title_text_string - '{PREFIX}') = #hud_title_text_string))"}]}},
                {"plate": {"type": "image", "texture": "textures/ui/Black", "alpha": 0.6, "layer": -1,
                           "size": ["100% + 12px", "100% + 8px"], "bindings": [
                    {"binding_type": "view", "source_control_name": "data_control", "resolve_sibling_scope": True,
                     "source_property_name": "(not (#preserved_text = ''))", "target_property_name": "#visible"}]}}],
            "bindings": [{"binding_type": "view", "source_control_name": "data_control",
                          "source_property_name": f"(#preserved_text - '{PREFIX}')", "target_property_name": "#text"}]}


def legend(rows):
    """HUD panel at the top left, inside the vanilla stack so chat and coordinates move below it."""
    items = [{f"row_{i}": {
        "type": "stack_panel", "orientation": "horizontal", "size": ["100%c", 11], "controls": [
            {"swatch": {"type": "image", "texture": "textures/ui/white_background", "size": [8, 8],
                        "anchor_from": "left_middle", "anchor_to": "left_middle",
                        "color": [round(c / 255, 3) for c in color]}},
            {"gap": {"type": "panel", "size": [5, "100%"]}},
            {"text": {"type": "label", "text": text, "color": [1, 1, 1], "shadow": True, "size": ["default", 9],
                      "anchor_from": "left_middle", "anchor_to": "left_middle", "layer": 2}}]}}
        for i, (text, color) in enumerate(rows)]
    return {"namespace": "hud",
            "esp_legend": {"type": "panel", "size": ["100%", "100%cm + 4px"], "controls": [
                {"plate": {"type": "image", "texture": "textures/ui/Black", "alpha": 0.6, "size": ["100%c + 12px", "100%c + 8px"],
                           "offset": [2, 2], "anchor_from": "top_left", "anchor_to": "top_left", "controls": [
                    {"rows": {"type": "stack_panel", "orientation": "vertical", "size": ["100%cm", "100%c"], "layer": 1,
                              "controls": items}}]}},
                {"nearest@hud.esp_nearest": {}}]},
            "esp_nearest": nearest(),
            # Hide those titles from the middle of the screen; any other title shows normally.
            "hud_title_text/title_frame": {"bindings": [
                {"binding_name": "#hud_title_text_string"},
                {"binding_type": "view", "source_property_name": f"((#hud_title_text_string - '{PREFIX}') = #hud_title_text_string)",
                 "target_property_name": "#visible"}]},
            "root_panel/chat_stack": {"modifications": [{
                "array_name": "controls", "operation": "insert_after", "control_name": "non_centered_gui_padding",
                "value": [{"esp_legend@hud.esp_legend": {}}]}]}}


def textures(out, names):
    os.makedirs(out + "/textures/esp/plate", exist_ok=True)
    for key, name in names.items():
        plate(name).save(f"{out}/textures/esp/plate/{key}.png", optimize=True)
    glyphs().save(out + "/textures/esp/glyphs.png", optimize=True)
