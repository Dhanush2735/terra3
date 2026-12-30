# `New World (47)` — Tunnel, Subway & 3D Shapes Forensic Research (`2026-11-28`)

World archive inspected: `newworld47.zip` (`New World (47)`, 111 `.mca` files, **53 non-empty region files** across **all 9 test sites**).

---

## 1. All 9 Visited Test Sites Verified in `New World (47)`

| # | Location | Coordinates | Region File(s) | `full` Chunks Scanned | Overall Verdict |
|---|---|---|---|---|---|
| 1 | **Bank Station, London** | `51.51330, -0.08890` | `r.5430..5431.-10569..-10570` | `121 / 121` | **PASS** (ghost ticket hall & walls 100% gone; stairs + concourse + stacked tubes verified) |
| 2 | **Fleet Street Courts, London** | `51.51430, -0.10700` | `r.5428..5429.-10570..-10571` | `81 / 81` | **PASS** (both Peterborough & Cheshire Court archways 100% walkable end-to-end) |
| 3 | **Blackwall Tunnel, London** | `51.50385, 0.00093` | `r.5442..5443.-10562..-10563` | `169 / 169` | **PARTIAL PASS** (0 water leaks, underwater pressure tube intact; **1 chunk-border step** found at riverbank `bz=-5407952`) |
| 4 | **Islington Canal Tunnel, London** | `51.53398, -0.10882` | `r.5429..5430.-10574..-10576` | `169 / 169` | **PASS** (400m+ brick-vaulted 2-block water channel + raised `stone_bricks` towpath) |
| 5 | **Gotthard Pass Gallery, Switzerland** | `46.64830, 8.58869` | `r.6335..6336.-9087..-9088` | `169 / 169` | **PASS** (1,047 gallery columns: uphill retaining wall + `smooth_stone` roof + open valley colonnade) |
| 6 | **Ulmbergtunnel, Zurich** | `47.36758, 8.53043` | `r.6372..6373.-9248..-9249` | `209 / 225` | **PARTIAL PASS** (straight-bore flat at `Y=466..468` under `Y=499` hill; **1 crossing-chord floor overlap** at `(3263042,-4735034)`) |
| 7 | **Hampstead / Belsize Rail, London** | `51.55241, -0.17553` | `r.5421..5423.-10582..-10583` | `169 / 169` | **PARTIAL PASS** (`RAIL_HORSESHOE` brick-rib vault + 36m deep straight bore; **floating `rail`** where twin bores differ by 1 Y) |
| 8 | **Radcliffe Square, Oxford** | `51.75364, -1.25380` | `r.5289..5291.-10680..-10681` | `121 / 121` | **PASS** (Gladstone Link hidden below `126:grass_block` lawn; underground service/pedestrian bores intact) |
| 9 | **Parade Ground, Hyderabad** | `17.44310, 78.49710` | `r.19665..19667.-3968..-3970` | `121 / 121` | **PASS** (ground street `Y=601`, flyover `Y=609`, Metro `Y=618` all stacked cleanly) |

---

## 2. Proven Fixed & Working (Block-by-Block Voxel Evidence)

### A. Bank Station (`Key:level` Ghost Building & Basement Walls Fixed + Stairs + Concourses + Stacked Tubes)
- **Exact `New World (46)` Bug 2 Coordinate `(2780807..2780808, -5411233)`:**
  - *Before (`NW46`):* `77:black_concrete | 78..82:polished_andesite` (a 1-storey underground ticket-hall box `way 256573106` with `level=-0.8` spawned right in the middle of Bank Junction road, plus 22 basement `stone_brick_wall` partitions on the street).
  - *Now (`NW47`):* `77:stone_bricks | 78..88:air` — **100% cleared from the street surface!**
- **Open Subway Entrance Mouths & Stairs (`SUBWAY_STAIRS`):**
  - At `(2780774..2780775, -5411229..-5411232)`: `73:stone_bricks | 74:polished_diorite | 75..80:air` stepping down cleanly into `72:stone_bricks | 73:polished_diorite | 74..80:air` with street railings (`74:oak_fence` / `stone_brick_wall`) and zero floating road or park blocks overhead.
- **Multi-Level Stacked Bores (`PEDESTRIAN_SUBWAY` + `SUBWAY_TUBE`):**
  - At `(2780809..2780810, -5411233)`:
    - Level 1 concourse: `64:stone_bricks | 65..68:air | 69:sea_lantern | 70:smooth_quartz`
    - Level 2 tube: `48:deepslate_bricks | 49..52:air | 53:deepslate_bricks`
    - Level 3 tube: `40:stone_bricks | 41..44:air | 45:deepslate_bricks`
  - At `(2780796, -5411253)`: surface road `77:black_concrete`, Level 1 `66..68:air`, Level 3 `49:polished_diorite | 50..52:air | 53:white_concrete`, and deep rail `33:gravel | 34:rail | 35..36:air` all separated by solid rock.

### B. Fleet Street Courts (`BUILDING_PASSAGE` Bug 1 Completely Solved)
- **Exact `New World (46)` Bug 1 Coordinates:**
  - Cheshire Court `(2779558, -5411827)`: *was* `75:dirt_path | 76..86:polished_andesite` (walled shut) -> *now* `75:stone_bricks | 76..79:air | 80..86:polished_andesite` (**4-block archway cleanly carved while upper floors `80..86` stay intact**).
  - Cheshire Court `(2779559, -5411828)`: *was* `75:dirt_path | 76..78:oak_planks` (walled shut) -> *now* `75:stone_bricks | 76..79:air | 80..83:oak_planks`.
- **Mathematical 2-Block Player BFS Walkability Test:**
  - Ran a 3D player-collision BFS (`height = 2` blocks, max step `|ΔY| ≤ 1`) from Fleet Street sidewalk (`bz = -5411809`) all the way into both Peterborough Court (`bz = -5411833`) and Cheshire Court: **both returned `PASS = True` end-to-end without breaking a single block.**

### C. Islington Canal Tunnel (`CANAL_TUNNEL` Verified Over 400+ Blocks)
- Cross-section at `bz = -5414096` (`bx = 2780233..2780243`):
  - **Boat channel (`bx = 2780233..2780240`):** `83:stone_bricks | 84..85:water (2 blocks deep) | 86..88:air (3 blocks clearance) | 89:bricks / sea_lantern | 90..96:stone`
  - **Walking towpath (`bx = 2780241..2780242`):** `83..85:stone_bricks (raised dry path alongside water) | 86..87:air | 88..89:bricks`
  - **Outer masonry wall (`bx = 2780243`):** `83..89:stone_bricks`
- Runs level (`Y = 83..86` water) for 400+ blocks right underneath houses, streets, and gardens with zero surface trenches.

### D. Gotthard Pass Avalanche Gallery (`AVALANCHE_GALLERY` Verified Across 1,047 Columns)
- Perpendicular slice across `Gotthardstrasse` at `bx = 3243958, bz = -4652722..-4652710`:
  - **Uphill mountain retaining wall (`bz = -4652710`):** `1200..1203:polished_andesite | 1204:smooth_stone` (solid 4-block wall holding back the cliff).
  - **Protected 2-lane highway (`bz = -4652721..-4652711`):** `1199:black_concrete` (with `yellow_concrete` & `white_concrete` lane markings), `1200..1203:air` (4-block vehicle clearance), and `1204:smooth_stone` + `sea_lantern` **protective snow/rockfall roof slab**.
  - **Valley cliffside colonnade (`bz = -4652722`):** `1199..1202:stone_bricks | 1203:smooth_stone` pillars alternating with open air windows overlooking the gorge.

### E. Ulmbergtunnel Straight Mountain Bore (`ARCHED_ROAD` Longitudinal Profile)
- From `bz = -4735100` to `bz = -4734940`:
  - The hill surface above (`hillTopY`) rises from **`Y = 484` up to `Y = 499`** (+15 blocks of hilltop),
  - While the tunnel roadway (`tunnelFloorY`) stays **flat at `Y = 464..468`** (overburden grows from `20m` to `32m` and back to `20m`), proving that mountain tunnels no longer rollercoaster up and down the hilltop.

### F. Underwater Pressure Tube (`UNDERWATER_TUBE` at Blackwall Tunnel)
- Under the middle of the River Thames (`(2786681..2786710, -5408044..-5407968)`):
  - `40:black_concrete | 41..44:air | 45:deepslate_bricks` (with `44:smooth_quartz` inner ring shoulders), `46..50:stone | 51..53:gravel/sand | 54..66:water`.
  - **Water leaks inside the tunnel bore across all 169 chunks: `0`.**

---

## 3. Three Remaining Edge-Case Bugs Found in `New World (47)` (Exact Root Causes)

Forensic block scanning caught **three genuine remaining tunnel edge cases** with exact coordinates and exact root causes in the code:

### Issue 1 — 7-Block Step Right on a `16×16` Chunk Border at the Blackwall Riverbank
- **Where in world:** `(2786720, -5407953)` -> `(2786720, -5407952)` (north bank of the Thames).
  - At `bz = -5407953` (chunk `cz = -337998`, `lz = 15`): `49:black_concrete | 50..53:air`
  - At `bz = -5407952` (chunk `cz = -337997`, `lz = 0`): `56:black_concrete | 57..60:air` (`step_overlap = 0` — a solid 7-block step right on the chunk seam!).
- **Why it happened:** Inside `cz = -337998` (which contains river water), the 1-Lipschitz riverbed lower envelope smoothed `lz = 15` down to `floor = 49`. Inside the next chunk north (`cz = -337997`), none of its own `16×16` cells had water (the river edge was 2 blocks south across the chunk border), so `cz = -337997` used dry-land `surfaceY = 64 -> floor = 56` without knowing water was 2 blocks away!
- **Simple fix:** Compute `tunnelSurfYs` with an **8-block border halo (`[-8..23] × [-8..23]`)** (or terrain-type water distance check via `TerraDensityFunctions`) so neighbouring dry-land chunks smoothly ramp down across chunk boundaries to meet the riverbed.

### Issue 2 — Crossing Tunnels with Different Portal Heights Can Overlap Vertically (`Ulmbergtunnel`, Zurich)
- **Where in world:** `(3263041..3263045, -4735034)`:
  - Column reads `471:yellow_concrete | 472..473:air | 474:stone_bricks / polished_diorite | 475..477:air | 478:white_concrete`.
- **Why it happened:** `Ulmbergtunnel` (`layer=-2`, long hillside bore) had its straight-bore road floor at `Y = 471`, while a shorter crossing `layer=-1` pedestrian underpass above had a higher local portal `chordY` that put its floor at `Y = 474`—only **3 blocks above** `471` instead of `8`! When the shallower pedestrian bore placed its `474` floor slab, it cut across the upper air space of the highway tunnel below, leaving only 2 blocks of air (`472..473`) under a floating slab.
- **Simple fix:** Track a per-column bitmask/range of **already-carved tunnel interior air** during the tunnel pass (processing deeper `effectiveTunnelLevel` after or protecting deeper road/rail headroom, or enforcing `upperFloorY >= lowerTopY + 1` whenever two bores cross at different `layer` values).

### Issue 3 — Parallel Twin Rail Tracks 1 Block Apart in Y Leave a Floating `rail` Block (`Hampstead`)
- **Where in world:** `(2776338..2776342, -5417888)`:
  - Column reads `121:smooth_stone | 122:air | 123:rail | 124:air | 125..126:stone_bricks` (`123:rail` has `122:air` underneath it!).
- **Why it happened:** Twin railway tracks mapped 2–3 m apart had slightly different endpoint elevations (`railY = 123` vs `railY = 122`). When the second bore carved its air interior at `Y = 122`, `TunnelGeometry.carveAirPreserveRail` refused to delete `123:rail` (good!) **but** still replaced `122` underneath that rail with `air`, leaving `123:rail` floating in mid-air!
- **Simple fix:** In `carveAirPreserveRail(w, y)`, never carve `y` to `air` if `w.get(y + 1)` is `Blocks.RAIL` (keep `y` as solid gravel/stone_bricks ballast under the rail!).
