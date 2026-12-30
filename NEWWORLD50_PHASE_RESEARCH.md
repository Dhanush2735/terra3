# Forensic World Inspection & Root-Cause Research: `New World (50)`

- **Save Inspected:** `New World (50)` (`newworld50.zip`, `9.8 MB`)
- **Jar Under Test:** `terraplusplus-2.0.0-alpha.jar` (`SHA-256: db02216c5df27e86f442d4c2ffa4b9ad9a790bcd8bfb5e00ee0fe6478eba84d8`)
- **Play Session (`level.dat` & `stats`):**
  - Total world time: `2,635` ticks (`131.75` seconds), creative mode (`playerGameType = 1`), `flying = 1`.
  - **Site 1 — Bank Station, London:** World spawn `(2780796, 200, -5411246)` (`529` full chunks across `r.5430..5431.-10569..-10570.mca`; max `InhabitedTime = 419` ticks = `21.0s` at `cx=173799, cz=-338203`).
  - **Site 2 — Hampstead, London (`/tpll 51.552641 -0.174710`):** `928` full chunks across `r.5421..5423.-10581..-10583.mca`. Player waited **`1,795` ticks (`89.8s`)** around the `/tpll` target (`cx=173521..173522, cz=-338618..-338617`), flew north to inspect multi-storey buildings around `(2776360, 160, -5418000)` (`1,026` ticks = `51.3s` at `cx=173522, cz=-338625`), and exited at `Pos = [2776346.51, 159.0, -5417856.87]`, `Rotation = [-91.95°, -15.0°]`.

---

## 1. What Improved in `New World (50)` vs `New World (49)`

| Metric (Bank Station `13x13` chunk window `cx=173793..173805, cz=-338209..-338197`) | `New World (49)` | `New World (50)` | Verdict |
|---|---:|---:|---|
| `level = -1` (`Y = 63..69`) reachable from street (3D walk BFS, no jumping) | `81.4%` | **`89.0%`** (`2,915 / 3,276`) | Improved |
| `level = -1.5..-2` (`Y = 54..62`) reachable from street | `1.5%` | **`57.3%`** (`1,212 / 2,116`) | Major jump (`38x`) |
| `level = -2.5..-3` (`Y = 45..53`) reachable from street | `4.3%` | **`79.0%`** (`3,944 / 4,993`) | Major jump (`18x`) |
| `level = -4` (`Y = 37..44`) reachable from street | `3.7%` | **`7.3%`** (`166 / 2,280`) | **STILL BROKEN** |
| `level = -5..-6` (`Y = 18..36`) reachable from street | `3.5%` | **`4.7%`** (`212 / 4,481`) | **STILL BROKEN** |
| Building interior `StairBlock` continuity (`Y > 82`, `571` blocks at Bank; `561` at Hampstead) | Sheared on diagonal walls & missing odd flights | **`99.3%` step-continuous** (`0` `head_blocked`, `4/571` `up_blocked`, `2/571` `dn_blocked`) | Step geometry works, **but see Building Defects #5A–#5C below!** |

---

## 2. All Five Confirmed Root-Cause Defects in `New World (50)`

Every remaining failure observed in `New World (50)` was traced directly from world voxels + binary `terra_chunk_index` records to exact Java lines.

---

### Defect 1 — Hampstead `5x5`-Chunk (`80m`) Missing-Tunnel Hole Right at `/tpll`
**In-world evidence (`r.5422.-10582.mca` + `data/terra_chunk_index/regions/r.5422.-10582.bin`):**
- Across `cx = 173510..173534` at Hampstead, the twin Northern Line deep-level tubes generated **`1,018` rail blocks with `0` blocked/buried rails** in `cx = 173510..173518` (west) and `cx = 173524..173534` (east) at `Y = 113..124`.
- Yet across the **exact `5 x 5` `/tpll` landing box `cx = 173519..173523` (`x = 2776304..2776383`, including target `(2776338, 124, -5417888)`)**, there are **`0` tunnels and `0` rails** — pure solid stone/calcite underground, with only provisional Overture surface roads (`black_concrete`) and buildings above — **even though the player waited `89.8 seconds` (`1,795` ticks) right on top of `cx = 173521, cz = -338618`!**
- Binary dump of `data/terra_chunk_index/regions/r.5422.-10582.bin` (`magic = 0x54505052, ver = 2`) proves `cx = 173519..173523` were stamped **`visited = 1, year = 2026`** despite never receiving Overpass structures.

**Exact Java root causes (4 compounding bugs):**
1. **`OsmStructureIndex.fetchTile` (`OsmStructureIndex.java:1571` & single-tile Overpass return path) never calls `ProvisionalServing.notifyTileArrived(...)`!** Only `fetchBatch` (`line 1468`) and `AsyncStructureManager` (`line 300`) call `notifyTileArrived`. Whenever a single `0.01°` tile is fetched (or `fetchBatch` falls back to `fetchTile` at `line 885`), provisional chunks in that tile are **never notified** that OSM landed.
2. **`TerraChunkGenerator.fetchStructuresCachedOnly` (`TerraChunkGenerator.java:871–880`) holds `RefreshEngine` hostage behind `AsyncStructureManager.getCompletedStructures(...)` when `timeEnabled == true` (the default!):**
   - Even after Overpass finishes in ~5s (`OsmStructureIndex.areTilesLoaded == true`, which is why outer chunks `cx <= 173518` and `cx >= 173524` got full tunnels during worldgen!), `EngineWorker.peekData` (`line 342`) calls `fetchStructuresCachedOnly`, which returns `null` until `AsyncStructureManager.processRetry` finishes **all 4 tiers** (`ohmDone && osmDone && vidaDone && overtureDone`).
   - At Hampstead Heath (sparse park buildings -> `needsVidaGapFill == true`), `VIDA_GIVE_UP_ATTEMPTS = 12` (`270s` = **4.5 minutes** of backoff!) + `MSFT_GIVE_UP_ATTEMPTS = 6` (`180s`) + **`ohmDone` having NO give-up limit at all (`AsyncStructureManager.java:269–280`)** blocks both `RefreshEngine` and `placementQueue` for **4.5+ minutes to infinity**!
3. **`TerraChunkGenerator.applyBiomeDecoration` (`TerraChunkGenerator.java:4242`) skips `ProvisionalServing.markServed(...)` whenever `MicrosoftIndex` already added buildings (`!all.isEmpty()` is `true` while `osmN == 0 && retry == true`)!**
4. **`TerraChunkGenerator.applyBiomeDecoration` (`TerraChunkGenerator.java:4274` & `4306`) sets `markCurrentYear = true` (`yr = 2026`) even when `retry == true` (`osmN == 0`)!** If the player closes the world before async retry finishes, `PersistentChunkRefreshIndex` believes the chunk is already complete for `2026` and never heals the missing tunnels on reload.

---

### Defect 2 — Flooded Underground Cave Aquifer Mistaken for a Surface Riverbed (`Y = -5` Subway Plunge at Bank Station)
**In-world evidence (`r.5431.-10569.mca`):**
- At Bank Station `(x = 2780795..2780796, z = -5411285..-5411251)`, a Northern Line rail bore plunges in a V-shaped `1:1` crater all the way down to **`Y = -5`** (`82` blocks below Poultry street level `Y = 76`!), burying **`32 / 2,183` rails** under `gravel` / `smooth_stone`.
- Column scan at `(2780795, -5411272)` reveals the exact culprit:
  - `76:black_concrete` (`73..75:dirt` — completely dry Central London street!),
  - `39:clay, 40:water, 41:air` — **a flooded underground cave aquifer `36` blocks beneath the dry street!**
- That same false `Y = 39` riverbed crater dragged nearby deep stairs (`UG#05` at `2780790, -5411273`, which even built open-air `stone_brick_wall` street parapets at `Y = 40..45` inside solid rock, and `UG#10` at `2780771..2780782, -5411264`, which became a `22`-block `2:1` unwalkable cliff!).

**Exact Java root cause (`OsmStructureGenerator.java:1115–1138`, `findNaturalTunnelDatumY`):**
- `findNaturalTunnelDatumY` scans downward from `demSurfaceY + 4` to `demSurfaceY - 45` (`80 -> 31`) **without stopping when it hits dry solid ground (`dirt` / `stone`) at `demSurfaceY`!**
- On dry land, it drills straight through `35` blocks of solid dirt/stone, hits `Blocks.WATER` inside an underground cave aquifer at `Y = 40` (`sawWater = true`), hits `Blocks.CLAY` at `Y = 39`, and returns **`39` as the "riverbed" datum**!
- `applyHaloLipschitzEnvelope` (`TUNNEL_HALO = 20`) then propagates that `39` datum across a `41 x 41` block funnel, dropping every tunnel and staircase in range by up to `37` blocks.
- **Fix:** In `findNaturalTunnelDatumY`, track `drySolidSeen` before `sawWater`: as soon as `>= 3` solid non-water/non-structure terrain blocks (`stone`/`dirt`/`grass_block`/`sand`/`gravel`/`tuff`/`deepslate`) are encountered while `!sawWater`, the column is **dry land** — immediately `return clampedDemSurfaceY` and never scan down into underground caves/aquifers.

---

### Defect 3 — `16x16` Chunk-Seam Guillotine on Deep & Extended Underground Stairs (`level = -4..-6` Still Cut Off at `7.3%` / `4.7%`)
**In-world evidence (`r.5430..5431.-10569..-10570.mca`):**
- Almost every deep transfer staircase (`Y <= 44`) at Bank Station terminates abruptly on a **`16 x 16` chunk boundary (`mod16 = 0` or `mod16 = 15`)** right against solid `calcite` or `smooth_quartz`:
  - `DeepStair (2780788..2780793, Y=29..41, z=-5411280..-5411269)`: cut off at **`z = -5411280` (`z mod 16 == 0`)** (`WALL_OR_CEIL(y+1=smooth_quartz, y+2=calcite)`).
  - `DeepStair (2780775..2780782, Y=41..55, z=-5411266..-5411262)`: cut off near **`x = 2780784` (`x mod 16 == 0`)**.
  - `DeepStair (2780790..2780793, Y=33..36, z=-5411184..-5411170)`: cut off at **`z = -5411184` (`z mod 16 == 0`)**, leaving a `1`-block orphan stair at `z = -5411185` (`mod 16 == 15`).
  - `DeepStair (2780800..2780806, Y=42..45, z=-5411276..-5411274)`: cut off at **`x = 2780800` (`x mod 16 == 0`)**.
  - `DeepStair (2780786..2780788, Y=42..45, z=-5411250..-5411249)` & `(2780805..2780806, Y=36..39, z=-5411250..-5411249)`: cut off at **`z = -5411248` (`z mod 16 == 0`)**.

**Exact Java root causes (3 chunk-boundary mismatches):**
1. **Un-extended bounding-box filtering (`AsyncStructureManager.java:673`, `StructureTickHandler.java:1040`, `OsmStructureIndex.java:1028`):**
   - `AsyncStructureManager.filterStructuresForChunk` uses `margin = 0.00025` (`17.3m` E–W in London!), whereas `placeSubwayStairsWay` extends short deep escalators by up to `extendBotM = 26.0m` (`+ 5.6m` lateral return gallery). When the extended stairwell crosses into the next chunk `> 17.3m` from the original `3m` OSM way, `filterStructuresForChunk` **drops the stair way completely in the next chunk**, guillotining the turnaround landing at `mod16 = 0`!
2. **Chunk-local `allBuriedTunnels` endpoint visibility mismatch (`OsmStructureGenerator.java:4696–4808`):**
   - `placeSubwayStairsWay` resolves `tBot` and `tTop` by searching `allBuriedTunnels` (the current chunk's structure list).
   - When Chunk A (generated via `applyBiomeDecoration` with `OVERLAP_MARGIN = 0.001` = `69m`) sees `tBot`/`tTop`, while neighbor Chunk B (filled via `AsyncStructureManager` with `margin = 0.00025` = `17.3m`, or >`69m` from a long corridor's bbox) **does not contain `tBot` or `tTop`**, Chunk A and Chunk B compute **completely different `lowOff`, `highOff`, `startIsBottom`, and `useReturnGallery`**, shearing the staircase right on the `16x16` chunk seam!
3. **`StructureTickHandler.placeStructuresInChunk` (`StructureTickHandler.java:461` & `1060`):**
   - Slices `entry.structures` into batches of `MAX_STRUCTURES_PER_BATCH = 50` (`line 462`), and for **every** buried tunnel in `batch`, calls `placeSingleBlock` -> `placeBuriedTunnelsSingleColumn` (`OsmStructureGenerator.java:3723`), which recomputes `colCarved` from scratch per batch and uses single-column `smoothedSingleTunnelDatumY` instead of the chunk-wide pass!

---

### Defect 4 — Underground Stair Geometry Bugs (`225 / 844` `up_blocked`: `83x JUMP_+2_TOO_STEEP`, `59x WALL_OR_CEIL(smooth_quartz)`, `48x DROP_OR_HOLE`)
Categorizing every single one of the `225` `up_blocked` underground stair blocks at Bank Station exposed 4 exact geometry bugs in `placeSubwayStairsWay` (`OsmStructureGenerator.java:4822–4980`):
1. **Diagonal corridor cardinal step into wall (`59x WALL_OR_CEIL(smooth_quartz)` + `20x DROP_OR_HOLE` on diagonal zig-zag corners, e.g. `(2780703, 68..72, -5411296..-5411293)`):**
   - On a `35°–55°` diagonal stair of `innerHW = 1.4m`, stepping `1` block in cardinal `uphillDir` (`N/S/E/W`) from an outer tread (`dist ≈ 1.2m`) moves to `dist' ≈ 1.2 + 0.707 = 1.91m > innerHW` — **straight into the diagonal `smooth_quartz` side wall**!
   - Fix: Widen diagonal stair bores (`innerHW + 0.75m` for non-axis segments) and only place `StairBlock` where `(bx + dx, bz + dz)` is also inside `innerHW` (placing flat landing/curb stone on the 1-block diagonal sawtooth pockets).
2. **Moving `refSurfY` along sloped streets (`83x JUMP_+2_TOO_STEEP`, e.g. `(2780721, 73, -5411242)`):**
   - Lines `4864` & `4875` compute `bottomY = refSurfY(bx, bz) - lowOff` and `topY = refSurfY(bx, bz) - highOff` **per column** instead of locking fixed endpoint elevations `(bottomAbsY, topAbsY)` for the stair flight. When `refSurfY` steps `+1` on the same column `exactY` steps `+1`, the stair jumps **`+2` blocks in `1` step**!
3. **`useReturnGallery` skipped when `tTop == null && highOff > 0`, skipped for `verticalDrop = 2..3` (`UG#09`, `UG#12`, `UG#26`), and `climbLen` `0.7m–4m` too short (`lines 4825–4834, 4893`):**
   - `useReturnGallery` required `tTop != null && verticalDrop >= 4`. When `highOff > 0` (underground upper level) had `tTop == null` (unmatched landing/area), `useReturnGallery` was `false`, `extendTopM` was capped at `16.0m` (squeezing `dY = 22` into `16m` -> `+2` jumps!), and extended into solid uncarved rock with no return walkway to the upper node.
   - Even when `useReturnGallery == true`, `extendBotM = Math.min(26.0, 2.2 + verticalDrop + 2.8)` subtracted `botExitExtM` (`up to 3.6m`) and `sTurnEnd` (`2.2m`), leaving `climbLen = verticalDrop - 0.8` (and capped at `20.2m` for `24`-block drops!), guaranteeing `+2` step jumps. `extendBotM` must be `sTurnEnd + verticalDrop + botExitExtM + 1.5` (uncapped up to `38m`, with matching chunk-filter margin!).

---

### Defect 5 — Three Building & Building-Stairwell Defects Found In-World at Hampstead & Bank Station
While the axis-aligned switchback flights themselves had `0` `head_blocked` stairs (`99.3%` internal continuity), inspecting the actual buildings where the player flew at Hampstead (`(2776356..2776366, 159..178, -5418001..-5417996)` and `(2776322..2776346, 158..173, -5417857)`) and Bank Station uncovered **3 major building defects**:

1. **Defect 5A — Pitched Roofs Wiped to `AIR` Immediately After Placement (`OsmStructureGenerator.java:1484–1492`):**
   - Line `1485` calls `placeRoof(...)`, which places gabled/hipped/pyramidal/mansard roofs at `roofBaseY + rise` (`rise = 1..roofH`, placing nothing at `roofBaseY` in the interior).
   - **Immediately on lines `1487–1492`**, `for (int y = wallHeight + 1; y <= wallHeight + 5; y++) setOwned(chunk, pos, AIR, false);` **deletes the entire pitched roof back to `AIR`**!
   - Result verified at Hampstead `(2776358..2776364, 174..178, -5418000)`: every gabled/hipped multi-storey building is **completely roofless / open to the sky**, with top-floor stairs (`174:stone_stairs[E]`) and floating `178:lantern` blocks exposed to open air!
2. **Defect 5B — Per-Column `baseY` Shears Floors, Windows & Stairwells on Hilly Ground (`OsmStructureGenerator.java:1433`):**
   - `int baseY = surfaceY + layerOffset;` uses each `(bx, bz)` column's individual ground height instead of a single building-wide foundation datum (`min`/`median` ground `Y` + solid foundation plinth underneath).
   - Verified at Hampstead `x = 2776364, z = -5418001` (`floors at Y = 160, 165, 170, 175`) vs `z = -5418000` `1` block away (`floors at Y = 159, 164, 169, 174`): every floor slab, window band, and any stairwell straddling a terrain step **shifts up/down by `1+` blocks mid-room**!
3. **Defect 5C — Inaccessible Building Entrances (`IRON_DOOR` With No Opener + All Doors Hardcoded `FACING=NORTH` Across `1.4m` Walls, `OsmStructureGenerator.java:320–355, 1600–1618, 6006–6104`):**
   - Every commercial, office, industrial, school, hospital, hotel, and station style (`comStyle`, `indStyle`, `eduStyle`, `hosStyle`, `hotStyle`, `staStyle`) places **`Blocks.IRON_DOOR` with no button or pressure plate** — players literally cannot open the door to enter the building and use the stairs!
   - Every door constant (`OAK_DOOR_L`, `IRON_DOOR_L`, `SPRUCE_DOOR_L`) leaves `DoorBlock.FACING` at its default **`NORTH`** (`100%` of the `62` doors at Hampstead and `44` doors at Bank Station are `facing=north`!), and `WALL_THICKNESS_M = 1.4m` is often `2` blocks thick on angled walls without carving a clean 2-block-high entrance vestibule through the full wall thickness.

---

## 3. Recommended Phase 3 Fix Plan (Ready When Requested)

1. **Instant Overpass Swap & Cold-Start Integrity (`OsmStructureIndex.java`, `TerraChunkGenerator.java`, `AsyncStructureManager.java`):**
   - Call `ProvisionalServing.notifyTileArrived(minLat + TILE_DEG / 2, minLon + TILE_DEG / 2)` inside `OsmStructureIndex.fetchTile` (both `api.osm.org` and Overpass paths).
   - In `TerraChunkGenerator.applyBiomeDecoration`, whenever `retry == true` (`osmN == 0`), **never** set `markCurrentYear = true`, and **always** register `ProvisionalServing.markServed` when fast-tier content (`msftN > 0`, `vidaN > 0`, or Overture appetizer) was placed.
   - Bound `ohmAttempts` in `AsyncStructureManager.processRetry` (just like `VIDA_GIVE_UP_ATTEMPTS` and `MSFT_GIVE_UP_ATTEMPTS`), and at modern years (`year >= 2020`) allow `fetchStructuresCachedOnly` / `ProvisionalServing` swap to serve resident `OsmStructureIndex` immediately without waiting 4.5 minutes for optional ML building gap-fill shards.
2. **Dry-Land Guard in `findNaturalTunnelDatumY` (`OsmStructureGenerator.java:1115`):**
   - Stop downward riverbed scanning as soon as `>= 3` dry solid terrain blocks are seen above any water, completely eliminating underground cave-aquifer craters (`Y = -5` rail plunge at Bank Station).
3. **Chunk-Invariant Deep & Diagonal Underground Stairs (`OsmStructureGenerator.java`, `TunnelGeometry.java`, `AsyncStructureManager.java`, `StructureTickHandler.java`):**
   - Increase `AsyncStructureManager.filterStructuresForChunk` & `StructureTickHandler` margin from `0.00025` (`17m`) to `0.0008` (`~55m` E–W, matching `OVERLAP_MARGIN = 0.001`) and cache resolved stair plans (`lowOff, highOff, startIsBottom, useReturnGallery, extendBotM, extendTopM, fixedBottomY, fixedTopY`) by `s.osmId` so every chunk renders the exact same unbroken staircase across `16x16` chunk seams.
   - Fix `extendBotM = sTurnEnd + verticalDrop + botExitExtM + 1.5` (uncapped to `40m`), enable `useReturnGallery` whenever `highOff > 0 && usableRun < verticalDrop` (even if `tTop == null`, returning cleanly to the upper node at `topY`, and for `verticalDrop >= 2`), lock fixed endpoint `bottomY`/`topY` along each stair flight, and widen diagonal stair bores so cardinal treads never face into a diagonal `smooth_quartz` wall.
4. **Whole-Building Flat `baseY`, Intact Pitched Roofs, and Openable Oriented Doors (`OsmStructureGenerator.java`):**
   - Compute and cache one uniform `baseY` per building (`s.osmId` / footprint centroid + corners) with a solid foundation plinth filling down to `surfaceY` on sloped hills.
   - Remove the destructive post-roof `wallHeight + 1 .. wallHeight + 5` `AIR` wipe (clear trees *before* `placeRoof`, or starting above `roofBaseY + roofH + 1`).
   - Replace un-openable `IRON_DOOR` with openable doors (or open `2x3` glass/archway lobbies on commercial/station buildings), orient `DoorBlock.FACING` perpendicular to `doorEdge`, and punch the doorway cleanly through the full `WALL_THICKNESS_M` wall thickness to connect outside street -> ground floor -> interior stairwell.
