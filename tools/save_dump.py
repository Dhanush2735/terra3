#!/usr/bin/env python3
"""Read actual blocks out of a Terra save (read-only).

Chunks are cached, so many queries against the same region are cheap.

  python3 save_dump.py point <x> <z> [yfrom] [yto]
  python3 save_dump.py top <x0> <z0> <x1> <z1> <step>       # top block + Y
  python3 save_dump.py layer <y> <x0> <z0> <x1> <z1> <step> # ascii of that Y
  python3 save_dump.py hist <x0> <z0> <x1> <z1>             # all blocks, all Y
"""
import os, sys, struct, zlib, gzip, collections

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import terra_world_reader as R

WORLD = os.environ.get("SAVE_REGION",
                       "/home/user/save/New World/region")
_cache = {}


def block_ids(nbt):
    """-> (palette_names, getter(lx,y,lz)) for one chunk."""
    secs = nbt.get("sections") or nbt.get("Sections") or []
    layers = {}
    for sec in secs:
        bs = sec.get("block_states")
        if not bs or not bs.get("palette"):
            continue
        names = [p.get("Name", "?") for p in bs["palette"]]
        data = bs.get("data")
        sy = sec.get("Y", 0) * 16
        layers[sy] = (names, data)
    return layers


def get_block(x, y, z):
    """World coords -> block name (chunk cached)."""
    key = (x >> 4, z >> 4)
    if key not in _cache:
        _cache[key] = load_chunk(*key)
    layers = _cache[key]
    if layers is None:
        return None
    sy = (y >> 4) << 4
    ent = layers.get(sy)
    if ent is None:
        return "minecraft:air"
    names, data = ent
    if data is None:
        return names[0]
    lx, ly, lz = x & 15, y & 15, z & 15
    bits = max(4, (len(names) - 1).bit_length())
    per_long = 64 // bits
    i = ly * 256 + lz * 16 + lx
    li, si = divmod(i, per_long)
    if li >= len(data):
        return "minecraft:air"
    v = (data[li] >> (si * bits)) & ((1 << bits) - 1)
    return names[v] if v < len(names) else "minecraft:air"


def load_chunk(cx, cz):
    rx, rz = cx >> 5, cz >> 5
    path = os.path.join(WORLD, f"r.{rx}.{rz}.mca")
    if not os.path.exists(path):
        return None
    raw_region = _cache.get(("_reg", rx, rz))
    if raw_region is None:
        with open(path, "rb") as f:
            raw_region = f.read()
        _cache[("_reg", rx, rz)] = raw_region
    raw = raw_region
    if len(raw) < 8192:
        return None
    idx = (cz & 31) * 32 + (cx & 31)
    entry = struct.unpack_from(">I", raw, idx * 4)[0]
    off, secs = (entry >> 8) * 4096, entry & 0xFF
    if off == 0 or secs == 0:
        return None
    ln = struct.unpack_from(">I", raw, off)[0]
    comp = raw[off + 4]
    body = raw[off + 5: off + 4 + ln]
    data = (zlib.decompress(body) if comp == 2 else
            gzip.decompress(body) if comp == 1 else body)
    return block_ids(R.NBT.parse(data))


def short(n):
    return n.replace("minecraft:", "") if n else "?"


def top_block(x, z, ystop=None):
    """Highest non-air block, scanning down from the top of the highest section
    (Terra worlds reach far above y=320 — Secunderabad's ground is around y=600)."""
    key = (x >> 4, z >> 4)
    if key not in _cache:
        _cache[key] = load_chunk(*key)
    layers = _cache[key]
    if layers is None:
        return "-", None
    if ystop is None:
        ystop = (max(layers) + 15) if layers else 320
    for y in range(ystop, -64, -1):
        b = get_block(x, y, z)
        if b and b != "minecraft:air" and b != "minecraft:cave_air":
            return short(b), y
    return "-", None


def cmd_point(x, z, yfrom=None, yto=None):
    x, z = int(x), int(z)
    if yfrom is None:
        n, y = top_block(x, z)
        print(f"top at {x},{z} = {n} @ {y}")
        yfrom, yto = (y + 4 if y else 0), (y - 40 if y else -60)
    yfrom, yto = int(yfrom), int(yto)
    prev = None
    for y in range(int(yfrom), int(yto) - 1, -1):
        n = short(get_block(x, y, z))
        if n == prev:
            continue
        print(f"  y={y:4d} {n}")
        prev = n


def cmd_top(x0, z0, x1, z1, step):
    x0, z0, x1, z1, step = map(int, (x0, z0, x1, z1, step))
    n = max(abs(x1 - x0), abs(z1 - z0)) // step + 1
    for i in range(n + 1):
        t = i / max(1, n)
        x = round(x0 + (x1 - x0) * t)
        z = round(z0 + (z1 - z0) * t)
        b, y = top_block(x, z)
        print(f"{x:>10} {z:>10}  {b:<28} y={y}")


def cmd_layer(y, x0, z0, x1, z1, step):
    y, x0, z0, x1, z1, step = map(int, (y, x0, z0, x1, z1, step))
    sym = R.SYM
    for z in range(z0, z1 + 1, step):
        row = []
        for x in range(x0, x1 + 1, step):
            n = short(get_block(x, y, z))
            row.append(sym.get("minecraft:" + n, "#" if n != "air" else "."))
        print(f"z={z:>10} " + "".join(row))


def cmd_hist(x0, z0, x1, z1):
    x0, z0, x1, z1 = map(int, (x0, z0, x1, z1))
    h = collections.Counter()
    for x in range(x0, x1 + 1):
        for z in range(z0, z1 + 1):
            for y in range(-64, 320):
                n = short(get_block(x, y, z))
                if n not in ("air", "cave_air", "void_air"):
                    h[n] += 1
    for k, v in h.most_common(40):
        print(f"{v:>9} {k}")


def cmd_counts(x0, z0, x1, z1, name):
    """count how many columns in the box have <name> as their top block"""
    x0, z0, x1, z1 = map(int, (x0, z0, x1, z1))
    n = 0
    tot = 0
    for x in range(x0, x1 + 1):
        for z in range(z0, z1 + 1):
            tot += 1
            b, y = top_block(x, z)
            if b == name:
                n += 1
    print(f"{n}/{tot} columns have {name} on top")


if __name__ == "__main__":
    a = sys.argv[1:]
    cmd = a[0]
    {"point": cmd_point, "top": cmd_top, "layer": cmd_layer,
     "hist": cmd_hist, "counts": cmd_counts}[cmd](*a[1:])
