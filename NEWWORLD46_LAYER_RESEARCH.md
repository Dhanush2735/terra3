# `New World (46)` — `Key:layer` Phase Research Results (`2026-11-28`)

World archive inspected: `newworld46.zip` (`New World (46)`, Forge 1.20.1-47.4.10, `terraplusplus 2.0.0-alpha`, 32 non-empty `.mca` region files).

## 1. Places Visited in `New World (46)`

1. **Parade Ground, Hyderabad** (`17.4431, 78.4971` — `r.19666.-3969.mca`, 81/81 full chunks around `[629322, -126997]`)
2. **Bank Station, London** (`51.5133, -0.0889` — `r.5431.-10569.mca`, 81/81 full chunks around `[173799, -338203]`)
3. **Blackwall Tunnel (River Thames), London** (`51.50385, 0.00093` — `r.5442.-10563.mca`, 81/81 full chunks around `[174172, -337993]`)
4. **Fleet Street Courts, London** (`51.5143, -0.1070` — `r.5428.-10570.mca`, 81/81 full chunks around `[173722, -338239]`)
5. **Radcliffe Camera / Gladstone Link, Oxford** (`51.75364, -1.25380` — `r.5290.-10681.mca`, 81/81 full chunks around `[169294, -341770]`)
6. **Rajiv Chowk, New Delhi** (`r.18278.-6062.bin` — touched at session end before chunks saved)

---

## 2. Proven Working in `New World (46)` (Block-Verified)

1. **Stacked Bridges & Elevated Metro (Parade Ground, Hyderabad)**
   - **PASS:** 272 columns with 2+ stacked transport levels verified.
   - Ground street (`Y=600..601`), Sardar Patel Flyover (`layer=1`, `Y=608..610`), Metro Blue Line (`layer=2`, `Y=617..619`), and high metro viaduct (`Y=637..639`) all separated cleanly with intact headroom and no upper pier punching through a lower deck.
2. **Multi-Level Stacked Subway & Footway Tunnels (Bank Station, London)**
   - **PASS:** Up to **4 separate underground bores in a single column** verified, e.g. at `(2780796, -5411253)`:
     - Surface street intact at `Y=77` (`black_concrete`)
     - `layer=-1` footway bore at `Y=67..68`
     - `layer=-3` bore at `Y=55..56`
     - `layer=-4` bore at `Y=48..50`
     - Deep rail bore at `Y=42..44` (`gravel` + `rail`)
     - Solid rock/ceiling slabs remain intact between every level, and twin Central Line bores did not brick up each other's tracks.
3. **Under-River Road Tunnel (Blackwall Tunnel under the Thames, London)**
   - **PASS (water & riverbed untouched):** Verified across 22 sampled sub-river columns, e.g. `(2786706, -5408000)`:
     - River Thames water at `Y=59..63` + gravel/seagrass riverbed at `Y=58` (100% unbroken)
     - 7 blocks of solid rock/dirt (`Y=51..57`)
     - Tunnel ceiling (`Y=50`, `smooth_stone`), 3-block air headroom (`Y=47..49`), and `black_concrete` motorway floor (`Y=46`) with yellow/white road markings and `sea_lantern` lights.
4. **`location=underground` Buildings Hidden (Oxford)**
   - **PASS:** Gladstone Link (`way 243977516`, `building=yes, location=underground, layer=-1`) and Gladstone Link Tunnel (`way 243977518`, `building=tunnel, location=underground, layer=-2`) stayed 100% hidden below ground; Radcliffe Square lawn (`Y=126..127`) generated cleanly above them, and Mehan Tunnel (`way 62381889`) carved underground around `Y=110..113`.

---

## 3. Four Real Bugs Found in `New World (46)` (Exact Root Causes)

### Bug 1 — `tunnel=building_passage` Archways Blocked at `polished_andesite` & `oak_planks` Walls (Fleet Street)
- **Evidence in save:**
  - Peterborough Court (`way 475189353`) carved a 3-block archway through `cyan_terracotta` at `(2779564, -5411814)` (`74:smooth_stone | 75..77:air | 78..86:cyan_terracotta`), **but** left solid `75..86:polished_andesite` at both ends `(2779564, -5411813)` and `(2779571, -5411831)`.
  - Cheshire Court (`way 24810507`) placed `75:dirt_path` at `(2779558, -5411827)` and `(2779559, -5411828)`, **but** left `76..86:polished_andesite` and `76..78:oak_planks` right on top of the path, sealing the archway shut.
  - Also, `1.0m` footway half-width on diagonal passages leaves 1-block corner steps uncarved.
- **Exact code cause:** `carveBuildingPassage` skips `isBridgeDeckBlock(bs)`, and `isBridgeDeckBlock` includes `POLISHED_ANDESITE`, `OAK_PLANKS`, `SMOOTH_STONE`, and `STONE_BRICKS` — the exact blocks used for building walls and corner pillars!

### Bug 2 — Underground Ticket Halls & Indoor Basement Walls Spawning on Bank Junction Street (Bank Station)
- **Evidence in save:**
  - At `(2780808, -5411233)` (`51.51326, -0.08872`), a 1-storey `polished_andesite` box (`Y=78..82`) sits right on top of the `black_concrete` road (`Y=77`), plus 2-block stone walls appear on the street.
- **Exact OSM & code cause:**
  - `way 256573106` is tagged `building=yes, tunnel=yes, indoor=corridor, level=-0.8` (no `location=underground`, and `building` is `yes` rather than `train_station`), so `OsmLayerRules.isUndergroundBuilding` returned `false`.
  - 22 basement partition ways (`569024978`, `569025121..569025153`) are tagged `barrier=wall, indoor=yes, level=-1` (or `layer=-3`), and `WALL`/`FENCE`/`BARRIER` (`placeLinearBarrier`) does not check `underground` / `indoor=yes` + negative `level`/`layer`.

### Bug 3 — Steep Riverbank Slope Pinches Under-River Tunnel Headroom to 1 Block (Blackwall Tunnel)
- **Evidence in save:**
  - Tracing Blackwall Tunnel every 1 block from land (`bz=-5407948`, floor `Y=58`) down under the Thames (`bz=-5407968`, floor `Y=42`) found **3 step pinches** (`bz=-5407952`, `-5407959`, `-5407964`) where `tBotY` drops by `2` blocks in `1` horizontal block (`57->55`, `52->50`, `46->44`), leaving only **1 block** of vertical air overlap instead of 2+ blocks for a player to walk/drive through.
- **Exact code cause:** `placeRoadTunnel` / `placeTunnel` computes `tTopY = sy - depth` per column independently from unsmoothed `solidYs[lx][lz]`, without carving intermediate step headroom when adjacent `solidYs` drops by `>= 2` blocks.

### Bug 4 — `hasBuildingAbove` Misses Stone/Plank Floors, Putting Grass Inside Ground Floors (Oxford)
- **Evidence in save:**
  - Inside Radcliffe Camera (`(2708719..2708734, -5468309)`), upper floors sit at `Y=131` and `Y=136` (`smooth_stone`), while the ground floor at `Y=126` was overwritten with `grass_block` and tall `grass` (`Y=127`).
- **Exact code cause:** `OTHER FEATURES` (`placePark`) runs after `BUILDINGS` and calls `hasBuildingAbove`, which checks `isBuildingBlock(s) && !isBridgeDeckBlock(s)` on `sy..sy+3`. Because `SMOOTH_STONE` floor slabs are in `isBridgeDeckBlock` and `sy+1..sy+3` are hollow interior air, `hasBuildingAbove` returns `false` inside stone/plank buildings and overwrites their ground floor with park grass/flowers/trees.
