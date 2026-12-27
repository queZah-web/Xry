"""Floating info plates (name, health, distance) and the HUD colour legend. Needs Pillow and the Inter font.

A plate is three quads groups sharing one billboard bone, `esp_label`:
the per-mob plate texture with the name on it, then health digits, then distance digits.
Each digit slot has ten bones and part_visibility shows the right one.
"""
import json, os
from PIL import Image, ImageDraw, ImageFont

FONT = "/usr/share/fonts/opentype/inter/Inter-{}.otf"
PREFIX = "xry:"                  # titles starting with this feed the nearest-player panel
PX = 8                          # texture pixels per model unit
PLATE = (256, 128)              # px; 32 x 16 units
ROW_HP, ROW_DIST = 7.75, 3.0    # row centres, units above the plate's bottom edge
CELL = (32, 48)                 # digit cell in the 512x128 glyph atlas
HEART, ARROW, METRE = (330, 4, 56, 56), (394, 12, 40, 40), (442, 0, 44, 48)
HP_DIGIT, DIST_DIGIT = (2.75, 4.6), (2.0, 3.35)


def font(size, weight="SemiBold"):
    return ImageFont.truetype(FONT.format(weight), size)


def plate(name):
    im = Image.new("RGBA", PLATE, (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    if name is None:            # players keep the game's own name tag
        d.rounded_rectangle((64, 42, 191, 125), 10, (8, 10, 16, 175))
        return im
    size = 32
    while font(size).getlength(name) > 226:
        size -= 1
    w = max(116, font(size).getlength(name) + 26)
    d.rounded_rectangle((128 - w / 2, 2, 127 + w / 2, 125), 10, (8, 10, 16, 175))
    d.text((128, 24), name, (255, 255, 255, 255), font(size), anchor="mm")
    return im


def glyphs():
    s = 4                       # supersample the shapes
    im = Image.new("RGBA", (512, 128), (255, 255, 255, 0))
    d = ImageDraw.Draw(im)
    for n in range(10):
        d.text((n * CELL[0] + CELL[0] / 2, CELL[1] / 2), str(n), (255, 255, 255, 255), font(44, "Bold"), anchor="mm")
    x, y, w, h = METRE
    d.text((x + w / 2, y + h / 2 + 1), "m", (255, 255, 255, 255), font(40), anchor="mm")

    def shape(box, draw):
        big = Image.new("RGBA", (box[2] * s, box[3] * s), (0, 0, 0, 0))
        draw(ImageDraw.Draw(big), box[2] * s, box[3] * s)
        im.paste(big.resize(box[2:], Image.LANCZOS), box[:2])

    def heart(q, w, h):
        red = (255, 45, 55, 255)
        r = w * .27
        for cx in (w * .29, w * .71):
            q.ellipse((cx - r, h * .1, cx + r, h * .1 + 2 * r), red)
        q.polygon([(w * .055, h * .47), (w * .945, h * .47), (w * .5, h * .95)], red)
        q.rectangle((w * .3, h * .3, w * .7, h * .5), red)
    shape(HEART, heart)
    shape(ARROW, lambda q, w, h: q.polygon([(w * .06, h * .2), (w * .94, h * .2), (w * .5, h * .88)], (60, 235, 90, 255)))
    return im


def quad(x, y, w, h, uv, z=0):
    """A flat card, readable from both sides (back faces are culled, so only one is ever drawn)."""
    f = {"uv": list(uv[:2]), "uv_size": list(uv[2:])}
    return {"origin": [round(x, 3), round(y, 3), z], "size": [round(w, 3), round(h, 3), 0], "uv": {"north": f, "south": f}}


def row(name, centre, digit, extras):
    """Three digit slots followed by icons: extras = [(gap, width, height, uv)]."""
    (w, h), bones = digit, []
    total = 3 * w + sum(e[0] + e[1] for e in extras)
    x = -total / 2
    for slot in range(3):
        for n in range(10):
            bones.append({"name": f"esp_{name}{slot}_{n}", "parent": f"esp_row_{name}", "pivot": [0, 0, 0],
                          "cubes": [quad(x, centre - h / 2, w, h, (n * CELL[0], 0, *CELL))]})
        x += w
    icons = []
    for gap, ew, eh, uv in extras:
        icons.append(quad(x + gap, centre - eh / 2, ew, eh, uv))
        x += gap + ew
    return [{"name": f"esp_row_{name}", "parent": "esp_label", "pivot": [0, 0, 0], "cubes": icons}] + bones


def geometry():
    def geo(name, size, bones):
        return {"description": {"identifier": "geometry.esp.label" + name, "texture_width": size[0],
                                "texture_height": size[1], "visible_bounds_width": 16, "visible_bounds_height": 24,
                                "visible_bounds_offset": [0, 4, 0]},
                "bones": [{"name": "esp_label", "pivot": [0, 0, 0]}] + bones}
    w, h = PLATE
    return [geo("", PLATE, [{"name": "esp_plate", "parent": "esp_label", "pivot": [0, 0, 0],
                             "cubes": [quad(-w / PX / 2, 0, w / PX, h / PX, (0, 0, w, h))]}]),
            geo(".hp", (512, 128), row("h", ROW_HP, HP_DIGIT, [(.7, 4.4, 4.4, HEART)])),
            geo(".dist", (512, 128), row("d", ROW_DIST, DIST_DIGIT, [(.15, 3.05, 3.35, METRE), (.5, 2.3, 2.3, ARROW)]))]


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
            # Same size on screen up to 24 blocks, then shrinking gently so far crowds stay readable.
            "variable.esp_s = (variable.esp_far < 24.0 ? math.max(0.45, variable.esp_far * 0.095) : "
            f"2.28 + (variable.esp_far - 24.0) * 0.04) / math.max(0.05, ({scale}) * query.model_scale);",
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
