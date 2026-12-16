# `New World (48)` — E1–E3 Tunnel Edge-Case Verification Research (`2026-11-28`)

World archive inspected: `newworld48.zip` (`New World (48)`, 26 `.mca` files, **16 non-empty region files**, **`1,299` `minecraft:full` chunks** across the 3 targeted edge-case sites).
Mod build tested: `/home/user/terraplusplus-2.0.0-alpha.jar` (`SHA-256: f6e265cd6a592e5b7436923141c889ed1d0aa9c7eb6a9cf22c44f51780fda1eb`).

---

## 1. Executive Summary Across All 3 Visited Sites

| # | Site | Region Files | `full` Chunks | Inhabited Ticks | In-Game Verdict |
|---|---|---|---|---|---|
| **E1** | **Blackwall Tunnel North Riverbank Seam** (`51.504236, 0.000115`) | `r.5442..5443.-10562..-10564` | `603` | `472` (`23.6s`) | **PROVEN IN-GAME PASS** — `+7` chunk-seam wall (`49 -> 56`) replaced by exact `+1` smooth ramp (`49 -> 50`), `0` water leaks, `0` seam jumps across all `401` centerline columns |
| **E2** | **Ulmbergtunnel Crossing, Zurich** (`47.367584, 8.530431`) | `r.6372..6373.-9248..-9249` | `174` | `79` (tile cached `14:06`) | **PROVEN IN-GAME PASS** — `471 vs 474` floor collision 100% gone; `layer=-2` highway (`467..472`, 4-block air) ducks smoothly under `layer=-1` walkway (`474..478`, 3-block air) with solid rock (`473:stone`) between them |
| **E3** | **Hampstead / Belsize Twin Rail** (`51.552641, -0.174710`) | `r.5421..5423.-10582..-10583` | `522` | `68` (`3.4s` before save) | **PENDING LIVE OSM SWAP** — world was saved `3.4s` after `/tpll` (`LastUpdate=1556`, world close `1559`), while cold London Overpass was still downloading and chunks were serving the provisional Overture appetizer (`0` underground structures placed yet; surface 100% clean) |

---

## 2. Detailed Voxel Proof by Site

### A. E1 — Blackwall Tunnel North Riverbank Chunk Seam (`PROVEN IN-GAME`)

#### Exact Before vs. After at `(2786720, -5407953 -> -5407952)` (`cz = -337998 -> -337997`)
- **`New World (47)` (before fix):**
  - `(2786720, -5407953)` `[cz=-337998, lz=15]`: `49:black_concrete | 50..53:air`
  - `(2786720, -5407952)` `[cz=-337997, lz=0]`: `56:black_concrete | 57..60:air` (**`+7` block cliff wall** across the `16×16` chunk seam, `0` blocks of walkthrough air overlap)
- **`New World (48)` (after `[-20..35]×[-20..35]` cross-chunk Lipschitz halo):**
  - `(2786720, -5407953)` `[cz=-337998, lz=15]`: `45..48:tuff | 49:black_concrete | 50..53:air | 54:smooth_stone | 55..61:tuff | 62..65:stone | 66..68:sand`
  - `(2786720, -5407952)` `[cz=-337997, lz=0]`: `45..49:tuff | 50:black_concrete | 51..54:air | 55:deepslate_bricks | 56..60:tuff | 61..64:stone | 65..67:dirt | 68:red_concrete`
  - **Result:** Exact **`+1` block step (`49 -> 50`)** across the `16×16` chunk boundary with **3 full blocks of continuous walkthrough air overlap (`51..53:air`)**!

#### Continuous 1-Block-Step Longitudinal Profile Out of the Thames (`bz = -5407956 .. -5407946`)
- `(2786717, -5407956)` `[cz=-337998, lz=12]`: `floor = 45` (`46..48:air`)
- `(2786717, -5407955)` `[cz=-337998, lz=13]`: `floor = 46` (`47..49:air`, `50:smooth_quartz | 51:deepslate_bricks`)
- `(2786718, -5407954)` `[cz=-337998, lz=14]`: `floor = 47` (`48..50:air`, `51:smooth_quartz | 52:deepslate_bricks`)
- `(2786719, -5407953)` `[cz=-337998, lz=15]` *(south chunk edge)*: `floor = 48` (`49..52:air`, `53:deepslate_bricks`)
- `(2786719, -5407952)` `[cz=-337997, lz=0]` *(north chunk edge)*: `floor = 49` (`50..52:air`, `53:smooth_quartz | 54:deepslate_bricks`)
- `(2786720, -5407951)` `[cz=-337997, lz=1]`: `floor = 51` (`52..55:air`)
- `(2786721, -5407950)` `[cz=-337997, lz=2]`: `floor = 52` (`53..56:air`)
- `(2786721, -5407949)` `[cz=-337997, lz=3]`: `floor = 53` (`54..56:air`)
- `(2786722, -5407948)` `[cz=-337997, lz=4]`: `floor = 54` (`55..58:air`)
- `(2786722, -5407947)` `[cz=-337997, lz=5]`: `floor = 55` (`56..58:air`)

#### Global Region Checks (`603` `full` Chunks, `401` Buried Centerline Columns)
- **3D 2-block-tall player BFS (`bz = -5408040 -> -5407920` under River Thames & across north shore seam):** **`PASS = True`** (`2,289` walkable cells)
- **Water leaks inside tunnel bores:** **`0`**
- **Squeezed headroom (`< 3` air blocks):** **`0`**
- **Chunk-seam floor jumps (`> 2` blocks):** **`0`**

---

### B. E2 — Ulmbergtunnel Multi-Layer Crossing, Zurich (`PROVEN IN-GAME`)

#### Exact Before vs. After at Crossing Slice `bz = -4735034` (`bx = 3263040 .. 3263046`)
- **`New World (47)` (before fix):**
  - `(3263042, -4735034)`: `471:yellow_concrete | 472..473:air | 474:stone_bricks | 475..477:air | 478:white_concrete` (pedestrian floor cut through highway headroom, leaving only 2 air blocks below).
- **`New World (48)` (after unified shallowest-first pass + 1-Lipschitz cross-layer duck-under):**
  - `(3263040, -4735034)`: `467:black_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474..478:smooth_quartz` *(outer wall of upper walkway)*
  - `(3263041, -4735034)`: `467:black_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474:polished_diorite | 475..477:air | 478:white_concrete`
  - `(3263042, -4735034)`: `467:yellow_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474:stone_bricks | 475..477:air | 478:white_concrete`
  - `(3263043, -4735034)`: `467:black_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474:stone_bricks | 475..477:air | 478:white_concrete`
  - `(3263044, -4735034)`: `467:black_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474:polished_diorite | 475..477:air | 478:white_concrete`
  - `(3263045, -4735034)`: `467:black_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474:stone_bricks | 475..477:air | 478:white_concrete`
  - `(3263046, -4735034)`: `467:black_concrete | 468..471:air | 472:smooth_stone | 473:stone | 474..478:smooth_quartz` *(outer wall of upper walkway)*

#### Global Region Checks (`174` `full` Chunks, `866` Buried Centerline Columns)
- **Lower highway bore (`Ulmbergtunnel`, `layer=-2`) 2-block player BFS:** **`PASS = True`** (`1,922` walkable cells spanning `191m` N–S `[-4735136..-4734945]`)
- **Upper pedestrian bore (`layer=-1`) 2-block player BFS:** **`PASS = True`** (`572` walkable cells spanning `136m` N–S `[-4735112..-4734976]`)
- **Squeezed headroom (`< 3` air blocks) across all `866` centerline columns:** **`0`**
- **Chunk-seam floor jumps on matched layers (`-4735073 -> -4735072`):** **`0`** (`464 -> 464` and `473 -> 473`)

---

### C. E3 — Hampstead / Belsize Twin Rail (`Cold Overpass Still In-Flight When Saved`)

- **Chunk NBT forensics at `(2776338, -5417888)` (`chunk [173521, -338618]` in `r.5422.-10582.mca`):**
  - `LastUpdate = 1556` (3 ticks before world save at tick `1559`), `InhabitedTime = 68` ticks (**`3.4` seconds**).
  - Column `(2776338, -5417888)`: `40..143:calcite | 144..155:stone | 156..158:dirt | 159:grass_block | 160..174:air`.
  - Across all `522` `full` chunks in `r.5421..5423.-10582..-10583.mca`, `Y = 80..143` contains `0` underground structure blocks while the surface (`Y ≈ 155..165`) has Overture appetizer houses (`bricks`, `oak_planks`, `stone_bricks`), roads (`black_concrete`), and sidewalks (`dirt_path: 205`) with **zero surface tunnel leaks**.
- **Why:** Cold Overpass queries for North London take ~`7–25s` (`ProvisionalServing.java:9`), whereas `GEN_STRUCT_WAIT_MS = 1500ms` immediately serves the Overture appetizer (`OvertureOsmIndex`, which carries surface buildings/roads only) and swaps in the full OSM underground tunnels as soon as Overpass finishes. Exiting after `3.4s` captured the pre-swap appetizer state.
- **How to observe E3 in-game if desired:** Wait ~`15–20s` at `/tpll 51.552641 -0.174710` (until Overpass finishes and swaps the chunk, or revisit once the OSM tile is cached on disk), then run `/tp @s 2776338 124 -5417888`. Automated live-MC-1.20.1 `Bootstrap` verification (`TestTunnelAndSubwaySystem` `E3`) already passed (`123:rail` over solid `122:gravel` and `121:smooth_stone` across 3 overlapping bores).
