#!/usr/bin/env python3
"""
Home Mate "Xiao Rui" (小瑞) 48x48 Pixel-Art Sprite Sheet Generator (Pet Pack Spec v1).

Faithful 3/4 side-turned (three-quarter view facing slightly right) pixel-art sprite
pack matching the approved Xiao Rui concept sheet:
  - Organic 3/4 plump wisp silhouette with smooth curved lower-left tail sweep
  - 3/4 perspective ear-tufts, facial placement (+2~3px forward-right), chest core,
    foreground/background arms, and 3/4 headphones in MUSIC
  - Strict single-focal-point lighting (halo owns listening/thinking; core owns
    speaking/music; halo removed in music/sleep)
  - Crisp nearest-neighbor 48x48 RGBA transparent strips + cross-platform manifest.json
"""

from __future__ import annotations

import json
import math
import os
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from PIL import Image, ImageDraw

RGBA = Tuple[int, int, int, int]

# Curated Home Mate Pixel Palette (pearl + cool silver + warm tungsten amber + crisp sky-ice)
T: RGBA = (0, 0, 0, 0)
OUTLINE: RGBA = (22, 22, 28, 255)          # #16161C crisp dark pixel outline
WHITE_HI: RGBA = (255, 255, 255, 255)      # #FFFFFF specular highlight
WHITE: RGBA = (247, 248, 251, 255)         # #F7F8FB alabaster pearl body
SILVER_1: RGBA = (222, 226, 236, 255)      # #DEE2EC soft cel mid-shadow
SILVER_2: RGBA = (188, 194, 210, 255)      # #BCC2D2 deeper underside/back shadow
SILVER_3: RGBA = (142, 149, 168, 255)      # #8E95A8 crease / soft inner outline
BLUSH: RGBA = (238, 198, 208, 255)         # #EEC6D0 gentle warm blush

EYE: RGBA = (24, 24, 30, 255)              # #18181E deep expressive pixel eyes
EYE_GLINT: RGBA = (255, 255, 255, 255)     # #FFFFFF crisp eye glint
EYE_SOFT: RGBA = (74, 76, 90, 255)         # #4A4C5A eye soft shade
MOUTH_IN: RGBA = (68, 42, 48, 255)         # #442A30 dark mouth interior
TONGUE: RGBA = (232, 146, 150, 255)        # #E89296 warm tiny tongue

# Warm Tungsten Amber Core (#E5A952 family)
GOLD_HI: RGBA = (254, 246, 212, 255)       # #FEF6D4 bright specular dot
GOLD_BRIGHT: RGBA = (248, 204, 114, 255)   # #F8CC72 luminous warm gold
GOLD_MAIN: RGBA = (229, 169, 82, 255)      # #E5A952 signature tungsten amber
GOLD_SHADE: RGBA = (176, 112, 34, 255)     # #B07022 lower-right rim shade
GOLD_RIM: RGBA = (132, 80, 22, 255)        # #845016 delicate warm border
GOLD_DIM: RGBA = (142, 134, 128, 255)      # #8E8680 quiet muted core (listening/thinking)
GOLD_DIM_HI: RGBA = (178, 172, 166, 255)   # #B2ACA6 muted highlight
GOLD_DIM_SH: RGBA = (104, 98, 94, 255)     # #68625E muted shade
GOLD_NIGHT: RGBA = (166, 110, 44, 255)     # #A66E2C cozy dimmed nightlight (sleep)
GOLD_NIGHT_HI: RGBA = (214, 160, 80, 255)  # #D6A050 gentle nightlight glint

# Translucent glow pixels (speaking chest pulse only)
GLOW_WARM_1: RGBA = (246, 198, 108, 150)
GLOW_WARM_2: RGBA = (229, 169, 82, 72)
SPARKLE_GOLD: RGBA = (246, 196, 98, 255)
SPARKLE_CREAM: RGBA = (254, 243, 199, 255)

# Halo colors (readable on both dark OLED & white light backgrounds)
HALO_WARM_HI: RGBA = (252, 226, 140, 255)
HALO_WARM: RGBA = (212, 166, 94, 255)
HALO_WARM_DIM: RGBA = (136, 116, 92, 255)

HALO_ICE_HI: RGBA = (224, 244, 255, 255)
HALO_ICE: RGBA = (112, 204, 252, 255)
HALO_ICE_DIM: RGBA = (66, 156, 218, 255)

HALO_SILV_HI: RGBA = (232, 236, 246, 255)
HALO_SILV: RGBA = (148, 154, 172, 255)
HALO_SILV_DIM: RGBA = (98, 104, 122, 255)

# Headphones & music notes
HP_BAND: RGBA = (74, 78, 92, 255)
HP_BAND_HI: RGBA = (130, 136, 156, 255)
HP_CUP: RGBA = (42, 44, 54, 255)
NOTE_GOLD: RGBA = (229, 162, 68, 255)
NOTE_HI: RGBA = (252, 224, 144, 255)

ZZZ_LIGHT: RGBA = (168, 178, 202, 255)
ZZZ_MID: RGBA = (122, 132, 156, 255)

FRAME_W = 48
FRAME_H = 48


class PixelCanvas:
    """Strict integer-grid 48x48 RGBA pixel canvas."""

    def __init__(self, w: int = FRAME_W, h: int = FRAME_H):
        self.w = w
        self.h = h
        self.grid: List[List[RGBA]] = [[T for _ in range(w)] for _ in range(h)]

    def set_px(self, x: int, y: int, color: RGBA) -> None:
        if 0 <= x < self.w and 0 <= y < self.h:
            if color[3] == 255:
                self.grid[y][x] = color
            elif color[3] > 0:
                bg = self.grid[y][x]
                if bg[3] == 0:
                    self.grid[y][x] = color
                else:
                    a = color[3] / 255.0
                    inv = 1.0 - a
                    self.grid[y][x] = (
                        int(color[0] * a + bg[0] * inv),
                        int(color[1] * a + bg[1] * inv),
                        int(color[2] * a + bg[2] * inv),
                        min(255, int(color[3] + bg[3] * inv)),
                    )

    def get_px(self, x: int, y: int) -> RGBA:
        if 0 <= x < self.w and 0 <= y < self.h:
            return self.grid[y][x]
        return T

    def rect(self, x: int, y: int, w: int, h: int, color: RGBA) -> None:
        for yy in range(y, y + h):
            for xx in range(x, x + w):
                self.set_px(xx, yy, color)

    def to_image(self) -> Image.Image:
        img = Image.new("RGBA", (self.w, self.h), (0, 0, 0, 0))
        px = img.load()
        for y in range(self.h):
            row = self.grid[y]
            for x in range(self.w):
                px[x, y] = row[x]
        return img


def fill_ellipse_mask(
    mask: List[List[bool]],
    cx: float,
    cy: float,
    rx: float,
    ry: float,
) -> None:
    x0 = max(0, int(math.floor(cx - rx - 1)))
    x1 = min(FRAME_W - 1, int(math.ceil(cx + rx + 1)))
    y0 = max(0, int(math.floor(cy - ry - 1)))
    y1 = min(FRAME_H - 1, int(math.ceil(cy + ry + 1)))
    for y in range(y0, y1 + 1):
        dy = (y - cy) / ry
        for x in range(x0, x1 + 1):
            dx = (x - cx) / rx
            if dx * dx + dy * dy <= 1.0:
                mask[y][x] = True


def build_three_quarter_body_mask(
    cx: float = 24.0,
    cy: float = 28.0,
    scale_x: float = 1.0,
    scale_y: float = 1.0,
    include_ears: bool = True,
    tail_strength: float = 1.0,
) -> List[List[bool]]:
    """
    Signature 3/4 side-turned wisp silhouette facing right:
      - Round plump dome head slightly leaning forward-right
      - Cozy round belly pushing forward-right
      - Smooth organic curved wisp-tail sweeping softly backward-left at bottom-left
      - Asymmetric 3/4 ear-tufts (near left-back ear larger & sweeping up-left;
        far right-front ear slightly smaller & closer to the front brow edge)
    """
    mask = [[False] * FRAME_W for _ in range(FRAME_H)]

    # 1. Main upper head dome (centered slightly forward-right)
    fill_ellipse_mask(mask, cx + 0.8, cy - 3.6 * scale_y, 10.2 * scale_x, 9.4 * scale_y)

    # 2. Plump lower belly (rounded & cozy, shifted slightly right-down)
    fill_ellipse_mask(mask, cx + 0.6, cy + 4.4 * scale_y, 11.4 * scale_x, 9.2 * scale_y)

    # 3. Smooth bridge connecting head & belly along the back-left curve
    fill_ellipse_mask(mask, cx - 1.4, cy + 1.8 * scale_y, 9.8 * scale_x, 9.8 * scale_y)

    # 4. Characteristic smooth bottom-left wisp tail curve (seamless, never a detached bump!)
    if tail_strength > 0.0:
        # Gently tapers backward-left around y = cy + 6..10
        fill_ellipse_mask(
            mask,
            cx - 7.8 * scale_x * tail_strength,
            cy + 6.6 * scale_y,
            5.4 * scale_x * tail_strength,
            3.6 * scale_y,
        )
        # Soft smooth underside fill blending tail into belly
        fill_ellipse_mask(
            mask,
            cx - 4.8 * scale_x * tail_strength,
            cy + 8.6 * scale_y,
            6.8 * scale_x * tail_strength,
            3.8 * scale_y,
        )
        # Carve tiny subtle concave curve above tail tip on the back-left (waist contour)
        waist_y = int(round(cy + 1.5 * scale_y))
        waist_x = int(round(cx - 11.6 * scale_x))
        for dy in (-1, 0, 1):
            for dx in (-2, -1, 0):
                xx, yy = waist_x + dx, waist_y + dy
                if 0 <= xx < FRAME_W and 0 <= yy < FRAME_H:
                    mask[yy][xx] = False

    # 5. Asymmetric 3/4 ear-tufts matching concept sheet!
    if include_ears:
        top_y = int(round(cy - 12.6 * scale_y))
        # Near left-back ear (more prominent, curved up-left)
        lx = int(round(cx - 7.2 * scale_x))
        left_ear = [
            (-3, -2), (-2, -2),
            (-3, -1), (-2, -1), (-1, -1),
            (-2, 0), (-1, 0), (0, 0), (1, 0),
            (-1, 1), (0, 1), (1, 1), (2, 1),
            (0, 2), (1, 2), (2, 2),
        ]
        for ox, oy in left_ear:
            xx, yy = lx + ox, top_y + 1 + oy
            if 0 <= xx < FRAME_W and 0 <= yy < FRAME_H:
                mask[yy][xx] = True

        # Far right-front ear (slightly smaller, tucked closer to top-right brow in 3/4 depth)
        rx = int(round(cx + 8.0 * scale_x))
        right_ear = [
            (1, -1), (2, -1),
            (0, 0), (1, 0), (2, 0),
            (-1, 1), (0, 1), (1, 1),
            (-1, 2), (0, 2), (1, 2),
        ]
        for ox, oy in right_ear:
            xx, yy = rx + ox, top_y + 1 + oy
            if 0 <= xx < FRAME_W and 0 <= yy < FRAME_H:
                mask[yy][xx] = True

    return mask


def build_sleep_three_quarter_mask(cx: float = 22.5, cy: float = 34.0, breath: int = 0) -> List[List[bool]]:
    """
    3/4 side-turned sleeping loaf:
    High rounded cozy back on the left, cute head & sleepy face tucked forward-right!
    """
    mask = [[False] * FRAME_W for _ in range(FRAME_H)]
    # Cozy rounded back on left
    fill_ellipse_mask(mask, cx - 3.4, cy - 0.8 + breath * 0.35, 9.6, 8.2 - breath * 0.35)
    # Tucked head leaning forward-right
    fill_ellipse_mask(mask, cx + 4.0, cy + 0.6 + breath * 0.25, 8.6, 7.2 - breath * 0.25)
    # Smooth flat bottom resting on surface
    for y in range(int(cy + 6.4), FRAME_H):
        for x in range(FRAME_W):
            mask[y][x] = False

    # Cozy swept-back near ear on left-top of head
    ex = int(cx - 7)
    ey = int(cy - 8)
    for ox, oy in [(-2, -1), (-1, -1), (-2, 0), (-1, 0), (0, 0), (-1, 1), (0, 1), (1, 1), (0, 2), (1, 2)]:
        xx, yy = ex + ox, ey + oy
        if 0 <= xx < FRAME_W and 0 <= yy < FRAME_H:
            mask[yy][xx] = True
    # Small far ear peek on top-right
    rx = int(cx + 8)
    ry = int(cy - 6)
    for ox, oy in [(0, 0), (1, 0), (-1, 1), (0, 1), (1, 1)]:
        xx, yy = rx + ox, ry + oy
        if 0 <= xx < FRAME_W and 0 <= yy < FRAME_H:
            mask[yy][xx] = True
    return mask


def build_peek_three_quarter_mask(shift_x: int = 0) -> List[List[bool]]:
    """
    3/4 peeking silhouette clinging to the right edge (x=47), angling inward-left
    just like the approved PEEK card!
    """
    mask = [[False] * FRAME_W for _ in range(FRAME_H)]
    # Curved head angled slightly diagonally inward-left
    fill_ellipse_mask(mask, 46.2 + shift_x, 27.0, 14.2, 11.8)
    fill_ellipse_mask(mask, 47.0 + shift_x, 33.5, 11.8, 8.6)
    # Near left ear-tuft pointing up-left
    ex = 35 + shift_x
    ey = 18
    for ox, oy in [(-2, -1), (-1, -1), (-2, 0), (-1, 0), (0, 0), (1, 0), (-1, 1), (0, 1), (1, 1), (2, 1)]:
        xx, yy = ex + ox, ey + oy
        if 0 <= xx < FRAME_W and 0 <= yy < FRAME_H:
            mask[yy][xx] = True
    # Tiny top-right ear peek right near border
    for ox, oy in [(45 + shift_x, 14), (46 + shift_x, 14), (45 + shift_x, 15), (46 + shift_x, 15), (47 + shift_x, 15)]:
        if 0 <= ox < FRAME_W and 0 <= oy < FRAME_H:
            mask[oy][ox] = True
    return mask


def add_pts(mask: List[List[bool]], pts: List[Tuple[int, int]]) -> None:
    for x, y in pts:
        if 0 <= x < FRAME_W and 0 <= y < FRAME_H:
            mask[y][x] = True


def render_shaded_body(
    canvas: PixelCanvas,
    mask: List[List[bool]],
    light_cx: float = 25.5,
    light_cy: float = 21.0,
    clip_right_outline: bool = False,
) -> None:
    """
    3/4 volumetric pearl cel-shading (light from upper front-right, soft cool silver
    shadow curving down the back-left & underside) + crisp 1px obsidian outline.
    """
    for y in range(FRAME_H):
        for x in range(FRAME_W):
            if not mask[y][x]:
                continue
            deep_bottom = y + 1 >= FRAME_H or not mask[y + 1][x]
            bottom_band = deep_bottom or (y + 2 >= FRAME_H or not mask[y + 2][x])
            back_left = (x - 1 < 0 or not mask[y][x - 1]) or (x - 2 < 0 or not mask[y][x - 2])
            top_front = (y - 1 < 0 or not mask[y - 1][x]) and x >= light_cx - 6

            dist = math.hypot((x - light_cx) * 0.82, (y - light_cy) * 0.85)
            if deep_bottom and y > light_cy + 5:
                col = SILVER_2
            elif bottom_band and y > light_cy + 4:
                col = SILVER_1
            elif back_left and x < light_cx - 6 and y > light_cy - 2:
                col = SILVER_1
            elif dist > 16.5:
                col = SILVER_2
            elif dist > 12.2:
                col = SILVER_1
            elif top_front:
                col = WHITE_HI
            else:
                col = WHITE
            canvas.set_px(x, y, col)

    # Crisp 4-connected 1px obsidian outline
    for y in range(FRAME_H):
        for x in range(FRAME_W):
            if mask[y][x]:
                continue
            if clip_right_outline and x == FRAME_W - 1:
                continue
            for nx, ny in ((x - 1, y), (x + 1, y), (x, y - 1), (x, y + 1)):
                if 0 <= nx < FRAME_W and 0 <= ny < FRAME_H and mask[ny][nx]:
                    canvas.set_px(x, y, OUTLINE)
                    break


def draw_three_quarter_near_arm(
    canvas: PixelCanvas,
    x: int,
    y: int,
    pose: str = "relaxed",
) -> None:
    """
    Draw the foreground (left-side) arm naturally resting over the 3/4 body flank —
    a curved pearl flipper/paw seamlessly attached at the shoulder!
    """
    if pose == "relaxed":
        # Gentle drooping wisp-arm resting down-left on flank (like IDLE & SPEAKING in concept)
        fill = [
            (0, 0), (1, 0),
            (-1, 1), (0, 1), (1, 1), (2, 1),
            (-2, 2), (-1, 2), (0, 2), (1, 2),
            (-2, 3), (-1, 3), (0, 3),
        ]
        outline = [
            (-1, 0), (-2, 1), (-3, 2), (-3, 3),
            (-2, 4), (-1, 4), (0, 4), (1, 3), (2, 2),
        ]
        for ox, oy in fill:
            canvas.set_px(x + ox, y + oy, WHITE if oy <= 1 else SILVER_1)
        for ox, oy in outline:
            canvas.set_px(x + ox, y + oy, OUTLINE)

    elif pose == "cup_near":
        # Near left paw tucked warmly inward toward chest (LISTENING)
        fill = [
            (0, 0), (1, 0), (2, 0),
            (0, 1), (1, 1), (2, 1), (3, 1),
            (1, 2), (2, 2),
        ]
        outline = [
            (1, -1), (2, -1), (3, 0), (4, 1),
            (3, 2), (2, 3), (1, 3), (0, 2),
        ]
        for ox, oy in fill:
            canvas.set_px(x + ox, y + oy, WHITE if oy == 0 else SILVER_1)
        for ox, oy in outline:
            canvas.set_px(x + ox, y + oy, OUTLINE)

    elif pose == "cup_far":
        # Far right paw curving softly on the front-right edge (LISTENING)
        fill = [
            (0, 0), (-1, 0), (-2, 0),
            (0, 1), (-1, 1), (-2, 1),
            (-1, 2),
        ]
        outline = [
            (-1, -1), (-2, -1), (-3, 0), (-3, 1),
            (-2, 2), (-1, 3), (0, 2),
        ]
        for ox, oy in fill:
            canvas.set_px(x + ox, y + oy, WHITE if oy == 0 else SILVER_1)
        for ox, oy in outline:
            canvas.set_px(x + ox, y + oy, OUTLINE)

    elif pose == "chin_far":
        # Thoughtful far-right paw raised near cheek/chin (THINKING)
        fill = [
            (0, 0), (1, 0),
            (0, 1), (1, 1), (2, 1),
            (0, 2), (1, 2), (2, 2),
            (1, 3), (2, 3),
        ]
        outline = [
            (0, -1), (1, -1), (2, 0),
            (-1, 0), (-1, 1), (-1, 2),
            (0, 3), (1, 4),
        ]
        for ox, oy in fill:
            canvas.set_px(x + ox, y + oy, WHITE if oy <= 1 else SILVER_1)
        for ox, oy in outline:
            canvas.set_px(x + ox, y + oy, OUTLINE)

    elif pose == "dangle_near":
        # Playful downward dangling near arm in DRAG
        fill = [
            (0, 0), (1, 0),
            (0, 1), (1, 1),
            (0, 2), (1, 2),
            (0, 3), (1, 3),
        ]
        outline = [
            (-1, 1), (-1, 2), (-1, 3),
            (0, 4), (1, 4), (2, 3), (2, 2), (2, 1),
        ]
        for ox, oy in fill:
            canvas.set_px(x + ox, y + oy, WHITE if oy <= 1 else SILVER_1)
        for ox, oy in outline:
            canvas.set_px(x + ox, y + oy, OUTLINE)

    elif pose == "peek_paw":
        # Cute little paw curled inward near right screen edge (PEEK)
        fill = [
            (0, 0), (1, 0), (2, 0), (3, 0),
            (0, 1), (1, 1), (2, 1), (3, 1),
            (1, 2), (2, 2),
        ]
        outline = [
            (0, -1), (1, -1), (2, -1), (3, -1),
            (-1, 0), (-1, 1),
            (0, 2), (1, 3), (2, 3), (3, 2),
        ]
        for ox, oy in fill:
            canvas.set_px(x + ox, y + oy, WHITE if oy == 0 else SILVER_1)
        for ox, oy in outline:
            canvas.set_px(x + ox, y + oy, OUTLINE)


def draw_chest_core(
    canvas: PixelCanvas,
    cx: int,
    cy: int,
    mode: str = "warm",
    glow_strength: int = 0,
) -> None:
    """Delicate small 4x4 rounded tungsten amber chest gem aligned to 3/4 chest center."""
    if mode == "bright" and glow_strength > 0:
        for dy in range(-4, 5):
            for dx in range(-4, 5):
                d = math.hypot(dx - 0.5, dy - 0.5)
                if 1.8 < d <= 3.2:
                    canvas.set_px(cx + dx, cy + dy, GLOW_WARM_1)
                elif 3.2 < d <= 4.2 and glow_strength >= 2:
                    canvas.set_px(cx + dx, cy + dy, GLOW_WARM_2)

    if mode == "dim":
        rim, main, hi = GOLD_DIM_SH, GOLD_DIM, GOLD_DIM_HI
    elif mode == "night":
        rim, main, hi = (102, 66, 26, 255), GOLD_NIGHT, GOLD_NIGHT_HI
    elif mode == "bright":
        rim, main, hi = GOLD_MAIN, GOLD_BRIGHT, GOLD_HI
    elif mode == "warm_hi":
        rim, main, hi = GOLD_SHADE, GOLD_BRIGHT, GOLD_HI
    else:
        rim, main, hi = GOLD_SHADE, GOLD_MAIN, GOLD_HI

    gem = [
        (0, -1, main), (1, -1, main),
        (-1, 0, main), (0, 0, hi), (1, 0, main), (2, 0, rim),
        (-1, 1, main), (0, 1, main), (1, 1, rim), (2, 1, rim),
        (0, 2, rim), (1, 2, rim),
    ]
    for ox, oy, col in gem:
        canvas.set_px(cx + ox, cy + oy, col)


def draw_halo(
    canvas: PixelCanvas,
    cx: float,
    cy: float,
    rx: float = 6.5,
    ry: float = 1.9,
    style: str = "warm",
    tilt: float = 0.0,
    chase_angle: Optional[float] = None,
) -> None:
    """Ultra-thin crisp 1px pixel halo hovering over the 3/4 crown."""
    if style == "ice":
        c_front, c_mid, c_back = HALO_ICE, HALO_ICE_HI, HALO_ICE_DIM
    elif style == "warm":
        c_front, c_mid, c_back = HALO_WARM_HI, HALO_WARM, HALO_WARM_DIM
    elif style == "silver_chase":
        c_front, c_mid, c_back = HALO_SILV, HALO_SILV, HALO_SILV_DIM
    else:
        c_front, c_mid, c_back = HALO_SILV, HALO_SILV_DIM, HALO_SILV_DIM

    ring_pts: Dict[Tuple[int, int], float] = {}
    steps = 72
    for i in range(steps):
        ang = (2.0 * math.pi * i) / steps
        px_local = math.cos(ang) * rx
        py_local = math.sin(ang) * ry
        x = int(round(cx + px_local * math.cos(tilt) - py_local * math.sin(tilt)))
        y = int(round(cy + px_local * math.sin(tilt) + py_local * math.cos(tilt)))
        ring_pts[(x, y)] = ang

    for (x, y), ang in ring_pts.items():
        if math.sin(ang) > 0.25:
            col = c_front
        elif math.sin(ang) < -0.35:
            col = c_back
        else:
            col = c_mid
        canvas.set_px(x, y, col)

    if style == "silver_chase" and chase_angle is not None:
        for delta, col in [
            (-0.38, HALO_SILV_HI),
            (-0.16, WHITE_HI),
            (0.0, WHITE_HI),
            (0.16, HALO_WARM_HI),
        ]:
            a = chase_angle + delta
            x = int(round(cx + math.cos(a) * rx))
            y = int(round(cy + math.sin(a) * ry))
            canvas.set_px(x, y, col)
        hx = int(round(cx + math.cos(chase_angle) * rx))
        hy = int(round(cy + math.sin(chase_angle) * ry))
        canvas.set_px(hx, hy - 1, HALO_WARM_HI)
        canvas.set_px(hx, hy + 1, HALO_SILV_HI)


def draw_round_eye(canvas: PixelCanvas, x: int, y: int, narrow: bool = False, look_up: bool = False) -> None:
    """Plush 3x3 near eye (or 2x3 far eye in 3/4 perspective!) with crisp white glint."""
    w = 2 if narrow else 3
    canvas.rect(x, y, w, 3, EYE)
    canvas.set_px(x, y, EYE_GLINT)
    if look_up and not narrow:
        canvas.set_px(x + 2, y + 2, EYE_SOFT)


def draw_three_quarter_face(
    canvas: PixelCanvas,
    face_cx: int,
    cy: int,
    expression: str = "happy",
) -> None:
    """
    3/4 side-turned facial features facing slightly right:
      - Near (left) eye sits at face_cx - 5 (full width)
      - Far (right) eye sits closer to the right cheek at face_cx + 3 (foreshortened slightly in 3/4!)
      - Mouth sits slightly right of midpoint at face_cx
      - Subtle warm blush beneath both eyes
    """
    if expression != "sleep":
        canvas.set_px(face_cx - 7, cy + 2, BLUSH)
        canvas.set_px(face_cx - 6, cy + 2, BLUSH)
        canvas.set_px(face_cx + 5, cy + 2, BLUSH)
        canvas.set_px(face_cx + 6, cy + 2, BLUSH)

    if expression == "happy":
        # Near (left) curved smile eye (4px wide)
        for ox, oy in [(-6, 1), (-5, 0), (-4, 0), (-3, 1)]:
            canvas.set_px(face_cx + ox, cy + oy, EYE)
        # Far (right) curved smile eye (3px wide in 3/4 perspective)
        for ox, oy in [(3, 1), (4, 0), (5, 1)]:
            canvas.set_px(face_cx + ox, cy + oy, EYE)
        # Tiny cozy smile
        canvas.set_px(face_cx - 1, cy + 2, EYE)
        canvas.set_px(face_cx, cy + 3, EYE)
        canvas.set_px(face_cx + 1, cy + 2, EYE)

    elif expression == "blink":
        for ox in (-6, -5, -4):
            canvas.set_px(face_cx + ox, cy + 1, EYE)
        for ox in (3, 4, 5):
            canvas.set_px(face_cx + ox, cy + 1, EYE)
        canvas.set_px(face_cx - 1, cy + 2, EYE)
        canvas.set_px(face_cx, cy + 3, EYE)
        canvas.set_px(face_cx + 1, cy + 2, EYE)

    elif expression == "attentive":
        # 3/4 perspective eyes: 3x3 near eye, 2x3 far eye
        draw_round_eye(canvas, face_cx - 6, cy - 1, narrow=False)
        draw_round_eye(canvas, face_cx + 3, cy - 1, narrow=True)
        canvas.rect(face_cx - 1, cy + 2, 2, 2, EYE)

    elif expression == "thinking":
        draw_round_eye(canvas, face_cx - 6, cy - 2, narrow=False, look_up=True)
        draw_round_eye(canvas, face_cx + 3, cy - 2, narrow=True, look_up=True)
        canvas.set_px(face_cx - 1, cy + 3, EYE)
        canvas.set_px(face_cx, cy + 2, EYE)
        canvas.set_px(face_cx + 1, cy + 3, EYE)

    elif expression in ("speak_closed", "speak_half", "speak_open"):
        for ox, oy in [(-6, 1), (-5, 0), (-4, 0), (-3, 1)]:
            canvas.set_px(face_cx + ox, cy + oy, EYE)
        for ox, oy in [(3, 1), (4, 0), (5, 1)]:
            canvas.set_px(face_cx + ox, cy + oy, EYE)
        if expression == "speak_closed":
            canvas.set_px(face_cx - 1, cy + 2, EYE)
            canvas.set_px(face_cx, cy + 3, EYE)
            canvas.set_px(face_cx + 1, cy + 2, EYE)
        elif expression == "speak_half":
            canvas.rect(face_cx - 1, cy + 2, 3, 2, EYE)
            canvas.set_px(face_cx, cy + 3, TONGUE)
        else:
            canvas.rect(face_cx - 1, cy + 1, 3, 3, EYE)
            canvas.set_px(face_cx, cy + 2, MOUTH_IN)
            canvas.set_px(face_cx, cy + 3, TONGUE)

    elif expression == "music":
        draw_round_eye(canvas, face_cx - 5, cy - 1, narrow=False)
        draw_round_eye(canvas, face_cx + 3, cy - 1, narrow=True)
        canvas.set_px(face_cx - 1, cy + 2, EYE)
        canvas.set_px(face_cx, cy + 3, EYE)
        canvas.set_px(face_cx + 1, cy + 2, EYE)

    elif expression == "sleep":
        # Tucked sleeping downward eyes in 3/4 view
        for ox, oy in [(-5, 0), (-4, 1), (-3, 1), (-2, 0)]:
            canvas.set_px(face_cx + ox, cy + oy, EYE)
        for ox, oy in [(2, 0), (3, 1), (4, 0)]:
            canvas.set_px(face_cx + ox, cy + oy, EYE)
        canvas.set_px(face_cx, cy + 2, EYE)

    elif expression == "surprised":
        draw_round_eye(canvas, face_cx - 6, cy - 1, narrow=False)
        draw_round_eye(canvas, face_cx + 3, cy - 1, narrow=True)
        canvas.rect(face_cx - 1, cy + 2, 3, 2, EYE)
        canvas.set_px(face_cx, cy + 3, TONGUE)


def draw_three_quarter_headphones(canvas: PixelCanvas, cx: int, head_top_y: int) -> None:
    """
    3/4 side-turned retro headphones:
      - Band arches smoothly across the crown from foreground left ear to background right ear
      - Foreground (left) earcup is full 5x7 with prominent glowing amber circular cap
      - Background (right) earcup is narrower (3x6) tucked behind the right cheek in true 3/4 depth!
    """
    # Arch band shifted slightly to match 3/4 head crown
    for dx in range(-9, 12):
        arch_y = head_top_y - 1 + int(round(((dx - 1) * (dx - 1)) / 27.0))
        canvas.set_px(cx + dx, arch_y - 1, OUTLINE)
        canvas.set_px(cx + dx, arch_y, HP_BAND_HI if -3 <= dx <= 5 else HP_BAND)
        canvas.set_px(cx + dx, arch_y + 1, HP_BAND)
        canvas.set_px(cx + dx, arch_y + 2, OUTLINE)

    # Foreground left earcup (larger, closer to camera, prominent warm amber cap!)
    lx = cx - 8
    ly = head_top_y + 5
    canvas.rect(lx - 2, ly - 1, 6, 8, OUTLINE)
    canvas.rect(lx - 1, ly, 4, 6, HP_CUP)
    # Rounded 3x4 warm amber earcap
    canvas.rect(lx - 1, ly + 1, 3, 4, GOLD_MAIN)
    canvas.set_px(lx - 1, ly + 1, GOLD_HI)
    canvas.set_px(lx, ly + 1, GOLD_BRIGHT)
    canvas.set_px(lx + 1, ly + 4, GOLD_SHADE)

    # Background right earcup (foreshortened behind far right edge)
    rx = cx + 11
    ry = head_top_y + 6
    canvas.rect(rx - 1, ry - 1, 4, 7, OUTLINE)
    canvas.rect(rx, ry, 2, 5, HP_CUP)
    canvas.rect(rx + 1, ry + 1, 1, 3, GOLD_MAIN)
    canvas.set_px(rx + 1, ry + 1, GOLD_HI)


def draw_music_note(canvas: PixelCanvas, x: int, y: int, double: bool = False) -> None:
    if not double:
        for ox, oy in [(0, 3), (1, 3), (0, 4), (1, 4), (1, 0), (1, 1), (1, 2), (2, 0), (3, 1)]:
            col = NOTE_HI if (ox, oy) in ((0, 3), (1, 0), (2, 0)) else NOTE_GOLD
            canvas.set_px(x + ox, y + oy, col)
    else:
        pts = [
            (0, 4), (1, 4), (0, 5), (1, 5),
            (1, 1), (1, 2), (1, 3),
            (2, 1), (3, 0), (4, 0), (5, 0),
            (5, 1), (5, 2), (5, 3),
            (4, 3), (5, 3), (4, 4), (5, 4),
        ]
        for ox, oy in pts:
            col = NOTE_HI if oy <= 1 else NOTE_GOLD
            canvas.set_px(x + ox, y + oy, col)


def draw_sparkle(canvas: PixelCanvas, x: int, y: int, big: bool = False) -> None:
    if big:
        canvas.set_px(x, y, SPARKLE_CREAM)
        for ox, oy in [(-1, 0), (1, 0), (0, -1), (0, 1)]:
            canvas.set_px(x + ox, y + oy, SPARKLE_GOLD)
        for ox, oy in [(-2, 0), (2, 0), (0, -2), (0, 2)]:
            canvas.set_px(x + ox, y + oy, GLOW_WARM_1)
    else:
        canvas.set_px(x, y, SPARKLE_CREAM)
        for ox, oy in [(-1, 0), (1, 0), (0, -1), (0, 1)]:
            canvas.set_px(x + ox, y + oy, GLOW_WARM_1)


def draw_pixel_z(canvas: PixelCanvas, x: int, y: int, big: bool = False, color: RGBA = ZZZ_LIGHT) -> None:
    if big:
        pts = [
            (0, 0), (1, 0), (2, 0), (3, 0),
            (2, 1), (1, 2),
            (0, 3), (1, 3), (2, 3), (3, 3),
        ]
    else:
        pts = [
            (0, 0), (1, 0), (2, 0),
            (1, 1),
            (0, 2), (1, 2), (2, 2),
        ]
    for ox, oy in pts:
        canvas.set_px(x + ox, y + oy, color)


def draw_sound_arcs(canvas: PixelCanvas, cx: int, cy: int, phase: int) -> None:
    inner_col = HALO_ICE if phase % 2 == 0 else HALO_ICE_DIM
    outer_col = HALO_ICE_DIM if phase % 2 == 1 else HALO_ICE

    for side, dist_in, dist_out in ((-1, 14, 17), (1, 14, 17)):
        ix = cx + side * dist_in
        canvas.set_px(ix, cy - 2, inner_col)
        canvas.set_px(ix + side, cy - 1, inner_col)
        canvas.set_px(ix + side, cy, inner_col)
        canvas.set_px(ix + side, cy + 1, inner_col)
        canvas.set_px(ix, cy + 2, inner_col)

        if phase in (1, 2):
            ox = cx + side * dist_out
            canvas.set_px(ox, cy - 3, outer_col)
            canvas.set_px(ox + side, cy - 2, outer_col)
            canvas.set_px(ox + side, cy - 1, outer_col)
            canvas.set_px(ox + side, cy, outer_col)
            canvas.set_px(ox + side, cy + 1, outer_col)
            canvas.set_px(ox + side, cy + 2, outer_col)
            canvas.set_px(ox, cy + 3, outer_col)


# --- Individual 3/4 State Frame Generators ---

def gen_idle_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    bobs = [0, 0, -1, -1, 0, 0]
    halo_bobs = [0, -1, -1, 0, 0, 0]
    for i in range(6):
        c = PixelCanvas()
        dy = bobs[i]
        mask = build_three_quarter_body_mask(cx=24.0, cy=28.0 + dy)
        # Small far-right arm peeking subtly from right edge
        add_pts(mask, [(36, 28 + dy), (37, 29 + dy), (36, 29 + dy), (36, 30 + dy)])
        render_shaded_body(c, mask, light_cx=26.0, light_cy=20.0 + dy)
        draw_halo(c, cx=24.8, cy=10.5 + halo_bobs[i], style="warm")
        expr = "blink" if i == 4 else "happy"
        draw_three_quarter_face(c, face_cx=26, cy=23 + dy, expression=expr)
        core_mode = "warm_hi" if i in (2, 3) else "warm"
        draw_chest_core(c, 26, 32 + dy, mode=core_mode)
        # Signature foreground left arm resting down-left on flank
        draw_three_quarter_near_arm(c, 15, 29 + dy, pose="relaxed")
        frames.append(c.to_image())
    return frames


def gen_listening_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    bobs = [0, -1, -1, 0]
    for i in range(4):
        c = PixelCanvas()
        dy = bobs[i]
        mask = build_three_quarter_body_mask(cx=24.0, cy=28.0 + dy)
        render_shaded_body(c, mask, light_cx=26.0, light_cy=20.0 + dy)
        draw_halo(c, cx=24.8, cy=10.0 + dy, rx=6.6, ry=2.0, style="ice")
        draw_three_quarter_face(c, face_cx=26, cy=23 + dy, expression="attentive")
        # Single-focal-point: core stays dimmed/quiet while ice halo & waves shine!
        draw_chest_core(c, 26, 32 + dy, mode="dim")
        # Both paws cupped warmly in front of chest in 3/4 view
        draw_three_quarter_near_arm(c, 18, 30 + dy, pose="cup_near")
        draw_three_quarter_near_arm(c, 34, 30 + dy, pose="cup_far")
        draw_sound_arcs(c, 25, 23 + dy, phase=i)
        frames.append(c.to_image())
    return frames


def gen_thinking_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    for i in range(6):
        c = PixelCanvas()
        dy = -1 if i in (2, 3) else 0
        mask = build_three_quarter_body_mask(cx=24.0, cy=28.0 + dy)
        render_shaded_body(c, mask, light_cx=26.0, light_cy=20.0 + dy)
        chase_ang = (2.0 * math.pi * i) / 6.0
        draw_halo(c, cx=24.8, cy=10.5 + dy, style="silver_chase", chase_angle=chase_ang)
        s1_a = chase_ang + 1.8
        s2_a = chase_ang + 4.1
        c.set_px(int(round(24.8 + math.cos(s1_a) * 10.5)), int(round(10 + dy + math.sin(s1_a) * 3.2)), HALO_SILV)
        c.set_px(int(round(24.8 + math.cos(s2_a) * 10.5)), int(round(10 + dy + math.sin(s2_a) * 3.2)), GOLD_MAIN)
        draw_three_quarter_face(c, face_cx=26, cy=23 + dy, expression="thinking")
        draw_chest_core(c, 26, 32 + dy, mode="dim")
        draw_three_quarter_near_arm(c, 15, 29 + dy, pose="relaxed")
        # Far-right paw raised thoughtfully near chin!
        draw_three_quarter_near_arm(c, 32, 27 + dy, pose="chin_far")
        frames.append(c.to_image())
    return frames


def gen_speaking_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    mouths = ["speak_half", "speak_open", "speak_half", "speak_closed"]
    glows = [1, 2, 2, 1]
    bobs = [0, -1, 0, 0]
    for i in range(4):
        c = PixelCanvas()
        dy = bobs[i]
        mask = build_three_quarter_body_mask(cx=24.0, cy=28.0 + dy)
        lift = -1 if i == 1 else 0
        # Far-right expressive arm peeking out joyfully
        add_pts(mask, [(36, 27 + dy + lift), (37, 27 + dy + lift), (38, 28 + dy + lift), (36, 28 + dy + lift), (37, 29 + dy + lift)])
        render_shaded_body(c, mask, light_cx=26.0, light_cy=20.0 + dy)
        # Halo stays calm silver-gray so glowing warm chest core owns SPEAKING!
        draw_halo(c, cx=24.8, cy=10.5 + dy, style="silver_calm")
        draw_three_quarter_face(c, face_cx=26, cy=23 + dy, expression=mouths[i])
        draw_chest_core(c, 26, 32 + dy, mode="bright", glow_strength=glows[i])
        draw_three_quarter_near_arm(c, 15, 28 + dy + lift, pose="relaxed")
        if i in (0, 1):
            draw_sparkle(c, 41, 22 + dy, big=(i == 1))
            draw_sparkle(c, 10, 29 + dy, big=False)
        else:
            draw_sparkle(c, 40, 26 + dy, big=False)
            draw_sparkle(c, 11, 22 + dy, big=(i == 2))
        frames.append(c.to_image())
    return frames


def gen_music_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    sways = [-1, 0, 1, 0]
    bobs = [0, 1, 0, -1]
    for i in range(4):
        c = PixelCanvas()
        dx = sways[i]
        dy = bobs[i]
        cx = 24 + dx
        mask = build_three_quarter_body_mask(
            cx=float(cx),
            cy=28.5 + dy,
            scale_y=0.96 if dy > 0 else 1.0,
            include_ears=False,  # clean silhouette under retro headphones
        )
        # Far-right arm raised happily grooving to the beat!
        lift = -2 if i in (0, 2) else -1
        add_pts(mask, [(cx + 12, 26 + dy + lift), (cx + 13, 25 + dy + lift), (cx + 14, 25 + dy + lift), (cx + 13, 26 + dy + lift), (cx + 12, 27 + dy + lift), (cx + 12, 28 + dy + lift)])
        render_shaded_body(c, mask, light_cx=cx + 2.0, light_cy=21.5 + dy)
        # 3/4 retro headphones (NO halo!)
        draw_three_quarter_headphones(c, cx, head_top_y=16 + dy)
        draw_three_quarter_face(c, face_cx=cx + 2, cy=24 + dy, expression="music")
        core_mode = "warm_hi" if i in (0, 2) else "warm"
        draw_chest_core(c, cx + 2, 33 + dy, mode=core_mode)
        draw_three_quarter_near_arm(c, cx - 9, 29 + dy, pose="relaxed")
        # Floating amber pixel music notes
        n1_y = 11 - (i % 2) * 2
        n2_y = 8 + (i % 2) * 2
        draw_music_note(c, 5, n1_y, double=False)
        draw_music_note(c, 37, n2_y, double=True)
        frames.append(c.to_image())
    return frames


def gen_sleep_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    breaths = [0, 0, 1, 1]
    for i in range(4):
        c = PixelCanvas()
        br = breaths[i]
        mask = build_sleep_three_quarter_mask(cx=22.5, cy=34.0, breath=br)
        render_shaded_body(c, mask, light_cx=24.0, light_cy=28.0)
        draw_three_quarter_face(c, face_cx=26, cy=33 + br, expression="sleep")
        # Dimmed cozy warm nightlight core tucked under chin
        draw_chest_core(c, 26, 37, mode="night")
        # Animated pixel Zzz drifting gently upward
        if i == 0:
            draw_pixel_z(c, 35, 24, big=False, color=ZZZ_MID)
        elif i == 1:
            draw_pixel_z(c, 35, 22, big=False, color=ZZZ_LIGHT)
            draw_pixel_z(c, 39, 17, big=True, color=ZZZ_MID)
        elif i == 2:
            draw_pixel_z(c, 36, 20, big=False, color=ZZZ_MID)
            draw_pixel_z(c, 40, 14, big=True, color=ZZZ_LIGHT)
        else:
            draw_pixel_z(c, 40, 12, big=True, color=ZZZ_MID)
        frames.append(c.to_image())
    return frames


def gen_drag_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    sways = [-1, 0, 1, 0]
    tilts = [-0.22, -0.08, 0.16, 0.04]
    for i in range(4):
        c = PixelCanvas()
        dx = sways[i]
        cx = 24 + dx
        mask = build_three_quarter_body_mask(
            cx=float(cx),
            cy=27.6,
            scale_x=0.95,
            scale_y=1.02,
            tail_strength=0.85,
        )
        # Far-right arm dangling out slightly
        arm_dy = -1 if i % 2 == 0 else 1
        add_pts(mask, [(cx + 12, 27 + arm_dy), (cx + 13, 28 + arm_dy), (cx + 12, 28 + arm_dy), (cx + 12, 29 + arm_dy)])
        render_shaded_body(c, mask, light_cx=cx + 2.0, light_cy=19.5)
        draw_halo(c, cx=cx + 0.5, cy=9.6, style="silver_calm", tilt=tilts[i])
        draw_three_quarter_face(c, face_cx=cx + 2, cy=23, expression="surprised")
        draw_chest_core(c, cx + 2, 32, mode="warm")
        draw_three_quarter_near_arm(c, cx - 7, 29 + arm_dy, pose="dangle_near")
        frames.append(c.to_image())
    return frames


def gen_peek_frames() -> List[Image.Image]:
    frames: List[Image.Image] = []
    shifts = [0, -1, -1, 0]
    for i in range(4):
        c = PixelCanvas()
        sx = shifts[i]
        mask = build_peek_three_quarter_mask(shift_x=sx)
        render_shaded_body(c, mask, light_cx=41.0 + sx, light_cy=20.0, clip_right_outline=True)
        # 3/4 curious face peeking left from right edge!
        ex = 37 + sx
        ey = 24
        if i == 3:
            c.set_px(ex, ey + 1, EYE)
            c.set_px(ex + 1, ey + 1, EYE)
            c.set_px(ex + 2, ey + 1, EYE)
            c.set_px(ex + 7, ey + 1, EYE)
            c.set_px(ex + 8, ey + 1, EYE)
        else:
            draw_round_eye(canvas=c, x=ex, y=ey, narrow=False)
            draw_round_eye(canvas=c, x=ex + 7, y=ey, narrow=True)
        # Gentle blush
        c.set_px(ex - 2, ey + 3, BLUSH)
        c.set_px(ex - 1, ey + 3, BLUSH)
        # Tiny cozy mouth
        c.set_px(ex + 4, ey + 3, EYE)
        c.set_px(ex + 5, ey + 3, EYE)
        # Subtle warm amber chest gem peek near edge
        c.set_px(45 + sx, 33, GOLD_HI)
        c.set_px(46 + sx, 33, GOLD_MAIN)
        c.set_px(45 + sx, 34, GOLD_MAIN)
        c.set_px(46 + sx, 34, GOLD_SHADE)
        # Cute little paw resting near the edge
        draw_three_quarter_near_arm(c, 40 + sx, 32, pose="peek_paw")
        frames.append(c.to_image())
    return frames


def pack_strip(frames: List[Image.Image]) -> Image.Image:
    strip = Image.new("RGBA", (FRAME_W * len(frames), FRAME_H), (0, 0, 0, 0))
    for idx, frame in enumerate(frames):
        strip.paste(frame, (idx * FRAME_W, 0))
    return strip


def draw_pixel_label(draw: ImageDraw.ImageDraw, text: str, cx: int, y: int, color=(235, 238, 245, 255)) -> None:
    FONT: Dict[str, List[str]] = {
        "A": ["01110", "10001", "10001", "11111", "10001", "10001", "10001"],
        "C": ["01110", "10001", "10000", "10000", "10000", "10001", "01110"],
        "D": ["11110", "10001", "10001", "10001", "10001", "10001", "11110"],
        "E": ["11111", "10000", "10000", "11110", "10000", "10000", "11111"],
        "G": ["01110", "10001", "10000", "10111", "10001", "10001", "01110"],
        "H": ["10001", "10001", "10001", "11111", "10001", "10001", "10001"],
        "I": ["01110", "00100", "00100", "00100", "00100", "00100", "01110"],
        "K": ["10001", "10010", "10100", "11000", "10100", "10010", "10001"],
        "L": ["10000", "10000", "10000", "10000", "10000", "10000", "11111"],
        "M": ["10001", "11011", "10101", "10101", "10001", "10001", "10001"],
        "N": ["10001", "11001", "10101", "10011", "10001", "10001", "10001"],
        "P": ["11110", "10001", "10001", "11110", "10000", "10000", "10000"],
        "R": ["11110", "10001", "10001", "11110", "10100", "10010", "10001"],
        "S": ["01111", "10000", "10000", "01110", "00001", "00001", "11110"],
        "T": ["11111", "00100", "00100", "00100", "00100", "00100", "00100"],
        "U": ["10001", "10001", "10001", "10001", "10001", "10001", "01110"],
        " ": ["00000"] * 7,
    }
    scale = 2
    char_w = 6 * scale
    total_w = len(text) * char_w - scale
    sx = cx - total_w // 2
    for idx, ch in enumerate(text.upper()):
        glyph = FONT.get(ch, FONT[" "])
        ox = sx + idx * char_w
        for gy, row in enumerate(glyph):
            for gx, bit in enumerate(row):
                if bit == "1":
                    draw.rectangle(
                        [ox + gx * scale, y + gy * scale, ox + (gx + 1) * scale - 1, y + (gy + 1) * scale - 1],
                        fill=color,
                    )


def build_previews(
    state_frames: Dict[str, List[Image.Image]],
    preview_dir: Path,
    artifact_dir: Optional[Path] = None,
) -> Tuple[Path, Path, Path]:
    preview_dir.mkdir(parents=True, exist_ok=True)
    order = ["idle", "listening", "thinking", "speaking", "music", "sleep", "drag", "peek"]
    scale = 5
    tile_w, tile_h = 264, 286
    pad = 14
    cols, rows = 4, 2
    W = cols * tile_w + (cols + 1) * pad
    H = rows * tile_h + (rows + 1) * pad

    key_frame_idx = {
        "idle": 0, "listening": 1, "thinking": 2, "speaking": 1,
        "music": 0, "sleep": 1, "drag": 0, "peek": 1,
    }
    dark_sheet = Image.new("RGBA", (W, H), (14, 14, 18, 255))
    draw = ImageDraw.Draw(dark_sheet)
    for idx, name in enumerate(order):
        r, c = divmod(idx, cols)
        tx = pad + c * (tile_w + pad)
        ty = pad + r * (tile_h + pad)
        draw.rectangle([tx, ty, tx + tile_w - 1, ty + tile_h - 1], fill=(18, 18, 23, 255), outline=(42, 42, 50, 255), width=2)
        f = state_frames[name][key_frame_idx[name]].resize((FRAME_W * scale, FRAME_H * scale), Image.Resampling.NEAREST)
        fx = tx + (tile_w - FRAME_W * scale) // 2
        fy = ty + 8
        dark_sheet.alpha_composite(f, (fx, fy))
        draw_pixel_label(draw, name.upper(), tx + tile_w // 2, ty + tile_h - 26)

    dark_path = preview_dir / "xiaorui_48px_showcase_dark.png"
    dark_sheet.save(dark_path)

    light_sheet = Image.new("RGBA", (W, H), (242, 242, 247, 255))
    ldraw = ImageDraw.Draw(light_sheet)
    for idx, name in enumerate(order):
        r, c = divmod(idx, cols)
        tx = pad + c * (tile_w + pad)
        ty = pad + r * (tile_h + pad)
        ldraw.rectangle([tx, ty, tx + tile_w - 1, ty + tile_h - 1], fill=(255, 255, 255, 255), outline=(216, 216, 224, 255), width=2)
        f = state_frames[name][key_frame_idx[name]].resize((FRAME_W * scale, FRAME_H * scale), Image.Resampling.NEAREST)
        fx = tx + (tile_w - FRAME_W * scale) // 2
        fy = ty + 8
        light_sheet.alpha_composite(f, (fx, fy))
        draw_pixel_label(ldraw, name.upper(), tx + tile_w // 2, ty + tile_h - 26, color=(28, 28, 30, 255))

    light_path = preview_dir / "xiaorui_48px_showcase_light.png"
    light_sheet.save(light_path)

    gif_frames: List[Image.Image] = []
    gif_scale = 3
    gt_w, gt_h = 164, 182
    gpad = 10
    GW = cols * gt_w + (cols + 1) * gpad
    GH = rows * gt_h + (rows + 1) * gpad
    for tick in range(12):
        canvas = Image.new("RGBA", (GW, GH), (14, 14, 18, 255))
        gdraw = ImageDraw.Draw(canvas)
        for idx, name in enumerate(order):
            r, c = divmod(idx, cols)
            tx = gpad + c * (gt_w + gpad)
            ty = gpad + r * (gt_h + gpad)
            gdraw.rectangle([tx, ty, tx + gt_w - 1, ty + gt_h - 1], fill=(18, 18, 23, 255), outline=(42, 42, 50, 255), width=1)
            flist = state_frames[name]
            step_div = 2 if name in ("sleep", "peek") else 1
            f = flist[(tick // step_div) % len(flist)].resize((FRAME_W * gif_scale, FRAME_H * gif_scale), Image.Resampling.NEAREST)
            fx = tx + (gt_w - FRAME_W * gif_scale) // 2
            fy = ty + 6
            canvas.alpha_composite(f, (fx, fy))
            draw_pixel_label(gdraw, name.upper(), tx + gt_w // 2, ty + gt_h - 22)
        gif_frames.append(canvas.convert("P", palette=Image.Palette.ADAPTIVE, colors=128))

    gif_path = preview_dir / "xiaorui_48px_animated.gif"
    gif_frames[0].save(
        gif_path,
        save_all=True,
        append_images=gif_frames[1:],
        duration=160,
        loop=0,
        optimize=True,
    )

    if artifact_dir is not None:
        dark_sheet.save(artifact_dir / "xiaorui_48px_showcase_dark.png")
        light_sheet.save(artifact_dir / "xiaorui_48px_showcase_light.png")
        gif_frames[0].save(
            artifact_dir / "xiaorui_48px_animated.gif",
            save_all=True,
            append_images=gif_frames[1:],
            duration=160,
            loop=0,
            optimize=True,
        )

    return dark_path, light_path, gif_path


def main() -> None:
    out_root = Path(os.environ.get("PET_OUT_ROOT", ".")).resolve()
    artifact_dir_env = os.environ.get("PET_ARTIFACT_DIR", "")
    artifact_dir = Path(artifact_dir_env).resolve() if artifact_dir_env else None

    pack_dir = out_root / "app" / "src" / "pet" / "assets" / "pet" / "default"
    sprites_dir = pack_dir / "sprites"
    preview_dir = out_root / "previews"
    sprites_dir.mkdir(parents=True, exist_ok=True)

    state_frames: Dict[str, List[Image.Image]] = {
        "idle": gen_idle_frames(),
        "listening": gen_listening_frames(),
        "thinking": gen_thinking_frames(),
        "speaking": gen_speaking_frames(),
        "music": gen_music_frames(),
        "sleep": gen_sleep_frames(),
        "drag": gen_drag_frames(),
        "peek": gen_peek_frames(),
    }

    state_meta = {
        "idle": {"fps": 5, "loop": True, "focus": "core", "audio_reactive": "none", "mirror_on_left_edge": False},
        "listening": {"fps": 6, "loop": True, "focus": "halo", "audio_reactive": "none", "mirror_on_left_edge": False},
        "thinking": {"fps": 6, "loop": True, "focus": "halo", "audio_reactive": "none", "mirror_on_left_edge": False},
        "speaking": {"fps": 8, "loop": True, "focus": "core", "audio_reactive": "voice", "mirror_on_left_edge": False},
        "music": {"fps": 6, "loop": True, "focus": "music", "audio_reactive": "bass", "mirror_on_left_edge": False},
        "sleep": {"fps": 3, "loop": True, "focus": "none", "audio_reactive": "none", "mirror_on_left_edge": False},
        "drag": {"fps": 8, "loop": True, "focus": "none", "audio_reactive": "none", "mirror_on_left_edge": False},
        "peek": {"fps": 4, "loop": True, "focus": "none", "audio_reactive": "none", "mirror_on_left_edge": True},
    }

    manifest_states = {}
    total_bytes = 0
    for name, frames in state_frames.items():
        strip = pack_strip(frames)
        rel_path = f"sprites/{name}.png"
        out_path = pack_dir / rel_path
        strip.save(out_path, optimize=True)
        total_bytes += out_path.stat().st_size
        meta = state_meta[name]
        manifest_states[name] = {
            "sprite": rel_path,
            "frames": len(frames),
            "fps": meta["fps"],
            "loop": meta["loop"],
            "focus": meta["focus"],
            "audio_reactive": meta["audio_reactive"],
            "mirror_on_left_edge": meta["mirror_on_left_edge"],
        }

    manifest = {
        "spec_version": 1,
        "id": "xiaorui-lumen-default",
        "name_zh": "小瑞 · 暖灯星灵",
        "name_en": "Xiao Rui · Lumen Sprite",
        "frame_width": FRAME_W,
        "frame_height": FRAME_H,
        "pixel_art": True,
        "core_anchor": [26, 32],
        "core_glow_color": "#E5A952",
        "states": manifest_states,
        "reserved_b_states": ["happy", "curious", "surprised", "pat", "poke", "remind"],
    }

    manifest_path = pack_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    total_bytes += manifest_path.stat().st_size

    dark_path, light_path, gif_path = build_previews(state_frames, preview_dir, artifact_dir=artifact_dir)

    print(f"Generated 3/4 Pet Pack at: {pack_dir}")
    print(f"Total pack size (manifest + 8 RGBA sprite sheets): {total_bytes} bytes ({total_bytes / 1024:.2f} KB)")
    print(f"Previews: {dark_path}, {light_path}, {gif_path}")


if __name__ == "__main__":
    main()
