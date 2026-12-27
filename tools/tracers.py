"""Tracers: a line from the crosshair to every other player.

The player entity draws its own line. A line that ended exactly at the camera would look like a dot,
so it ends START blocks straight in front of the camera, which is always the centre of the screen.
"""
START = 2.0         # blocks in front of the camera
TARGET = 0.9        # blocks above the player's feet
THICKNESS = 0.0045  # width / distance, about 3-4 px at 1080p
# Height above the feet of the point query.rotation_to_camera and distance_from_camera measure from.
# The docs only say "root". If lines start below or above the crosshair in game, change this.
ROOT = 0.0


def geometry():
    """A 16-unit beam towards -Z that thins out towards the camera, so it looks equally wide all along."""
    cuts, t = [0.0], 0.01
    while t < 1:
        cuts.append(t)
        t *= 1.2
    cuts.append(1.0)
    face = {"uv": [0, 0], "uv_size": [16, 16]}
    cubes = []
    for a, b in zip(cuts, cuts[1:]):    # 0 = camera end, 1 = player end
        w = round(16 * THICKNESS * ((a + b) / 2 + .06), 5)
        cubes.append({"origin": [-w / 2, -w / 2, round(-16 * (1 - a), 4)], "size": [w, w, round(16 * (b - a), 4)],
                      "uv": {k: face for k in ("up", "down", "east", "west")}})
    # Huge bounds: the line must survive culling while the player is off screen.
    return {"description": {"identifier": "geometry.esp.tracer", "texture_width": 16, "texture_height": 16,
                            "visible_bounds_width": 512, "visible_bounds_height": 512, "visible_bounds_offset": [0, 0, 0]},
            "bones": [{"name": "esp_tracer", "pivot": [0, 0, 0], "cubes": cubes}]}


def script(scale):
    yaw, pitch = "query.rotation_to_camera(1)", "query.rotation_to_camera(0)"
    cam_yaw, cam_pitch = "query.camera_rotation(1)", "query.camera_rotation(0)"
    far = "query.distance_from_camera"
    return [
        # Vector from the target point on the player to the line's end in front of the camera (blocks).
        f"variable.esp_tx = -{far} * math.cos({pitch}) * math.sin({yaw}) - {START} * math.cos({cam_pitch}) * math.sin({cam_yaw});",
        f"variable.esp_ty = {round(ROOT - TARGET, 3)} - {far} * math.sin({pitch}) - {START} * math.sin({cam_pitch});",
        f"variable.esp_tz = {far} * math.cos({pitch}) * math.cos({yaw}) + {START} * math.cos({cam_pitch}) * math.cos({cam_yaw});",
        "variable.esp_th = math.sqrt(variable.esp_tx * variable.esp_tx + variable.esp_tz * variable.esp_tz);",
        "variable.esp_tyaw = math.atan2(-variable.esp_tx, variable.esp_tz);",
        "variable.esp_tpitch = math.atan2(-variable.esp_ty, variable.esp_th);",
        f"variable.esp_tk = 1.0 / math.max(0.05, ({scale}) * query.model_scale);",
        "variable.esp_tlen = math.sqrt(variable.esp_th * variable.esp_th + variable.esp_ty * variable.esp_ty) * variable.esp_tk;"]


def animation():
    return {"loop": True, "bones": {"esp_tracer": {
        "position": [0, f"{TARGET * 16} * variable.esp_tk", 0],
        "rotation": ["variable.esp_tpitch", "variable.esp_tyaw - query.body_y_rotation", 0],
        "scale": "variable.esp_tlen"}}}


CONTROLLER = {"geometry": "Geometry.esp_tracer", "materials": [{"*": "Material.esp_box"}], "textures": ["Texture.esp_box"],
              "part_visibility": [{"*": "query.is_alive && !query.is_in_ui"}], "ignore_lighting": True}
