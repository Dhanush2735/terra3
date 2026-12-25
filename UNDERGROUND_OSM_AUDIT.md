# Underground OSM structure audit

> **2026-12-22:** the owner asked for the old Terra3 underground code back, and it is back. Where this audit names `Underground*` classes, it describes the newer code that was taken out. See `CURRENT_HANDOFF.md`.

**Date:** 2026-11-28  
**Scope:** underground buildings/features; road, rail, canal and pedestrian tunnels; station corridors/platforms; steps and escalators. Particular attention to misoriented/incomplete stairs and tunnel connections that appear to stop early.

## Result

A cache-readiness bug was found in subway-stair endpoint planning and fixed. It can make the planner report adjacent OSM tiles as ready merely because their disk-cache files exist, while its subsequent cache-only lookup cannot see the structures in those files. The plan may then be cached without the connecting tunnel, which is a credible cause of a stair/tunnel join appearing incomplete. This remains a reproducible code-path defect rather than a confirmed cause of a particular in-world failure. A separate location-specific comparison for Rajiv Chowk is now documented below; it has not yet reproduced a one-block join failure.

## Reproduced cause and change

`OsmStructureGenerator.resolveSubwayStairPlan` checks `OsmStructureIndex.areTilesLoaded(...)`, then calls `getStructuresForChunk(...)` to find surface and buried connections. The latter query reads the in-memory cache only. Previously, `areTilesLoaded` accepted a disk filename as proof that the tile was loaded; it did not hydrate that tile into memory. The planner could therefore see `indexReady=true`, get no endpoint candidate from the disk-only tile, and cache the incomplete plan.

`OsmStructureIndex.areTilesLoaded` now hydrates valid disk tiles into `memCache` before returning success, and rejects missing/failed tile placeholders. The standalone test suite now contains `runDiskOnlyEndpointTileRegression`, which seeds a disk-only pedestrian tunnel tile and checks that the following endpoint query can retrieve it. This test has been added but could not be executed in the current environment.

## Current-checkout update (2026-12-16)
The family audit below predates the active `/home/user/terra3` implementation and should not be read as a complete current-source inventory. Current source has a buried-route pass for roads, footways/cycleways, rail, platforms, and buried waterways; a buried-building shell pass; and stair/escalator planning. The latest source edits add a final route-core repair after shells and end-of-chunk invariants in both chunk and live placement paths (clear interior, restore route floor/rail/water/stairs), static treads for same-level buried `highway=steps`, and buried placement for underground walls/fences/barriers/hedges while suppressing unsupported underground non-route items from surface placement. `UndergroundRoute.band` now shares decimal/list layer parsing and handles negative `level` lists; `building:levels:underground` expands to one depth band per storey (capped at 16), unless explicit floor IDs are present. `tunnel:structure` now shapes the crown for buried arch/tube routes, and the final clearance pass respects that crown. These changes are covered by policy/source-contract checks where possible, but the Minecraft generator itself has not successfully compiled or been tested in a fresh world. Other non-placement tags such as lifecycle/access and `step_count`/`ramp` still need deliberate decisions rather than automatic geometry effects.

## Family-by-family audit

| Family | Classification / placement path | Audit finding |
|---|---|---|
| Road and cycleway tunnels | `OsmLayerRules.isBuriedWay` → `OsmStructureIndex.parseElement` → shared buried-tunnel pass → `placeUnifiedTunnel` / `TunnelGeometry` | Uses the unified bore and layer ordering. No standalone end-to-end dead-end reproduction was found in this pass. Endpoint connectivity for ordinary tunnel ways is based on the structures available to the current chunk; there is no matching real-world case to establish whether that explains the reported dead ends. |
| Rail and subway tubes | `railway=*` classification, including `railway=subway`, plus tunnel/underground rules → shared buried-tunnel pass | Uses the same tunnel engine, with subway/rail cross-sections and carved-bore protection. Surface/bridge/cutting exclusions are handled in the buried-subway predicate. No new geometry defect was reproduced. |
| Subway station objects | The Overpass query requests railway ways for rail/subway/platform values, but not `railway=station` nodes/ways. Station buildings can still arrive through the building query; physical track/platform/corridor ways follow their own paths. | Abstract station markers are not rendered by this structure pipeline. This is separate from a tunnel-bore defect; no data-source expansion was made. |
| Navigable canal tunnels | `waterway=canal` plus an active tunnel/underground tag → `CANAL_TUNNEL` → shared tunnel pass | Deliberately separated from culvert/flooded/pipe values; canal bore placement is covered by the tunnel geometry suite. |
| Pedestrian corridors and footway/cycleway tunnels | `highway=footway/path/pedestrian/corridor` → `FOOTWAY`/`CYCLEWAY`; buried ways use the pedestrian-subway shape | Buried linear corridors are represented as bores. `highway=corridor` without buried tags is treated as a surface passage, not an underground bore. |
| Stairs | `highway=steps` becomes `SUBWAY_STAIRS` when buried or when its level span crosses from below ground to level 0; untagged steps can be promoted when an endpoint touches a buried tunnel | Standard inline and short-run return-gallery geometry are implemented. Existing tests cover multiple depths, crossings, headroom, chunk seams, and player walkability. A disk-only endpoint-tile case is now added. Exact surface-way endpoint matching remains a diagnostic risk: it requires a shared node coordinate, unlike buried-tunnel matching, which also allows proximity to the tunnel line. This was not changed without a real example. |
| Escalators | `conveying=*` / `escalator=yes` metadata on a stair way → same stair planner with escalator palette | Shares the stair path, including the new endpoint-cache correction. Existing tests exercise escalator geometry and walkability. |
| Platforms | `railway=platform` / `highway=platform` → `PLATFORM` | Underground platforms are classified, but `placePlatform` returns for `s.underground`; they are not rendered below ground. This is a coverage limitation, not a newly introduced tunnel defect. |
| Underground buildings/building parts | `location`, active tunnel tags, and negative levels determine `underground` | Underground outlines/parts are excluded from the surface building lists, and the building placement methods return for underground elements. Thus these are suppressed from the surface but are not generated as underground building volumes. |
| Other underground features (e.g. barriers/walls) | `isUndergroundNonBuildingFeature` marks them underground | Generic non-building placement returns for underground features; they are prevented from leaking onto the surface but are not placed at a below-ground level. |

## Validation status and limits

- Historical baseline, before this audit change: `TestTunnelAndSubwaySystem` **105 passed, 0 failed**. This does not validate the new regression.
- The new disk-only endpoint regression is present in `tools/TestTunnelAndSubwaySystem.java`, but no run result is available for it yet.
- Full Gradle/Forge compilation was not attempted: prior ForgeGradle setup attempts exhausted the sandbox memory. This checkout currently exposes Java 11 only, while the project and standalone suite require Java 17.
- The Rajiv Chowk OSM/TPOA comparison below is a geographic check: it confirms broad 2D tunnel alignment and exposes a repeated, verified stair-state/elevation disagreement with saved `incline` tags, plus an edge-coverage candidate. The likely endpoint-level cause is source-derived but has not been runtime-instrumented; no one-block tunnel/stair join failure has been reproduced. The ordinary-tunnel endpoint suspicion remains open.

## Rajiv Chowk OSM/TPOA comparison

**Inputs and method.** Compared `/home/user/newworld55.zip` (Minecraft 1.20.1, TPOA v3 feature-attribution files) with the saved Overpass response and a standalone port of the project's BTE conformal-Dymaxion projection. Horizontal distances below are in projected world X/Z. They compare OSM centerline samples to feature-attributed block positions and do not validate Y or every generated chunk.

The selected 56 `tunnel=*` ways (51 `tunnel=yes`, 5 `tunnel=building_passage`) have 115,838 attributed placements. Their serialized tags match the tags in the saved Overpass response. Across 9,470 half-metre centerline samples, 97.7% fall within 2 m and 98.7% within 4 m of at least one block attributed to that way. All 100 TPOA vertex-node references correspond to nodes on the saved OSM ways; the nearest attributed block to a referenced node is a median 0.43 m away (maximum 1.30 m). This supports broad horizontal alignment, not correct vertical placement or bore continuity.

Two parallel Airport Express ways (`188216912`, `604707698`) account for the largest distance outliers: each has an approximately 30 m segment at the edge of the rectangular TPOA envelope with no nearby same-way attribution (maximum horizontal distance about 32 m). The leading point lies on the envelope boundary; the first chunk has no TPOA ledger and an adjacent chunk ledger has zero placements. A few sampled columns there contain terrain at candidate rail elevations, while the next chunk contains attributed rail around Y=272. Treat this as a border/data-coverage candidate, not a confirmed generator defect: the rectangular envelope is not proof of complete chunk coverage, and the entire gap was not verified column by column.

**Stair states.** The saved Overpass response contains 84 `highway=steps` ways; 57 have TPOA-attributed placements (24,869 total). The TPOA's serialized tag snapshots mark 46 of those records as `highway=steps` (19,624 placements); 11 records have subtype `steps` but their saved tags lack that key, so counts depend on which tag snapshot is used.

For 30 incline-tagged ways with at least one actual stair block within 3 m of the OSM line, 637 of 685 state observations agree with the cardinal facing predicted from line direction plus `incline`; 48 disagree. Of 23 evaluable binned Y trends, 21 trend in the direction specified by `incline`. These are screening statistics, not a count of confirmed errors. The comparator uses the nearest OSM segment and dominant cardinal axis; it does not model stair-plan endpoint resolution, return galleries, or complex/incorrect OSM tags. Source review confirms that `TunnelGeometry.makeStairState` writes its supplied `uphillFacing` directly to `StairBlock.FACING`, while the stair planner first resolves bottom/top orientation using the level span and connected endpoint tunnels.

Two linked ways show a repeated, verified disagreement between saved OSM `incline` direction and the generated stair states/elevation; the source-level cause below is a strong hypothesis, not a runtime-captured plan:

- Way `1566462833` (`incline=down`, `level=-2;0`) runs north-to-south. Its 37 stair states all have `facing=south`; 17 lie within 3 m of the OSM line. The near-line Y trend is +10 blocks, and the full stair-state range rises from about Y=260 near the north end to Y=280 south of the OSM endpoint. The `incline=down` tag predicts the opposite vertical trend. It shares its north node `14264035686` with level-0 footway tunnel `1566462832`, which has no attributed blocks, so that endpoint's saved floor elevation cannot be checked directly.
- Way `1566462835` (`incline=up`, `level=-2;0`) runs south-to-north. Its 17 stair states also all have `facing=south`; only 3 lie within 3 m of the OSM line, so its near-line binned Y delta (-1.5) is too sparse to use alone. Across the full state set, however, the stairs rise from about Y=261 at the north end to Y=280 south of the OSM endpoint, opposite the `incline=up` direction. Its north endpoint `14264035688` shares level-0 footway tunnel `1566462834`; that footway has four attributed blocks around Y=259–263, adjoining the stairs at Y=261–263.

A plausible source-level explanation is an endpoint-level conflict: both connecting footways are tagged `layer=-2`, `level=0`, `tunnel=yes`. `effectiveTunnelLevel` prioritizes the negative layer, so `tunnelFloorOffsetFor` can treat the shared level-0 footway as a deep endpoint at roughly the same 20-block offset as stair level `-2`. In `resolveSubwayStairPlan`, that low-offset endpoint match can outweigh the `incline` tie-break and select the shared north endpoint as the bottom on both ways. This matches the observed low-Y endpoint and opposite stair rise. The OSM `layer`/`level` combination is itself ambiguous under the generator's current policy, and the exact plan was not logged at runtime; confirm intended vertical semantics before changing endpoint precedence or treating this as a definitive code defect.

**User-reported stair-height/join cases.** A targeted TPOA/NBT read confirms all three ways are `highway=steps`, `layer=-4`, `level=-1`; their generated stair blocks and adjoining feature elevations provide concrete test cases, but the planner's selected endpoint objects are not yet logged at runtime.

- `660372896` has 23 stair states (Y=266–273), none within 3 m of its short OSM centerline; the stair-state cloud is 5.4–12.3 m from the line. Both OSM endpoints are shared with level-`-1`, layer-`-4` footways `660372894` and `660372898`; those footways have attributed blocks around Y=265–269. Thus the generated flight is displaced from the mapped line and spans roughly one level despite same-level endpoint links. The way also has `incline=up`, which should be checked against its generated Y direction.
- `660097252` has 16 stair states (Y=270–274), none within 3 m of its centerline; the full feature placements have median line distance 6.25 m and p95 18.22 m. Its two endpoints share ways `582355772` and `582355773`, both layer `-4`, level `-1` footways with attributed blocks around Y=266–270. This is a strong same-level-join test.
- `660097255` has 102 stair states spanning Y=241–266; only 3 are within 3 m of the OSM line, and all attributed placements have median line distance 15.17 m and p95 34.54 m. Its endpoints join level-`-1`, layer-`-4` footways `582355773` and `660372926` around Y=265–270, while nearby Yellow Line ways `660097246`/`660097247` have attributed rail around Y=240–246. The planner may be mixing a nearby deep rail candidate with a same-level footway or extending a return gallery; log endpoint candidates before deciding which connection is intended.

A source-level hypothesis for the first two is the non-spanning stair fallback in `resolveSubwayStairPlan`: when both endpoint tunnels resolve to the same depth and no surface way matches, it sets the other endpoint one `LEVEL_STRIDE` shallower (8 blocks). This could invent a vertical rise between same-level `level=-1` footways. Confirm the selected candidates and exact `startOff`/`endOff` before changing it. Other inspection candidates, not confirmed defects: `660372909` and `660372913` each have 19–22 detected stair states but none within 3 m of their OSM centerline; a return gallery or shape/line mismatch may explain the offsets. Way `1484217574` has 48 attributed placements but no detected stair-state blocks.

**Platforms and adjoining corridor.** The four underground platform ways in the saved Overpass response—`582355777` and `582355778` (`layer=-2`, `level=-1`), `660097248` and `660097249` (`layer=-4`, `level=-2`)—have no TPOA-attributed blocks. This matches source behavior: `placePlatform` returns for `s.underground` or `s.indoorUpperLevel` (`OsmStructureGenerator.java:8023`). It is a confirmed implementation coverage gap, not evidence that the save misplaced those platforms. Rendering underground platforms remains a separate design decision requiring a vertical-datum and excavation/clearance policy. Level-0 footway tunnel `1566462832` also has no attributed blocks; nearby steps way `1465628558` (`incline=up`, without explicit underground tags) merits a separate classification check.

**Snapshot and confidence notes.** The saved Overpass JSON reports `osm3s.timestamp_osm_base=2026-12-03T18:57:12Z`, which is later than this audit date (2026-11-28); treat that metadata as inconsistent and the tag comparisons as applying only to the saved response, not as a reliably dated current-OSM claim. The full 3D viewer attempt was OOM-killed; the generated Y-layer atlas and targeted block-column reads are useful context but do not constitute a complete voxel-by-voxel review.

## Suggested next validation

1. Instrument `resolveSubwayStairPlan` for `1566462833`/`1566462835` (selected `tsLow`/`teLow`, `startIsBot`, `startOff`, `endOff`) to confirm whether the `layer=-2, level=0` footways override `incline`; then decide whether the intended vertical datum follows `level`, `layer`, or endpoint tunnel placement.
2. Inspect `660372896`, `660372909`, `660372913`, `1484217574`, and `1465628558` with endpoint/return-gallery context; do not use centerline distance alone as proof of an error.
3. Keep underground-platform rendering separate from the tunnel fix unless a vertical datum and below-ground excavation policy are explicitly chosen.
4. Run the standalone Java 17 suite and confirm the new disk-only endpoint regression; this checkout's Java 11 environment cannot validate it.

## Endpoint selection trace (Rajiv Chowk stair ways) — replica, not runtime

Scripts: `/home/user/tpoa_trace/trace_rajiv_endpoints.py`, `/home/user/tpoa_trace/simulate_plan.py`
(Python replica of `resolveSubwayStairPlan` else-branch; constants copied from source. Java 11 only in
sandbox, so no runtime trace. Assumes no index-loaded candidates beyond the saved OSM bbox and roadWidthScale=1.)

Key shape rules (verified in source):
- Buried footway/cycleway -> `PEDESTRIAN_SUBWAY` (bore 4). With `level=-1`, floor offset = 8 + 4 = **12**.
- Buried `railway=subway` -> `SUBWAY_TUBE` (bore 5), layer -4 -> crown 32 -> floor offset **37**.
- Footway-vs-tube difference (25) matches the observed TPOA Y gap between footways (~265-270) and tube (~240-246).

Results:
| Stair way | start candidates (off) | end candidates (off) | path | startOff/endOff | predicted rise | observed TPOA Y range |
|---|---|---|---|---|---|---|
| 660372896 | 660372894 (12, shared), 1175634747 (12, 2.07 m) | 660372898 (12, shared) | equal offsets -> fallback | 12 / 4 | 8 | 266-273 (8) |
| 660097252 | 582355772 (12, shared) | 582355773 (12, shared) | equal offsets -> fallback | 12 / 4 | 8 | 270-274 (5) |
| 660097255 | 582355773 (12, shared) | 660097246 subway (37, 2.08 m, no shared node); 660372926 (12, shared) | max-diff pair picks subway | 12 / 37 | 25 | 241-266 (25) |

Interpretation (hypothesis, not yet confirmed at runtime):
1. Equal-offset fallback fabricates an 8-block rise between two footways that OSM tags with the same layer/level. Whether the real stair rises is unknown without ground truth.
2. For 660097255, `pairSelection` maximizes floor-offset difference, so it prefers the subway tube that is only within line-distance tolerance (2.08 m <= 2.8+0.65) of the far endpoint, over the footway that shares the node. This makes the stair descend 25 blocks to a tube that the way does not connect to. This is the strongest candidate for a placement defect.

Open items: confirm with a runtime plan trace on Java 17 (dump candidates and startOff/endOff per stair way); decide intended behavior for same-level endpoints and for line-distance-only matches; Farringdon fixture not yet built.

## Building 1158884368 (Rajiv Chowk) generated above ground despite underground tags

OSM (API, fetched 2026-11-28, version 4): `building=train_station`, `building:levels=0`,
`building:levels:underground=2`, `layer=-2`, 97 nodes. Saved as `/home/user/way_1158884368_full.xml`.

Generated result (from `/home/user/rajiv_three_way_context.txt`): BUILDING blocks at Y 276-285.
Its building:part 1253360926 (`building:levels=1`) at Y 276-283. The underground footways it sits
above are at Y 266-270, so the hall is about 6+ blocks above the concourse it should sit on.

Code path (source reading, not yet runtime-verified):
- `OsmStructureIndex` ~3918: `rawExplicitLevels` = parse of `building:levels` = 0 (no clamp).
- `OsmLayerRules.isUndergroundBuilding`: returns true only for location=underground, building=underground/tunnel,
  active tunnel=yes, or purely negative `level`. Here none apply, so it returns false: built as above-ground.
  Its own doc says "A bare layer < 0 alone NEVER hides an above-ground building."
- `building:levels:underground` is not read anywhere in `src/main/java` (grep returned no hits).
- Height: `train_station` is in the monumental/tall list, so it gets full heightM.
- `building:levels=0` is not handled as "no above-ground floors."

Scope: among the saved Rajiv map (2,007 nodes, 217 ways) this is the only building with underground
signalling tags. Farringdon map (`/home/user/farringdon_osm_map.xml`) has none.

Open: confirm surface Y at this footprint and whether the hall blocks the real street-level stair tops.

## Way 80499765 not generated (Rajiv Chowk)

OSM (API, version 4, fetched 2026-11-28): `highway=footway`, `level=0`. No tunnel, layer, indoor, or location tags.
Nodes: 1762944954, 1762945078, 939091128, 939091062, 11637194107. Saved as `/home/user/way_80499765_full.xml`.

Why it is not painted (source reading, not runtime-verified):
- Type check passes: footway is FOOTWAY. `level=0` is not an upper indoor level and not underground.
- In the surface routine (`OsmStructureGenerator` ~3850-3872), any column where `isInsideAboveGroundBuilding`
  or `hasBuildingAbove` is true skips every road/footway unless it is `buildingPassage`.
- The above-ground station hall `1158884368` (the wrong above-ground build from the station bug) covers part of this footway.
- Measured: 103 of 204 sampled points along the footway (about 50%) fall inside the hall footprint.
  Segments 0-1 are fully inside, segment 2 crosses the edge, segment 3 is fully outside.

Valid reason: the footway is suppressed under the wrongly-raised station hall. Fixing the station class
(UNDERGROUND_ONLY, so no above-ground hall) should let the footway paint in those columns.

Caveat: this explains the inside stretch. It does not yet explain the segment outside the hall (segment 3).
That needs a per-column check against the generated chunks, which this sandbox cannot run.

## Attribution check on saved world (newworld55.zip, TPOA v3) — way 80499765 and level=0 footways

Method: parsed `data/terra_osm_attribution/regions/*.bin` (via `rajiv_three_way_context.parse_tpoa`). A feature with
zero placed blocks is "registered but unpainted".

- Way 80499765 (footway, level=0): in attribution palette, **0 blocks**. Registered but nothing placed.
- Plain surface footways (no level/layer/tunnel/indoor/location/bridge): 160 painted, 17 unpainted (10%).
- Footways with level=0: 3 painted, 12 unpainted (80%). Other level values: 3 painted, 0 unpainted.
- Level=0 unpainted ways in the saved OSM map and their share inside station hall 1158884368:
  80499780 (100%), 164675817 (65%), 80499763 (71%), 164675812 (94%), 164675814 (79%), 80499772 (0%),
  164675828 (83%), 164675822 (86%), 164675819 (70%), 80499765 (51%), 164675811 (95%).
- Level=0 painted: 80499787 (100% inside hall, painted, Y 277, surface=paving_stones).

Conclusion: the station hall does not explain everything. 80499772 is unpainted with no overlap, and 80499787 is painted
under the hall. level=0 is strongly correlated with no paint (80% vs 10%). The mechanism for the level=0 skip was not
found in the surface painting path (`placeRoadNearest`); only tunnel-depth code reads level=0 specially (line ~4506,
`layer==0 && levelTag==null`, which is not in the surface path).

Not done: per-block elevation source (`meters`, `groundY`, `waterY` column grid) is stored by TPOA v3 but not extracted here.

## Fix step 1: building 1158884368 classed as underground (tags)

- Added `OsmLayerRules.isUndergroundStationHall(levels, levels:underground)`: true when
  `building:levels=0` and `building:levels:underground>0`.
- `OsmStructureIndex.parseElement` ORs this into `parsed.underground` for buildings.
- Effect: the station hall is no longer placed above ground (`placeBuilding` returns early for underground buildings).
- NOT YET DONE: the underground hall itself is not generated. `placeBuilding` has no underground branch.
  Needs a depth and size decision that matches the layer -2 tunnels.
- Verification: javac 11 cannot parse these files (same parse-error set before and after the edit), so
  the change is not compiled. Not run in-game.

## Fix step 2: equal-offset stair rise only when the stair spans levels

- File: OsmStructureGenerator.java, resolveSubwayStairPlan, equal-offset fallback (about line 6082).
- Before: high = max(0, so - 8) whenever neither end touches a surface way.
- After: stairSpansLevels = lb != null && lb[1] > lb[0]. Rise of 8 only when it is true; otherwise high = so (flat).
- Backup of the previous file: /tmp/OsmStructureGenerator.before_fallback.bak (not persistent; the edit is the record).
- Replica check (5 fallback stairs, save 56): new rule predicts 0 for 660097252, 660372896, 660372909 (measured 1) and 8 for 660372928 and 660372930 (measured 8 and 10). Same 5 cases were used to form the rule, so this is not independent evidence.
- Not compiled: javac 11 parse-error set identical before and after the edit. Not run in-game.

## Level=0 footpaths not built: diagnostic (step 2)

- Evidence (save 57): all 20 surface footpaths with level=0 and no layer tag have 0 placed blocks; other no-layer footpaths are built. World columns show natural terrain (tuff, grass, leaves) where built walkways have stone brick or black concrete at Y 277.
- Code checked, no level-0 gate found: classification (roads list), surfaceRoadRank (same rank as untagged footways), hasValidLayerContext, indoorUpperLevel (needs level>=1), isUpperIndoorLevel, merge logic in OsmStructureIndex (~2700).
- Diagnostic added (log only, no behaviour change): OsmStructureGenerator.placeRoadNearest logs once per level=0 footway within reach: osmId, distance, half-width, rank, bestRank, buildingAbove, layer, hasLayerContext. Static set LEVEL0_DIAG_LOGGED.
- Backup before edit: /home/user/level0_footpaths/OsmStructureGenerator.before_diag.java
- Compile check (corrected): first version had backslash-escaped quotes (illegal Java), which the earlier javac 11 check missed. Fixed. javac 11 still cannot parse the file (pattern matching at line 83), so it reports 689 errors both before and after the diagnostic. Field names checked by hand against OsmStructureIndex.OsmStructure (levelTag String, osmId long, layer int, hasValidLayerContext boolean) and OsmLayerRules.surfaceRoadRank signature. Not compiled with Java 17.
- Next: run a new world with this jar and read the [level0-diag] lines in the log.

## Level=0 footpaths not built: cause check (step 3)

- `placeFootway` returns early when `isInsideAboveGroundBuilding(lat, lon)` is true (unless the building is a `buildingPassage`). It does not use `isOnlyInsideStationOrCanopy`, which `placeRoadNearest` already uses for stations.
- Station building `1158884368` (`building=train_station`, `layer=-2`, `building:levels:underground=2`) is not marked underground, so it counts as above ground and blocks footways inside its outline.
- OSM geometry check (`/home/user/level0_footpaths/hall_overlap.py`): footways with most nodes inside the hall outline include 164675808 (56/56), 164675810 (9/9), 164675820 (9/9), 164675807, 164675816, 164675818, 164675826, 164675820, 80499780, 80499787 (all nodes inside), 80499763 (29/41), 164675811/822/828 (2/3). Footways outside the hall: 80499772, 80499764, 80499773, 1514379110 (0 nodes inside). These four are NOT explained by the hall and remain open.
- Status: likely cause for most of the 20 gaps; not yet confirmed in game. Confirmation step: a log line in `placeFootway` at the `isInsideAboveGroundBuilding` return.

## Correction to step 3

- The earlier claim that station `1158884368` is not marked underground is wrong for the current source. `OsmStructureIndex` (around line 3950) calls `OsmLayerRules.isUndergroundStationHall`, which returns true for `building:levels=0` with `building:levels:underground>0`. That makes this station underground, so `isInsideAboveGroundBuilding` should skip it.
- So the station-hall explanation does not hold for this source. The cause of the footpath gap is still open. Open questions: (a) whether the Windows build has the same source, (b) whether the underground flag is lost before `placeFootway`, (c) what else returns early in `placeFootway`.
- The station-hall rule is one of the earlier changes the user asked to revert (see "till new world 57"). Its status is unresolved.
