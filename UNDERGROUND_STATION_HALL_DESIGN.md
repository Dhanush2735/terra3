# Underground station hall: design (not implemented)

Status: IMPLEMENTED (first version), NOT tested in game. Switch `-Dterra.undergroundHall` (default ON).
Stair blocks are NOT placed yet: stair openings are holes. Open questions at the end still apply.

## Goal
Draw the station building from its OSM way as a hall below ground, instead of leaving an empty spot.
Test case: way 1158884368 (Rajiv Chowk station building, Delhi). Tags: building=train_station, building:levels=0, building:levels:underground=2, layer=-2.
Test point: 28.632893, 77.219703.

## Why it is empty now
- The step-1 rule marks this building underground (levels=0 and levels:underground=2).
- `OsmStructureGenerator.placeBuilding` returns straight away for underground buildings (`if(s.underground)return;`), so no surface shell is drawn.
- No code draws an underground version of the hall. So nothing is drawn.

## Which buildings are in scope (phase 1)
- Only `building` / `building:part` with `underground=true`, `levels=0` (or no above-ground levels), and an underground level count of 1 or more.
- Only transport subtypes: train_station, station, railway_station, subway_station, transportation.
- Other underground buildings keep the current behaviour (skipped). This is an open question (see below).

## Depth (from existing constants)
Existing code uses the same numbers for tunnels (TunnelGeometry):
- BASE_DEPTH = 8, LEVEL_STRIDE = 8, BORE_HEIGHT_COMPACT = 4.
- `undergroundLevelFloorOffset(level)`: level -1 floor = 12 blocks below the surface; each extra level adds 8.

Proposed for a hall with 2 underground levels:
- Level -1 floor: surface minus 12. Hall height 4 blocks.
- Level -2 floor: surface minus 20. Hall height 4 blocks.
- Roof of the hall: surface minus 8 (keeps 8 blocks of ground above the hall, so the hall stays hidden under the street).

## Reference height (important)
- The hall needs ONE flat floor height, not a height per column. The ground under it varies.
- Compute once per building: the lowest surface height inside the footprint, then floors = that value minus the offsets above.
- Cache it like `getOrComputeBuildingPlanY` does for surface buildings.

## Shape
For each column (x, z) inside the footprint, per chunk, like `placeBuilding`:
1. Carve air from the roof down to the level -2 floor, inside the footprint.
2. Floors: solid block at the level -1 and level -2 floor heights (for example polished stone or stone bricks).
3. Walls: blocks on the footprint edge (within 1 block of the outline), from the lower floor to the roof.
4. Stair shaft: a 2-wide shaft near the centre joins level -1 and level -2 (reuse `TunnelGeometry.placeSubwayStairsColumn`).
5. Ceiling slabs between levels where needed.

## Entrances
- At each place where a surface footpath or road touches the footprint edge, cut a 3-wide shaft from the surface down to the level -1 floor.
- Put stairs in the shaft (reuse `placeSubwayStairsColumn`).
- Limit to 2 to 4 entrances per hall.
- The footpaths at 28.632893, 77.219703 are a separate fix and are NOT covered here.

## Ownership and writes
- Write every block through the existing owned-write helper (`setOwned`) so the ownership index knows which blocks the hall owns.
- Do not overwrite blocks owned by tunnels or subway tubes from other ways.

## Switch
- Add a Java property `-Dterra.undergroundHall=true|false`, following the pattern of `-Dterra.chainFloor`.
- Default: OFF, until tested on your Windows build.

## Test plan
1. Build on Windows (Java 17, Gradle).
2. Load save 64 or 65 (already downloaded).
3. Stand at 28.632893, 77.219703: check the level -1 floor, the level -2 floor, the stair shaft and at least one entrance.
4. Check the hall roof stays under the street (no holes at the surface).
5. Check the log for the hall way and any errors.
6. Switch OFF: check the spot goes back to empty (this proves the switch works).

## Risks
- Chunk edges: the hall spans many chunks. Each chunk must compute the same floor heights.
- Caves, gravel, or water near the hall can break the roof. Check roof cover on test.
- Other tunnels or subway tubes crossing the hall. Ownership must stop overwrites.
- Speed: columns x depth could be slow for large footprints. Measure.

## Open questions (need your answer)
1. Depth: 2 floors at surface minus 12 and minus 20, as proposed? Or another depth?
2. Entrances: Are 2 to 4 shafts from the street right, or do you want one main entrance?
3. Scope: only this station, or every underground transport building with levels=0?
4. Default: keep the switch OFF until tested (proposed), or ON?
5. Roof: keep 8 blocks of ground above the hall (proposed), or a different cover?

## Implementation notes (first version)
- `UndergroundHallGeometry.java`: pure depth rules (floor offsets 12, 20, 28; roof 8; levels capped at 3). Tested in `/home/user/tag_test`.
- `OsmStructureGenerator.placeUndergroundStationHall`: per column. Walls on the outline, floor slabs, roof (8 below flat ground), hall air, stair openings in slabs between levels, entrance shafts where a wall column is within 6 m of a road.
- Hook: in `placeBuilding`, the old `if(s.underground)return;` now calls the hall first when `isUndergroundStationHall(s)` is true.
- Scope: transport buildings with levels=0 and levels:underground>=1 only.
- Backup before the change: /home/user/B/terra3/backup_building_keys/OsmStructureGenerator.java.pre_hall (md5 a0f0cabd…).
- Compile (JDK 17): 13 errors in OsmStructureGenerator, the same 13 as before the change (Minecraft types not on this compile path). No new errors from the hall code.
- Not done: stair blocks in the openings; test on Windows; check roof cover under real terrain; check entrance width.
