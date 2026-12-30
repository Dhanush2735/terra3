#!/usr/bin/env python3
"""Render a top-block map of a box of a Terra save, with a palette that makes
built things obvious (roads, concrete, iron, brick) and shades by height.

  python3 save_site.py <x0> <z0> <x1> <z1> <out.png> [scale] [ywin]
"""
import os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from PIL import Image
import terra_world_reader as R

WORLD = os.environ.get("SAVE_REGION", "/home/user/save/New World/region")

PAL = {
    "water": (60, 110, 220), "ice": (170, 210, 255),
    "grass_block": (86, 150, 60), "grass": (96, 160, 66),
    "podzol": (110, 80, 40), "coarse_dirt": (110, 88, 60),
    "dirt": (134, 96, 67), "sand": (222, 208, 160),
    "sandstone": (214, 198, 150), "gravel": (140, 128, 126),
    "stone": (120, 120, 120), "tuff": (110, 112, 104),
    "andesite": (128, 128, 128), "diorite": (190, 190, 190),
    "black_concrete": (20, 20, 20), "gray_concrete": (80, 80, 80),
    "light_gray_concrete": (150, 150, 150),
    "white_concrete": (225, 225, 225), "red_concrete": (200, 40, 40),
    "orange_concrete": (240, 130, 20), "yellow_concrete": (245, 220, 40),
    "lime_concrete": (120, 230, 60), "blue_concrete": (40, 70, 190),
    "brown_concrete": (120, 80, 50),
    "smooth_stone": (185, 185, 190), "stone_bricks": (118, 118, 118),
    "bricks": (160, 90, 70), "iron_block": (40, 220, 220),
    "iron_bars": (30, 180, 180), "chain": (120, 200, 200),
    "rail": (230, 230, 150), "dirt_path": (170, 140, 80),
    "oak_fence": (150, 110, 70), "blackstone_slab": (45, 40, 45),
    "deepslate_tile_slab": (70, 70, 78), "smooth_stone_slab": (180, 180, 185),
    "polished_andesite": (140, 140, 140), "oak_planks": (162, 130, 78),
    "dark_oak_planks": (70, 50, 30), "spruce_planks": (110, 85, 55),
    "smooth_quartz_slab": (235, 230, 220), "lantern": (250, 240, 180),
    "oak_leaves": (50, 100, 35), "jungle_leaves": (40, 120, 30),
    "spruce_leaves": (45, 80, 45), "acacia_leaves": (100, 140, 55),
    "kelp": (60, 140, 100), "seagrass": (70, 150, 110),
}


def col(name):
    return PAL.get(name)


def render(x0, z0, x1, z1, out, scale=1, shade=True):
    w, h = (x1 - x0 + 1) // scale, (z1 - z0 + 1) // scale
    img = Image.new("RGB", (w, h), (0, 0, 0))
    px = img.load()
    ys = []
    seen = set()
    for rz in range(z0 >> 9, (z1 >> 9) + 1):
        for rx in range(x0 >> 9, (x1 >> 9) + 1):
            path = os.path.join(WORLD, f"r.{rx}.{rz}.mca")
            if not os.path.exists(path) or os.path.getsize(path) < 8192:
                continue
            for ccx, ccz, nbt in R.read_region_silent(path):
                cx, cz = rx * 32 + ccx, rz * 32 + ccz
                top_id, top_y = R.chunk_surface(nbt)
                if top_id is None:
                    continue
                for lz in range(16):
                    for lx in range(16):
                        wx = cx * 16 + lx
                        wz = cz * 16 + lz
                        if not (x0 <= wx <= x1 and z0 <= wz <= z1):
                            continue
                        name = top_id[lz][lx].replace("minecraft:", "")
                        y = top_y[lz][lx]
                        c = col(name)
                        if c is None:
                            c = (200, 60, 200)
                        if shade and y is not None:
                            f = 0.55 + min(0.45, max(0.0, (y - 50) / 400.0))
                            c = tuple(min(255, int(v * f)) for v in c)
                        yy = (wz - z0) // scale
                        xx = (wx - x0) // scale
                        if 0 <= xx < w and 0 <= yy < h:
                            px[xx, yy] = c
    img.save(out)
    print("wrote", out, img.size)


if __name__ == "__main__":
    x0, z0, x1, z1 = map(int, sys.argv[1:5])
    out = sys.argv[5]
    scale = int(sys.argv[6]) if len(sys.argv) > 6 else 1
    render(x0, z0, x1, z1, out, scale)
