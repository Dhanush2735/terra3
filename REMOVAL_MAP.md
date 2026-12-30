# Removal map: underground handling for Buildings, Roads and paths, Rail, Waterways

> **2026-12-22:** the owner asked for the old Terra3 underground code back, and it is back. Most of what this log lists as removed is in the project again. The station hall (`UndergroundHallGeometry.java`) is not, because the old version did not have it. `SurfaceCovers.java` is gone. See `CURRENT_HANDOFF.md`.

Scope (user, confirmed): remove underground handling only. Surface features for these four
categories stay. Delete whole files: `TunnelGeometry.java`, `UndergroundHallGeometry.java`.
Remove underground branches in `OsmStructureGenerator.java`, `OsmStructureIndex.java`,
`OsmLayerRules.java`. Surface helpers already moved to `SurfaceCovers.java` (kept).

Backup before removal: `backup_remove_underground_20261214_1328/` (pre-redirect copy of the
17 OSM files). Current workspace = that backup + 6 surface redirects to `SurfaceCovers`
+ `TunnelGeometry.ColumnWriter extends SurfaceCovers.ColumnWriter`.

Not on disk (memory said implemented; grep finds nothing): constant-floor
(`floor 12 at -1, +8 per layer`), `applyBuildingLayerDepth`, footpath building-layer switch,
hall option A. Removal makes these moot. Report to user.

## Line-level inventory (current workspace, as read)

### OsmStructureGenerator.java
- Constants: 146–149 (`TUNNEL_DEPTH`, `TUNNEL_HEIGHT`, `TUNNEL_LEVEL_STRIDE` use TunnelGeometry).
- Hall: 1855–1965 (`UNDERGROUND_HALL_ON`, `isUndergroundStationHall`, `isHallFloorSlab`,
  `isHallAir`, `isHallStairOpening`, `isNearHallRoad`, `placeUndergroundStationHall`);
  hall hook in `placeBuilding` 1980–1982; `UndergroundHallGeometry.` refs 1874–1942.
- Chunk pass tunnel calls: 855–882 (`s.tunnel||s.underground` gates), 890
  (`promoteUntaggedTunnelEntranceStairs`), 937 (`computeCrossChunkTunnelSurfYs`),
  1010 (`placeUnifiedTunnel`), 1135 (`carveBuriedDoorPorches`), 1146 (`placeRailway` call).
- Tunnel helper block: 1356 `carveBuriedDoorPorches`, 1463 `findNaturalTunnelDatumY`,
  1510–1660 (`TUNNEL_HALO`, `fallbackUnloadedTunnelDatumY`, `computeCrossChunkTunnelSurfYs`,
  `smoothedSingleTunnelDatumY`), 4160–4560 (subway stair plan record/caches, `tunnelSortPriority`,
  `osmTunnelWriter` 4235, `tunnelChordProfile`, `resolvedTunnelShape`, `tunnelCrownDepthBlocks`,
  `endpointTouchesTunnel`, `endpointTunnelDepth`, `tunnelFloorOffsetFor`,
  `undergroundLevelFloorOffset`, `promoteUntaggedTunnelEntranceStairs`, `tunnelInnerHalfWidth`).
- Tunnel placement: 4565 `placeUnifiedTunnel`; 4773 `placeBuriedTunnelsSingleColumn`
  (call sites 4807, 4964, 4983, 4999, 5009).
- Stairs: 5637 `interiorStairwellBlock`, 5691 `stepStairState`, 5721–5830 building stair plans
  (check: may be surface building stairs, keep unless tunnel-only), 5994 `tunnelSurfYAtNode`,
  6046 `resolveSubwayStairPlan`, 6255 `placeSubwayStairsWay` and its `osmTunnelWriter` calls
  (6375, 6384, 6411, 6448).
- Railway: 4097 `placeRailway` (tunnel branch 4109–4110 calls `placeUnifiedTunnel`; surface stays).
- Road: 3962 `placeRoadNearest` (tunnel checks 3988, 4003, 4057).
- Footway: 6731 `placeFootway` (tunnel checks 6737, 6744, 6772).
- Surface-but-flagged: 3803, 3818, 4075, 5130, 5337, 6501, 6786, 6801, 7312–7591, 8151 — these
  are `!underground` / `!tunnel` filters. Keep the surface behaviour; delete only the
  underground arm of each check.

### OsmStructureIndex.java
- `tunnel = OsmLayerRules.isBuriedWay(...)` ~3344; subway tunnel branch ~3478–3486
  (`isBuriedSubway`, `deepestUndergroundLevel`); `subwayStairs` ~4065; `effectiveTunnel` ~4080;
  `parsed.underground` assignments ~4125–4150 (buildings, roads/rail, non-building);
  `resolveTunnelShape` call ~4153.

### OsmLayerRules.java
- Predicates used only by underground logic: `isBuriedWay`, `isBuriedSubway`, `isSubwayStairs`,
  `isUndergroundBuilding`, `isFullyUndergroundByLevelTags`, `spansGroundToUnderground`,
  `deepestUndergroundLevel`, `isUndergroundLocation`, `isUndergroundNonBuildingFeature`,
  `levelBoundsForDepth`, `effectiveTunnelLevel`, `resolveTunnelShape` (tunnel shapes).
- Keep: `isSurfacePassage` (building passages, surface), `isAvalancheProtector` (surface gallery),
  `isEscalator`, `parseHandrailMode`, `isUpperIndoorLevel`, `buildingLevelFallback`, layer clamp.

## Order of edits (one file at a time, syntax check after each)
1. `OsmStructureIndex.java`: force `tunnel=false`, `underground=false`, `subwayStairs=false`,
   `tunnelShape=NONE` for the four categories. Remove the underground arms. Keep bridges.
2. `OsmLayerRules.java`: delete the underground-only predicates after callers are gone.
3. `OsmStructureGenerator.java`: delete hall block and hook; delete tunnel placement, datum,
   stair, subway functions; remove call sites; replace `!underground` filters with surface-only
   behaviour; drop `TunnelGeometry.` / `UndergroundHallGeometry.` refs.
4. Delete `TunnelGeometry.java` and `UndergroundHallGeometry.java`.
5. Check other files: `StructureTickHandler`, `OsmBlockMappingRegistry`, `FootprintAlignment`,
   `AsyncStructureManager`, `ChainFloorResolver`.
6. JDK 17 `javac` syntax check per file. Full build only on the Windows machine.

## Progress log
- DONE step 1 (`OsmStructureIndex.java`): removed `isBuriedWay` flag, subway-tube arm (`isBuriedSubway`), canal-tunnel arm (`isNavigableCanalTunnel`), subway-stairs flag, `effectiveTunnel` (now false), underground flags for buildings and road-like types (ROAD, FOOTWAY, CYCLEWAY, RAILWAY, RUNWAY, CANAL_TUNNEL). `parsed.buildingPassage = surfacePassage`.
- DONE step 2a (`OsmLayerRules.java`): removed CANAL_TUNNEL and subway-stairs arms in `resolveTunnelShape`.
- DONE step 3a (`OsmStructureGenerator.java`): removed station hall block (`UNDERGROUND_HALL_ON` … `placeUndergroundStationHall`) and its hook in `placeBuilding`. No `UndergroundHallGeometry` references left.
- Checks: JDK 17 at /tmp/jdk17 (re-downloaded; /tmp is not persistent). `-Xmaxerrs 100000`. Compared to pre-removal backup: no new non-symbol errors; symbol-error differences are only the removed names.
- Decision to flag: RUNWAY (taxiway/runway) is included with road types. Corridors (`highway=corridor`) now count as surface passages, because no way is buried any more.
- REMAINING: generator tunnel/subway code (see inventory above), `OsmLayerRules` underground-only predicates (after callers are gone), delete `TunnelGeometry.java` and `UndergroundHallGeometry.java`, other files (`StructureTickHandler`, `OsmBlockMappingRegistry`, `FootprintAlignment`, `AsyncStructureManager`, `ChainFloorResolver`).

## Progress log (session 2)
- DONE `OsmStructureGenerator.java`: removed underground tunnel pass (chunk pass), `placeUnifiedTunnel`, `placeBuriedTunnelsSingleColumn`, `placeSubwayStairsWay`, `resolveSubwayStairPlan`, `promoteUntaggedTunnelEntranceStairs`, `computeCrossChunkTunnelSurfYs` + helpers, tunnel datum functions, endpoint-tunnel helpers, `SubwayStairPlan`, TUNNEL_* constants and block states. `osmTunnelWriter` renamed `osmColumnWriter` (returns `SurfaceCovers.ColumnWriter`; still used by surface avalanche overlay). `TunnelGeometry.STAIR_AIR_CLEARANCE` -> `SurfaceCovers.STAIR_AIR_CLEARANCE`. Kept: `DoorPorch`/`carveBuriedDoorPorches` (surface building doors), `touchesMatchingSurfaceWay` (surface steps).
- DELETED `TunnelGeometry.java`, `UndergroundHallGeometry.java`.
- DONE `OsmStructureIndex.java`: PLATFORM arm (underground=false).
- DONE `OsmLayerRules.java`: removed dead predicates `levelBoundsForDepth`, `spansGroundToUnderground`, `isSubwayStairs`, `isBuriedSubway` (2 overloads), `isUndergroundBuilding` (2 overloads), `isFullyUndergroundByLevelTags`, `isNavigableCanalTunnel`.
- Compile checks (JDK 17, -Xmaxerrs 100000): no new non-symbol errors in any changed file; no new unresolved names.
- Backups: `backup_removal_gen_1727/` (generator before the big batch), `backup_remove_underground_20261214_1328/` (before all removal).

## Still open
1. `TerraChunkGenerator.java`: guards at ~679, ~3339 (protects cached OSM tunnels from karst shields), ~4428 (`o.tunnel||o.underground`).
2. `generator/historical/OhmStructureIndex.java`: its own tunnel/underground classification (`isBuriedWay` at ~736, `CANAL_TUNNEL` at ~448). Decide whether the historical index is in scope.
3. Dead guards left in `OsmStructureGenerator.java` (~29 lines, e.g. `if(s.underground||s.indoorUpperLevel)return;`). Most also cover out-of-scope types, so they need a per-line check before removal.
4. `OsmStructure` data fields (`tunnel`, `underground`, `tunnelShape`) and the `TunnelShape` enum still exist. Removing them touches many files.
5. Caves and karst code (`MappedTunnelRoutes`, `carveTunnelSection`, `UndergroundGeology`) was not touched. It is not one of the four categories, so it is out of scope unless the user says otherwise.

## Final state (session 3)
- `OhmStructureIndex.java` (historical): same edits as OSM index (tunnel flag off, subway arm removed, subway stairs off, underground flags off for buildings/road-like/platform).
- `TerraChunkGenerator.java`: karst protection block for OSM tunnels removed.
- `OsmStructureGenerator.java`: in-scope underground guards removed (building, building-part, road, footway, rail, platform, curb, node-feature, door-edge, plan-Y, surface steps, footway, pillar, train-shed, near-railway).
- KEPT on purpose (cover feature types outside the four categories, or lists that can hold any type): `s.underground` in street lamps, `singleBlockPassRank`, `processNonBuilding`, `placeLinearBarrier`, `countsForTreeTransportCheck`, `resolveNodeWayFacing`; `isInsideAnyStructure` and `overlaps` in TerraChunkGenerator.
- Data fields `tunnel`, `underground`, `tunnelShape` and the `TunnelShape` enum are kept, because other feature types still use them.
- Caves/karst/UndergroundGeology code: not touched.
- Compile checks (JDK 17): no new non-symbol errors and no new unresolved names in any changed file. Not built in Forge; not game-tested.

## Final state (session 4): removal complete for buildings, roads/paths, rail, waterways

Scope: underground handling only. Surface features stay.

Removed in session 4:
- `OsmStructureIndex.applyChainFloors` and `applySharedFootDepth`, their switch, javadoc, and the chain-node collection (`collectChainNodeFloor`, `jsonString`, `firstLevelValue`). Their calls were removed from the tile parser.
- `ChainFloorResolver.java` (no remaining users).
- Overpass query for `waterway=canal` + `tunnel` (canal tunnels were fetched but never turned into structures).
- `StructureType.CANAL_TUNNEL` (no producer left), with its config switch, buildingPassage branch, generator list entry, singleBlockPassRank clause, and StructureTickHandler clauses (`isBuried` and config switch).
- Same enum removal in `historical/OhmStructureIndex.java` (`case CANAL_TUNNEL`, the canal clause, and `subwayStairs`).
- Dead locals: `subwayStairs` and `undergroundLevelsStr` (OsmStructureIndex).
- `OsmStructureGenerator`: unused `tunnelChordCache` field; section header renamed to "BUILDING STAIR PLAN CACHE".

Kept on purpose (generic checks, still used by non-scope types, or data plumbing):
- Fields `underground`, `tunnel`, `tunnelShape`, and the `TunnelShape` enum (including `CANAL_TUNNEL` value, now unused).
- `OsmLayerRules` tunnel/location predicates and `resolveTunnelShape` (callers pass buried=false for in-scope types; generic for others).
- Guards `s.underground||s.indoorUpperLevel`, `s.tunnel||s.underground`, `if (s.underground) continue;` in StructureTickHandler and FootprintAlignment.
- `OsmBlockMappingRegistry` `ROLE_TUNNEL_WALL` rule (`material=brick` matches any way; removing it would change building materials).
- Caves, karst, and `UndergroundGeology`.

Backups: `backup_final_removal_chainfloor/` (OsmStructureIndex.pre_chain.java, OsmStructureIndex.post_chain.java, ChainFloorResolver.java, OsmStructureGenerator.java.pre_tunnelcache, OsmStructureGenerator.java, StructureTickHandler.java, OhmStructureIndex.java).

Verification: JDK 17 compile, `-encoding UTF-8 -Xmaxerrs 100000 -proc:none`. Pre- and post-change error sets match, minus removed symbols. No new non-symbol errors. Missing Forge dependencies cause the remaining errors.
NOT verified: Forge build on Windows; in-game test.
