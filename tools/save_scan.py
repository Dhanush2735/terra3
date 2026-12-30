#!/usr/bin/env python3
"""Scan a Terra world save and report, per region, what is actually built.

For every region file: top-block histogram, the column bounds + max height of
'structure' blocks (anything that is not natural terrain), so that real built
sites can be found inside a save without any geo-projection.

Usage:  python3 save_scan.py <world dir>/region [out.txt]
"""
import os, sys, glob, collections

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import terra_world_reader as R

NATURAL_KEYS = (
    "grass_block", "dirt", "stone", "sand", "gravel", "water", "leaves",
    "log", "snow", "podzol", "clay", "andesite", "diorite", "granite",
    "tuff", "deepslate", "bedrock", "ice", "moss", "fern", "tall_grass",
    "poppy", "dandelion", "oak_", "birch_", "spruce_", "jungle_", "acacia_",
    "dark_oak_", "bamboo", "sugar_cane", "lily_pad", "seagrass", "kelp",
    "vine", "dead_bush", "bush", "grass", "flower", "azalea", "mangrove",
    "mud", "packed_mud", "rooted_dirt", "coarse_dirt", "calcite",
    "smooth_basalt", "basalt", "terracotta", "red_sand", "mycelium",
    "snowy", "powder_snow", "sculk", "glow_lichen", "cactus", "wheat",
    "short_grass", "leaf_litter", "pale_", "leaf",
)


def is_structure(name):
    n = name.replace("minecraft:", "")
    if n.startswith("potted_"):
        return True
    return not any(k in n for k in NATURAL_KEYS)


def scan_region(path, verbose=True):
    hist = collections.Counter()
    struct = collections.Counter()
    xs = [None, None]
    zs = [None, None]
    ymax = None
    ymax_at = None
    n_chunks = 0
    rx, rz = os.path.basename(path)[2:-4].split(".")
    rx, rz = int(rx), int(rz)
    for cx, cz, nbt in R.read_region(path):
        top_id, top_y = R.chunk_surface(nbt)
        if top_id is None:
            continue
        n_chunks += 1
        for lz in range(16):
            for lx in range(16):
                name = top_id[lz][lx]
                y = top_y[lz][lx]
                if not name or y is None:
                    continue
                hist[name] += 1
                wx = (rx * 32 + cx) * 16 + lx
                wz = (rz * 32 + cz) * 16 + lz
                if is_structure(name):
                    struct[name] += 1
                    for i, v in enumerate((wx, wz)):
                        arr = (xs, zs)[i]
                        if arr[0] is None or v < arr[0]:
                            arr[0] = v
                        if arr[1] is None or v > arr[1]:
                            arr[1] = v
                    if ymax is None or y > ymax:
                        ymax, ymax_at = y, (wx, wz)
    out = []
    out.append(f"### {os.path.basename(path)}  chunks={n_chunks}")
    out.append("  top blocks: " + ", ".join(
        f"{n}x{k.replace('minecraft:','')}" for k, n in hist.most_common(12)))
    if struct:
        out.append(f"  built columns={sum(struct.values())}  "
                   f"blocks: " + ", ".join(
                       f"{n}x{k.replace('minecraft:','')}"
                       for k, n in struct.most_common(12)))
        out.append(f"  built bbox x {xs[0]}..{xs[1]}  z {zs[0]}..{zs[1]}  "
                   f"maxY={ymax} at {ymax_at}")
    else:
        out.append("  built columns=0")
    txt = "\n".join(out)
    if verbose:
        print(txt, flush=True)
    return txt


def main():
    d = sys.argv[1]
    outp = sys.argv[2] if len(sys.argv) > 2 else None
    lines = []
    for p in sorted(glob.glob(os.path.join(d, "r.*.mca"))):
        if os.path.getsize(p) < 8192:
            continue
        lines.append(scan_region(p))
    text = "\n".join(lines) + "\n"
    if outp:
        with open(outp, "w") as f:
            f.write(text)
        print("wrote", outp)


if __name__ == "__main__":
    main()
