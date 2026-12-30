# Forensic Research Report: `New World (49)` & `latest.log` (Phase 2 Stairs & Escalators)

- **Tested JAR:** `/home/user/terraplusplus-2.0.0-alpha.jar` (`SHA-256: 79acb5e68489a502e4c067933acc708597270c6d927c824606268311bae8c3c7`)
- **World Save:** `New World (49)` (`newworld49.zip`), `Time = 439` ticks (`21.95s`), `154` `minecraft:full` chunks (`cx = 173793..173805`, `cz = -338209..-338197` -> `x = 2780688..2780895`, `z = -5411344..-5411137`)
- **Player Location:** Bank Station, London — `Spawn = (2780796, 200, -5411246)`, `Pos = (2780805.5, 78.0, -5411239.5)`, `Rot = [0.0, 0.0]`
- **Voxel Census in `154` `full` chunks:** `1,570` `StairBlock`s across `54` connected 3D clusters (`659` underground `Y < 74`, `387` surface `Y = 74..82`, `524` upper building floors `Y > 82`), `202` unique `TUNNEL SHAPE` ways (`61` `SUBWAY_STAIRS` + `141` `PEDESTRIAN_SUBWAY` / `SUBWAY_TUBE`).

---

## Executive Summary: What Worked vs. The 6 Proven Defects

### What Worked In-Game
1. **Street-to-Concourse Subway Entrances (`level=-1;0`):** All major Bank Station street entrances (`163637234`, `256572538`, `256572539`, `282981643`, `569025167`, etc.) extended cleanly to `effLen = 13–14m`, carved `4`-block headroom (`STAIR_AIR_CLEARANCE = 4`), faced uphill accurately under BTE `ModifiedAirocean`, and connected `81.4%` (`1,404 / 1,725` cells) of the `level=-1` (`Y = 65`) concourse to the street (`Y = 77`) with zero jumping required.
2. **Long 1:1 Escalators (`rawLen >= verticalDrop`):** Long escalators such as `569024989` (`level=-3;-1`, `14m`, `Y = 65 -> 49`) generated continuous 45° `POLISHED_ANDESITE_STAIRS` flights with `SEA_LANTERN` lighting and `4`-block air clearance.

### Underground Reachability Breakdown from Street `(2780805, 77, -5411239)`
| Elevation Band | Station Layer | Generated Standable Cells | Walkable via Stairs/Slabs | Walkable w/ 1-Block Jump |
|---|---|---:|---:|---:|
| `Y = 65..69` | `level = -1` Ticket Hall | `1,725` | **`1,404` (`81.4%`)** | `1,486` (`86.1%`) |
| `Y = 55..59` | `level = -2` Central / Circle & District | `2,429` | **`37` (`1.5%`)** | `37` (`1.5%`) |
| `Y = 45..49` | `level = -3` Lower Concourse | `2,588` | **`112` (`4.3%`)** | `1,114` (`43.0%`) |
| `Y = 40..44` | `level = -4` Northern / W&C Concourse | `1,674` | **`0` (`0.0%`)** | `0` (`0.0%`) |
| `Y = 25..39` | `level = -5/-6` Northern / DLR Platforms | `4,415` | **`0` (`0.0%`)** | `0` (`0.0%`) |

---

## Defect #1 (Critical — Underground Stairs): Short Inter-Level Stairs (`tBot != null && tTop != null`) Collapse Into Unwalkable Multi-Block Vertical Cliff Shafts
- **In-Game Voxel Evidence (`New World (49)`):**
  - **Shattered Stair `#11/#14/#17`** (`x = 2780788, z = -5411194..-5411192`): Single isolated `^N` stairs at `Y = 64`, `Y = 59`, and `Y = 54` separated by **5-block vertical drops**.
  - **Shattered Stair `#8/#12/#16/#19`** (`x = 2780845, z = -5411165..-5411160`): Single isolated stairs at `Y = 65 -> 61 -> 56 -> 51 -> 47` (**4–5 block vertical cliffs**).
  - **Deep Stair `#4`** (`x = 2780771, z = -5411229..-5411224`): Steps jump **2 blocks vertically per horizontal block** (`Y = 52 -> 50 -> 48 -> 47 -> 45`), impossible to walk or jump up (`upBlk = 30`).
- **Log Evidence (`latest.log`):**
  - `569027669`: `level=-2.5;-1, lowOff=28b, highOff=12b, rawLen=2m, effLen=2m` (**16-block drop in 2m**).
  - `430750602`: `level=-4;-3.3, lowOff=36b, highOff=12b, rawLen=4m, effLen=4m` (**24-block drop in 4m**).
  - `569027667`: `level=-4;-2.5, lowOff=36b, highOff=28b, rawLen=2m, effLen=2m` (**8-block drop in 2m**).
  - `569025005`: `level=-2;-1.8, lowOff=20b, highOff=12b, rawLen=3m, effLen=3m` (**8-block drop in 3m**).
- **Exact Root Cause (`OsmStructureGenerator.java:4538-4585`):**
  1. `extendTopM` is gated on `tTop == null` (`OsmStructureGenerator.java:4539`). Whenever **both** endpoints connect to underground tunnels (`tBot != null && tTop != null`), `extendTopM = 0` and `effLen == rawLen` (`2m–4m`).
  2. When `verticalDrop > climbLen` (e.g. `16b` drop over `2m`), `exactY` jumps by `4–8` blocks between adjacent `(bx, bz)` columns, while `stepDelta = Math.min(1.0, ...)` only places **one** `StairBlock` at `highInt` per column — turning the stairwell into disconnected ledges in a vertical pit and severing `100%` of `level=-4/-5` and `98.5%` of `level=-2`.

---

## Defect #2 (Critical — Underground Depth Quantization & Endpoint Snapping): `25 / 61` (`41%`) of `SUBWAY_STAIRS` Collapse to `lowOff == highOff` (`0`-Rise Flat Corridors)
- **Log Evidence (`latest.log`):** **25 out of 61** `SUBWAY_STAIRS` ways logged identical `lowOff` and `highOff` (zero stairs placed!):
  1. **Fractional sub-level chains flattened (`18` ways):** Bank Station maps multi-flight stairs as decimal sub-levels (`-1.0 -> -1.2 -> -1.3 -> -1.4 -> -1.5 -> -1.6 -> -1.7 -> -1.8 -> -2.0` on ways `569025005..569025023`, and `-4.0 -> -4.4 -> -4.8 -> -5.2 -> -5.6 -> -6.0` on ways `569024740..569024757`, plus `-1;-0.5`, `-3;-2.5`, `-3.7;-3`, `-5.5;-5`). Because connected intermediate landings (`PEDESTRIAN_SUBWAY` ways `569025006..569025021`) compute depth via integer `OsmLayerRules.effectiveTunnelLevel` (`Math.ceil`), all landings `-1.1 .. -1.8` quantize to `effLvl = 1 -> depth = 8b -> floorOff = 12b` (or `layer=-1 -> 12b`). Then `placeSubwayStairsWay` (`OsmStructureGenerator.java:4482`) unconditionally trusts `aStart` and `aEnd` from `tunnelFloorOffsetFor`, collapsing `startOff = 12b, endOff = 12b` on 7 flights and dumping the entire `8b` cliff onto the single `3m` way `-2;-1.8`!
  2. **Endpoint snapping overrides explicit `level=-4;-3` (`457321308`):** Way `457321308` has explicit `level=-4;-3`, yet `endpointConnectedTunnel` (`OsmStructureGenerator.java:3212`) always picks the **shallowest** tunnel (`if (d < bestDepth)`) at each node rather than matching the stair's lower/upper `level=*` bounds — snapping both ends to `28b` (`lowOff=28b, highOff=28b`), and on `430750602` (`level=-4;-3.3`) snapping the upper end to a `layer=-1` (`12b`) corridor (`lowOff=36b, highOff=12b` = `24b` cliff!).
  3. **Escalators & steps with `level=null` or single `level=-1` (`652398212` `20m escalator`, `652398210` `10m escalator`, `358927800` `7m steps`):** Both endpoints touch `layer=-2, level=null` corridors (`depth=16b`), yielding `lowOff=20b, highOff=20b` — a 20-meter flat corridor with zero escalator steps.
  4. **Hyphen typo in multi-part `level=-2;-1-5` (`569024924`):** `OsmLayerRules.parseLevelBounds` (`OsmLayerRules.java:123`) splits `-1-5` as range `-1` to `5` (`max = +5.0`!), breaking `lb[1] < 0.0`.

---

## Defect #3 (High — Bore Intrusion & Blocked Escalators): `pinnedTight` / `allowStepInBore = true` Slams Solid `STONE_BRICKS` Through Open Escalator & Subway Tube Bores
- **In-Game Voxel Evidence (`New World (49)`):**
  - **Blocked Escalator `#13`** (`x = 2780824..2780826, z = -5411197..-5411195, Y = 61..62`): `6` `POLISHED_ANDESITE_STAIRS` treads have solid `STONE_BRICKS` at `Y = 64` (`dy = 2` and `dy = 3` directly overhead) and `SMOOTH_STONE`/`POLISHED_DIORITE` at `Y = 65`, completely sealing the escalator (`headBlk = 6`).
  - **Blocked Escalator `#6`** (`x = 2780785..2780787, z = -5411204..-5411203, Y = 55`): Blocked at `dy = 2, 3` by `STONE_BRICKS` (`headBlk = 2`).
  - **Escalator `#10` intruding into Central Line Tube** (`x = 2780810..2780813, z = -5411250, Y = 49..52`): Escalator `#10`'s `STONE_BRICKS` backing cuts directly across the carved bore above the `Central Line - Westbound` (`308705378`) rails (`Y = 50`).
- **Exact Root Cause (`TunnelGeometry.java:650-657` & `OsmStructureGenerator.java:4552, 4593`):**
  - When `tBot != null && tTop != null && (rawLen - botClearM - topClearM) < verticalDrop` (which is **even true on flat `lowOff == highOff` stairs** where `verticalDrop = Math.max(1, 0) = 1` and `rawLen = 1..4m`!), `pinnedTight` is `true` and passes `allowStepInBore = true` to `placeStepBlockNoWater`.
  - `placeStepBlockNoWater` (`TunnelGeometry.java:650`) **bypasses `w.isCarvedBore(y)`**, overwriting already-carved escalator headroom and subway train bores with solid `STONE_BRICKS` + landing stone!

---

## Defect #4 (High — Multi-Storey Building Interior Stairs): Diagonal-Edge Parameterization Shears Flights Off-Grid & Courtyard/Narrow Buildings Lose All Odd Flights
- **In-Game Voxel Evidence (`New World (49)`):**
  - **Missing-Flight Building `#44/#52`** (`x = 2780780, z = -5411227..-5411223`): Has even-floor flights (`Floor 0->1` at `Y = 78..81` and `Floor 2->3` at `Y = 88..91`), **zero odd-floor stairs (`Floor 1->2` at `Y = 83..86`)**, and a **100% solid unpierced floor slab at `Y = 87`**, making upper floors completely unreachable!
  - **Diagonal-Sheared Building `#41`** (`x = 2780831..2780835, z = -5411202..-5411195`, right in front of the player): At `x = 2780833`, `Y = 79..80` (`^N`) steps North directly across the diagonal `dEdgeM` boundary into `laneB` (`Y = 83..84 ^S`), while `Y = 81..82` shift sideways into `x = 2780832, 2780831` and terminate `0` blocks from the exterior glass/brick wall (`x = 2780830`) with zero landing.
  - Across `18` multi-storey building stair clusters, `13` have `upBlk > 0` or `dnBlk > 0` where treads meet walls or sheared lane boundaries.
- **Exact Root Cause (`OsmStructureGenerator.java:1636-1685`):**
  1. `laneA` (`dEdgeM in [1.0, 2.75)`) and `laneB` (`dEdgeM in [2.75, 4.5)`) and `k = floor(uAlong + 2.5)` are computed in **rotated continuous geo-space** parallel to `stairEdge = findLongestEdge(s)`, whereas Minecraft `StairBlock`s can only face cardinal `+X/-X/+Z/-Z`. On diagonal London streets (`25°–60°`), walking in `stairAB`'s cardinal direction walks **diagonally out of `laneA` into `laneB` or `isWall`** mid-flight!
  2. In narrow wings or courtyard buildings (`s.innerRings`), `laneB` (`2.75..4.5m` from `stairEdge`) hits the opposite/courtyard wall (`edgeDist < WALL_THICKNESS_M` -> `isWall = true`, `isInterior = false`), **silently skipping `laneB` on all odd floors**!
  3. Neither end of `uAlong in [-2.5, +2.5)` verifies a clear interior landing cell at `k = -1` and `k = 5`.

---

## Defect #5 (High — UX / Chat Flood & False Surface Evacuation): Underground `"Bank and Monument Tube Station (building and tunnels)"` Triggers `85` Chat Warnings & Roof-Teleport Timer
- **Log & World Evidence (`latest.log` lines `3639..6729`):**
  - Immediately upon spawning at `(2780805.5, 78.0, -5411239.5)`, the player's chat was flooded with **`85` warning messages** (`17x` at `30s`, `17x` at `25s`, `17x` at `20s`, `17x` at `15s`, `17x` at `10s`):
    `[Terra++] A structure is emerging here ("Bank and Monument Tube Station (building and tunnels)"). Move away within 30 seconds!`
- **Exact Root Cause (`StructureTickHandler.java:705-805`):**
  1. `OsmStructureGenerator.placeBuilding` (`line 1432`) rightly skips `if (s.underground) return;`, so underground station polygons never build above ground.
  2. However, `StructureTickHandler.isAnyPlayerInFootprint` (`line 706`), `warnPlayersInFootprint` (`line 743`), and `teleportPlayersToRoof` (`line 795`) **forgot `if (s.underground) continue;`**! Because the underground Bank & Monument station multipolygon spans all `17` chunks within `64` blocks of the player, **all `17` chunks** entered the `30s` grace delay, spammed `17` duplicate chat lines every `5s` (no per-player/per-tick deduplication), and after `30s` would needlessly call `teleportPlayersToRoof`!

---

## Defect #6 (Medium — Log Flood / I/O Stutter): `12,652` `PLACEMENT_TEST duplicate input` `WARN` Lines (`83%` of `latest.log`)
- **Log Evidence (`latest.log`):** `12,652` out of `15,253` total lines (`83.0%` of the `2.6 MB` log in a 22-second session!) are:
  `WARN [Terra++Generator/]: PLACEMENT_TEST duplicate input chunk=[173799,-338203] feature=geo:51513528:-88858:... type=BUILDING`
- **Exact Root Cause (`TerraChunkGenerator.java:2483-2492`):**
  - Non-OSM fallback buildings (`s.osmId == 0L`, e.g. Microsoft / Overture / merged building footprints) key on `geo:minLat:minLon:maxLat:maxLon` and appear multiple times in a single chunk's merged `structures` batch, logging an unconditional `LOGGER.warn(...)` **per duplicate feature per chunk** (`~20–80` `WARN` lines per chunk across `625` chunk placements) instead of deduplicating the batch or summarizing at `DEBUG` like `repeated` on line `2503`.

---

## Implemented Fixes & Verification (`New World (49)` Resolution Build)

All 6 defects above have been fixed in source, verified with live Minecraft 1.20.1 `Bootstrap` + 3D player walkability BFS tests (`74 / 74` passed, `0` failed in `tools/TestTunnelAndSubwaySystem.java`), and compiled into `/home/user/terraplusplus-2.0.0-alpha.jar` (`SHA-256: db02216c5df27e86f442d4c2ffa4b9ad9a790bcd8bfb5e00ee0fe6478eba84d8`):

1. **Out-and-back U-turn stairwell + parallel return gallery (`OsmStructureGenerator.placeSubwayStairsWay`, `TunnelGeometry.placeSubwayReturnGalleryColumn`):** Short/tight underground inter-level stairs & escalators (`tTop != null && verticalDrop >= 4 && usableRun < verticalDrop - 0.35`) extend past `tBot` into untouched rock at `1:1` walkable steps (`4`-block air clearance), turn around on a flat landing at `topY`, and walk back along a lit side return gallery at `topY` directly into `tTop` (`S8`, `S10` 3D player BFS verified).
2. **Zero-flat `SUBWAY_STAIRS` & fractional sub-level alignment (`OsmLayerRules.parseLevelBounds`, `OsmStructureGenerator.tunnelCrownDepthBlocks` / `endpointConnectedTunnelNearOffset`):**
   - `parseLevelBounds` normalizes OSM list typos like `"-2;-1-5"` -> `[-2.0, -1.5]` while preserving standalone hyphen ranges (`"-2-32"`, `"-3--1"`).
   - `PEDESTRIAN_SUBWAY` corridors with negative `level=*` sit at exact fractional depths (`undergroundLevelFloorOffset(lb[0]) - boreH`, down to `-6.5`), and `RAILWAY` tubes honour deep `level=-6` (`48b` crown / `52b` invert).
   - Multi-level stairs match incident tunnels nearest their `level=*` target offsets (`<= 4b`), `0.1`-delta stairs (`-1.5;-1.4`) guarantee `>= 1` step, and untagged/equal-corridor escalators (`652398212`, `358927800`) step up by `LEVEL_STRIDE` instead of flattening (`S9` verified).
3. **Carved-bore & rail protection (`TunnelGeometry.placeSubwayStairsColumn`, `OsmStructureGenerator.tunnelSortPriority`):** Removed `allowStepInBore` (`placeStepBlockNoWater`) so step backing and treads always go through `placeSolidNoWater` (never sealing already-carved escalator/tunnel air bores or `Blocks.RAIL`), and sorted deeper `SUBWAY_STAIRS` ahead of shallower crossing stairs (`S10` verified).
4. **Axis-aligned integer-grid `(bx, bz)` building stairwells (`OsmStructureGenerator.getOrComputeBuildingStairPlan` / `placeWallColumn`):** Cached per-building cardinal stair plan (`laneW = 2` spacious or `laneW = 1` compact fallback for narrow/courtyard wings) verified cell-by-cell (`k in [-1..5], w in [0..totalW-1]`) strictly inside `s.containsPoint`, `edgeDist >= WALL_THICKNESS_M + 0.12`, and clear of `s.innerRings` (`S11` 45-degree rotated 4-storey building 3D player BFS `Y=70 -> 75 -> 80 -> 85` verified).
5. **Underground footprint skip & warning deduplication (`StructureTickHandler.java`):** Added `if (s.underground) continue;` in `isAnyPlayerInFootprint`, `warnPlayersInFootprint`, and `teleportPlayersToRoof`, plus `80`-tick per-player/per-building chat warning deduplication across multi-chunk buildings.
6. **Batch deduplication & `StairBlock` ownership (`TerraChunkGenerator.java`, `StructurePlacementQueue.java`, `StructureTickHandler.java`):** Added `deduplicateStructures` (collapsing duplicate `osmId` and `osmId == 0` `geo:...` footprints before placement), downgraded `placementDuplicateTest` duplicate-input logging from `WARN` spam to `DEBUG`, and added `s.getBlock() instanceof StairBlock` + `Blocks.RAIL` to `isStructureBlock` (`S12` verified).

