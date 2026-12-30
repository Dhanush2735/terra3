# Terra3 implementation handoff

## Current state (2026-12-24): bridges and everything above ground by tags

The owner accepted the underground ("underground is perfect for now") and asked for the overground: bridge types, structural details, ramps "and many more". The rule is the same: tags decide, `layer` before `level`. All rules are in `BRIDGE_RULES.md`. JAR: `terraplusplus-2.0.0-alpha.jar`, 20,288,201 bytes, SHA-256 `3db97de7bf36b14b...`.

**Changed**
- `OsmBridgeBuilder.java` is new and builds all bridges, ramps, bridge stairs, raised platforms and approach streets. The 19 separate methods in `OsmStructureGenerator` are gone.
- `OsmStructureIndex` keeps the shape of a `man_made=bridge` outline, reads `bridge:support`, and leaves roundabouts and ring-shaped walkways on bridges as rings.
- Station buildings with a positive `layer` that a viaduct runs through stand at 8 x their own `layer`. Before, they were set on the deck of the viaduct. Other buildings still ignore `layer`.
- Tracks on the ground follow the same line rule as on bridges: one unbroken row of rails, turned the way the track runs.
- Buildings: the ground under a raised station keeps its grass; parts with a `min_height` are built over water too; a mapped pier (`bridge:support`) is solid stone; walls have the same shape in the live path as in a whole chunk.
- The live path builds the bridges of a column once, from the whole list. `AsyncStructureManager` prepares them before a chunk is queued.

**Measured** outside the game with real map data and real heights. "Before" is the JAR of 2026-12-23.

| | before | now |
|---|---|---|
| Bridges for people and cars that can be crossed from street to street without a jump: Parade Ground | 1 of 4 | 4 of 4 |
| Durgam Cheruvu | 1 of 9 | 9 of 9 |
| Secunderabad station | 0 of 4 | 4 of 4 |
| Thames, Southwark Bridge to London Bridge | 4 of 37 | 31 of 37 |
| Tower Bridge | 1 of 12 | 11 of 12 |
| Tracks on bridges without a gap, all sites | 10 of 61 | 60 of 61 |
| Metres of street, path and track near bridges that a bridge blocks (of 35,081 m) | 518 m | 8 m |

- Underground: no block below ground differs at Rajiv Chowk; at Bank 41 differ, all of them foundations of building parts beside a footbridge.
- Whole chunk and live path give the same blocks on every bridge at Parade Ground, Tower Bridge, Secunderabad and on the test map with all 19 types.
- Time for 1,258 chunks along the Thames: whole chunks 26 s (before 23 s), live path 52 s (before 62 s). Planning the bridges of a chunk takes 0.9 ms at the median, 154 ms at most; while map tiles are missing 8 ms, 55 ms at most.
- All 33 checks in `tools/` pass (`BridgeCheck` is new). `TestTunnelAndSubwaySystem`: 108 of 108.
- Forge 1.20.1-47.2.0 server, fresh world, 96 chunks at Secunderabad station: no exception. Footbridge 1588616317 stands at the same heights as in the calculation. The run ended there because the test machine ran out of memory (3,602 half-made Minecraft chunks; the bridge class held 8 plans).

**Not verified:** nobody has looked at it in the game client. The queue on the server thread was not used in the server run, only in the calculation.

**Open**
- Station 500394344 (Secunderabad West) is still forced to layer 1 by a special case in `elevatedBuildingOffset`, an earlier wish of the owner. The map gives it no `layer` today, so by its tags it would stand on the ground.
- Not crossed without a jump: 159860009 (handrail of a stair beside it), 815996067 and 1555346833 (a step in the ground), 815996074 (a building part over the path), 203711144 and 625517747 (paths below London Bridge), 193460056 (a castle building over the road). Track 1028919308 joins another track before its end.
- Where a pavement has a `layer` and the road beside it has none, the two part (approach of Tower Bridge).

**Next:** the owner looks at a new world. Existing chunks are not rewritten.

---

## State of 2026-12-23: underground depth exactly by tags, `layer` before `level`

The owner's rule: "terrain has to be generated exactly according to tags" and "use layer as a priority and level as next. layer>level". The underground design is still the old one (next section).

**Rules in the code now**
- A negative `layer` sets the depth. `level` counts only without one. Floor = 4 + 8 x number below the street; a subway track lies one block lower.
- Every path keeps the depth of its own tags, half floors included. Joined paths no longer share one depth. Only buried ways with neither number take the depth of the way they join.
- A positive `layer` keeps paths, stairs, walls and platforms above ground, whatever their `level` says. `layer=0` says nothing. The cut-off at five floors is gone (limit 12, against typing errors).
- A stair joins the floors of the paths it shares a map node with. Two nodes in the same place are not the same node. With the same floor at both ends the stair is a level passage without steps.
- A stair without underground tags goes down only when the map joins it to a passage: by a shared node, by ending in one without touching the street, or by a path without tags that leads from its lower end (by `incline`) into the passage. A tunnel that only runs below a street stair no longer turns it into an entrance.
- A stair whose length is enough for its height stays straight. Only shorter ones become a loop.
- A stair's headroom never removes the floor of a passage above it; three free blocks stay below that floor.

**Measured** on the real map of both stations, placed on flat and on hilly made-up ground outside the game. "Before" is the code of 2026-12-22.

| | before | now |
|---|---|---|
| Numbered paths, roads and tracks at their exact depth, Rajiv Chowk | 30 of 83 | 86 of 86 |
| The same, Bank | 159 of 197 | 197 of 200 |
| Paths and stairs that can be walked to from the street, Rajiv, flat / hilly | 133 of 139 / 130 of 139 | 133 of 140 / 133 of 140 |
| The same, Bank, flat / hilly | 193 of 228 / 194 of 230 | 201 of 215 / 206 of 216 |

All 32 checks in `tools/` pass (`TagDepthCheck` is new; `StudioVectorCheck` had no tiles to test). `TestTunnelAndSubwaySystem`: 108 of 108. S3, S8, S9 and S13 expected `level` to beat `layer` and now follow the owner's rule; S44 and S45 are new. World Studio's below-ground view shows the same depths as the blocks for all tunnels and stairs at Rajiv, and at Bank for 160 of 162 tunnels and all 39 stairs.

**Not verified:** this JAR has not run in the game.

**Open**
- Where the tags of joined paths disagree, the paths no longer meet. Rajiv: walkways 660372864, 660372872, 660372892 and 660372921 (`layer=-2`, 20 down) join paths with `layer=-4` (36 down), so they and stairs 660372885 and 660372928 cannot be reached. Stair 1566462840 joins nothing in the map.
- Bank, not reachable on flat ground: 258986244, 258986247, 258986248, 308698033, 308892775, 569024790, 569024792, 569024793, 569024939, 569024941, 652398209 and stairs 430750602, 569024656, 569024938. On hilly ground it is ten of them.
- Three paths at Bank are not exactly at their depth: 569024654 and 569024660 (2 blocks too high) and 652398209.
- A negative `layer` without an underground tag leaves the way on the surface (19 ways at Rajiv, 8 at Bank). A building's `layer` counts only when set in World Studio.

**Next:** the owner looks at a new world. Existing chunks are not rewritten.

---

## State of 2026-12-22: the old underground code is back

The owner prefers the underground structures of the old Terra3 (`terra3.zip`, code from about 11-14 December) and asked for the new ones to be removed and the old ones put back. Base: commit 0c4f9de.

**Changed**
- Removed: the nine `Underground*.java` classes, `SurfaceCovers.java`, the 17 `Underground*Check` programs and `StationContextCheck`.
- Back from the old version: which ways are buried (`OsmLayerRules`, `OsmStructureIndex`), tunnel and stair placement (`OsmStructureGenerator`, `StructureTickHandler`, `StructurePlacementQueue`), `TunnelGeometry`, `ChainFloorResolver`, canal tunnels, the cave guard around tunnels (`TerraChunkGenerator`, `TerraDensityFunctions`) and `historical/OhmStructureIndex`.
- Kept: World Studio and its edits, explicit building layers, the station layer 1 fallback, zero-floor buildings, `PlacementWindow`, the disk-cache guard and the dependency versions in `build.gradle`.
- World Studio's below-ground view (`StudioDepth`, `StudioGeometry`, `StudioPassage`, `StudioStyle`) now takes its depths from the generator. Rooms and platforms, which the old code does not build, show as grey outlines; basement floors are not drawn.

**Different from the old version on purpose**
- Connected passages are joined on the first visit to an area, not only on later ones.
- Underground rooms, platforms and walls are never drawn on the street.
- Map data that arrives after the chunk is placed faster (64 s instead of 185 s for the centre of Rajiv Chowk).
- A Studio `layer` or `level` edit moves only the edited way; connected ways keep the depth the unedited map gives them.

**How the old rules differ from the standing constraints below.** The owner's request is newer, so the old behaviour stands until they say otherwise.
- (Changed on 2026-12-23, see above: `level` came first, and joined paths shared one depth.)
- Box tunnels with a half-width of 5.5 blocks or more have a centre pillar every 6 blocks.
- No underground rooms or platforms are built.

**Verified**
- Real Forge 1.20.1-47.2.0 server, fresh worlds, the 225 chunks around Rajiv Chowk, old version against this one: the 59,529 blocks of underground paths, stairs and tracks are identical, and nothing deeper than 3 blocks differs. No exceptions. The Microsoft and VIDA buildings were off, to save memory. With normal settings 212 of these chunks were finished, and all 59,416 underground blocks in them match the old version too. The server ran a test copy of the JAR with the client packets left out (see Open).
- Placement outside a running game: all of Rajiv's centre on flat ground is byte-identical to the old version. At Bank on sloping ground nothing below ground differs; four platform edges at ground level do.
- The 31 checks left in `tools/` pass (`StudioVectorCheck` had no tiles to test). `TestTunnelAndSubwaySystem` gives 101 passed and 5 failed (S3, S8, S9, S10, S13), the same as the old version.
- `build -x test` succeeds and `tools/check_studio_jar.py` passes on the JAR.

**Not verified:** nobody has looked at it in the game client, and World Studio's map has not been opened in the game.

**Open**
- (Fixed on 2026-12-23.) In both the old version and this one, five stairs near the centre of Rajiv Chowk cannot be climbed all the way: 660372896, 660372909, 660097252 and 660372930 have a rise of 2 or 3 blocks in one place, and 660372913 has an opening only 1 block high. Of the 71 underground paths and stairs there, 65 can be walked from the street; path 582355780 leaves the tested area, so it is undecided.
- The mod does not start on a dedicated server. `CubicChunksNetwork.register` loads packet classes that use `ClientLevel`. The old version and commit 0c4f9de have the same code. Single-player is not affected.
- Two runs of this same JAR gave different rock under the grass in three chunks of Central Park (sandstone in one, stone in the other). Cause not examined.
- Five buildings at Bank stand 1 or 5 blocks higher or lower than at 0c4f9de, because doors no longer face buried ways.

**Next:** the owner looks at a new world. Existing chunks are not rewritten.

---

**Everything from here to "Standing constraints" describes the newer underground code that was taken out.** It is kept for its measurements of the owner's saved worlds.

## Latest evidence: user-provided New World (89) archive

- Inspected `/home/user/newworld89.zip` read-only; save untouched. Detailed report: `NW89_UNDERGROUND_SAVE_AUDIT.md`.
- Way `164675824` now has 35 actual west-facing stair blocks spanning Y=267–279, and a surface landing (smooth stone at Y=279 with air above). This confirms the new surface-to-underground flight appears in the archive. However, tread `(9358592, 274, -3103838)` has a full stone-brick block two blocks above it at Y=276, attributed to the same way; surface there is grass at Y=278. This is a real headroom failure, so the strict never-blocked requirement is not yet met.
- Follow-up source fix: planned step flights now raise their roof to at least floor+4 and validate clearance relative to the stair tread, not just its support floor. The final repair clears that core after later placements. The full underground policy suite passes (clearance 40, steps 39 plus all other suites), Forge compile and JarJar build succeed, and package checks pass. This new roof fix was made after the NW89 save and is not runtime-verified yet.
- Way `660372896` in NW89 retains 24 same-level stairs with two clear blocks overhead at each inspected tread.
- Ways `164683607` and `582355770` share OSM node `5569761522` and have identical `level=-1`, `layer=-2` tags, yet NW89 saved floors are Y=266 vs Y=258 at the same columns (terrain surface Y=278). This confirms an 8-block disconnected junction in that older save. The user has now specified layer-first, level-second depth selection. Current route logic therefore selects band 2 from `layer=-2` for both ways; the earlier peer-level override to band 1 is no longer intended. Updated policy checks exercise this precedence, including the target pair's shared node: both tags resolve to band 2 / floor Y=258 and the junction-opening predicate passes. This is a policy regression, not an actual block check. The new source behavior still needs a fresh-world verification; preserve the supplied save.
- Compared the supplied `terra3` reference: `ChainFloorResolver` applies `level` before `layer`, while its `OsmLayerRules.effectiveTunnelLevel` gives negative `layer` priority over `level`. The user selected the latter ordering. Route depth now follows negative `layer=*` first and uses negative `level=*` only when there is no usable underground layer. Stair `level` ranges still describe the stair endpoints. No reference source has been copied into the active project.
- Geometry parity fix: copied and integrated the reference `TunnelGeometry` cross-section engine for straight, buried linear routes. Resolved shapes now get pedestrian/subway/rail/canal/underwater/box/arched geometry, mapped floors, collars, lighting, and shape-specific bore heights in both initial placement and final repair. RouteBatch tracks carved bore cells so later routes do not fill another route's open interior. Removed the reference's central divider piers because they conflict with the never-blocked requirement. Steps and area routes retain their dedicated placement paths.
- Verification for the geometry port: `TunnelGeometryBlockCheck` passed 47 actual-BlockState column checks across seven shapes, including two clear rail-headroom blocks, canal water with open overhead, flooded-bore conversion, and a wide box with no divider. `UndergroundGeneratorGeometryCheck` invoked the active generator over two adjacent in-memory Minecraft chunks using the target OSM IDs, shared node `5569761522`, and identical `layer=-2, level=-1` tags; 16 saved-block assertions passed at the junction and across the chunk seam (band 2, floor Y=60 with a synthetic surface Y=80). These are deterministic block-level tests, not a live world/visual inspection.
- Revalidation after the layer-first change: Java 17 standalone policy checks passed (Plan 91, Route 31, Steps 39, Flight 58, Landing 12, Evidence 17, General 702 scalar + 105 reverse-flight + 6 conflict-order, Decimal 36, Links 14, Clearance 40, Crossing 128, Junction 23, Rooms 16, Lighting 17, Grade replay 317 rows with zero skipped, Bank east 125/west 145, Station 16). `bash gradlew compileJava --no-daemon --console=plain` succeeded with two existing Mixin descriptor warnings; `jarJar`, nested dependency checks, and `git diff --check` passed. This is source/package verification only, not a newly generated-world block check.
- Preserve both user saves; no new test request until a fresh-world check of the latest JAR proves the stair headroom correction, connected-way alignment, and broader route continuity.

## Earlier evidence: user-provided New World (88) archive

- Inspected `/home/user/newworld88.zip` read-only; no save file was modified. Detailed report: `NW88_UNDERGROUND_SAVE_AUDIT.md`.
- Way `660372896` (`highway=steps`, `incline=up`, `layer=-4`, `level=-1`) has 147 attributed placements. Actual saved palette contains 24 stone-brick stair blocks at Y=263, in one orthogonally connected X/Z component; all 24 tread positions have air at Y=264 and Y=265. Remaining placements include 118 full stone bricks, 4 sea lanterns, and 1 light block.
- This is improved evidence over NW87 (which had no stair-state blocks) and confirms treads plus two-block headroom at those exact saved positions. It does not prove complete route/portal/chunk continuity, does not verify all other tunnels, and cannot identify the exact source/JAR revision. Companion runtime log marker is NW36-R3; the save itself lacks a build identifier. Do not call the tunnel invariant fully verified.
- The VIDA FlatBuffers ClassNotFoundException remains reported in the runtime log; the new JAR's nested dependency metadata and classes are verified, but actual Minecraft class loading remains unverified.
- Way `164675824` in this save is tagged `highway=steps`, `tunnel=yes`, `incline=up`, `level=0;-1`, `layer=-1`, `step_count=40`. Its 460 saved attributed placements are stone bricks/smooth stone/lights, with no stair states; sampled surface is Y=278 while the placements are Y=266–270. The archive therefore shows a buried passage, not stairs/portal up to ground. Detailed counts are in `NW88_UNDERGROUND_SAVE_AUDIT.md`.
- Fixed that source gap: `UndergroundSteps` now accepts a surface level-0 landing connected to a negative level when incline direction is known, plans the flight to/from surface height, and treats the route as an open portal wherever its roof meets the surface. Both initial placement and final repair use the same portal-clearance rule. Added regression coverage for `0;-1` up/down flights and portal opening. Underground policy suite passes (clearance 38, steps 39 and all other listed suites); full Forge `compileJava` and JarJar build succeed after this source change; `git diff --check` and nested-JAR checks pass.
- The user save is unchanged; it contains the earlier output. Fresh-world behavior for the new surface-to-underground flight/portal remains unverified.

## Latest change: tunnel-clearance pass + `highway=steps`

- Added a final pass after underground building shells that repairs buried linear and area-route cores: clear interior, restore route floor, rails/water, and mapped flight/static stair treads. Area boundaries retain their 1 m stone-brick wall band. This targets later shell/floor writes refilling a tunnel; standalone underground building interiors are separate room geometry.
- Underground `barrier=wall/fence/...` structures now have a buried placement path using their resolved depth; unsupported underground non-route elements are explicitly prevented from falling through to surface placement. The route-core repair runs after these features, so they cannot seal a route core in the chunk generation pass.
- `StructureTickHandler` now calls the same route-core repair after end-of-chunk invariants, so the live/async placement path also gets a final repair rather than relying only on the initial per-feature ordering.
- `UndergroundRoute.band` now shares the outward-rounded `layer=*` parser and reads negative `level=*` lists when resolving route depth. `building:levels:underground` generates one band per storey (up to 16) unless explicit floor IDs override it. `tunnel:structure` influences arched/tube route crown height; the clearance repair uses the same roof and now explicitly rejects any route cross-section with less than two clear blocks above its floor.
- Recompiled and reran the standalone policy suite: clearance (34), Plan (91), Route (28), Steps (29), Flight (58), Landing (12), Evidence (10), General (702 scalar cases + 105 reversed flights + 6 conflict orders), Decimal (30), Links (14), Crossing (128), Junction (23), Rooms (16), Lighting (17), Bank (east 125/west 145), Grade (317 rows, zero skipped, max step 1, minimum cover 7). All passed. The Studio per-tag edit check also passed. Source-contract checks cover chunk, live, and public single-block placement, including shared arch roof clearance. `git diff --check` passes.
- Added Studio tag-merge regression: when one edited tag is stale, another matching tag still applies, while untouched/newer source values remain unchanged. Standalone Studio edit check passed. `git diff --check` and targeted whitespace checks passed.
- **Forge source compilation now succeeds** with `bash gradlew compileJava --no-daemon --console=plain`; only two existing Mixin `@ModifyConstant` descriptor warnings were emitted.
- Built the distributable with `bash gradlew jarJar --no-daemon --console=plain`. Inspected `build/libs/terraplusplus-2.0.0-alpha.jar`: JarJar metadata now registers exactly one `flatbuffers-java` 23.3.3 dependency, and its nested jar contains both `com/google/flatbuffers/Table.class` and `Utf8.class`. The build previously emitted an additional unregistered 23.3.3 jar while registering only 2.0.3. `build.gradle` now aligns to FlatGeobuf 3.26.2's declared FlatBuffers 23.3.3 and excludes duplicate transitive FlatBuffers/Guava from FlatGeobuf packaging. This verifies the distributable contents, not successful class loading in the Minecraft process.
- Fresh-world/full-passage runtime verification is still pending. User-provided save remains untouched.

- The same-level stair fallback uses `incline=up/down` or signed percentages to orient treads. The earlier NW87 archive for way `660372896` had no stair states; the newer NW88 archive has 24 connected treads with two-block headroom at each. Multi-floor tags now use a planned flight when supported; the newly added surface-to-underground portal still needs fresh-world verification. Both archives remain unchanged.

## Standing constraints

Three of these do not fit the old underground code that is back in use; see "How the old rules differ" at the top.

- **Tunnel traversal invariant:** generated tunnels must never be blocked. Keep the walkable interior continuously open, including at steps, junctions, crossings, portals, and chunk boundaries; walls/roofs must not fill the passage. A first source change repairs buried linear and area-route cores after building shells and restores route floors, rails/water, and stairs. It is policy-tested but not full-build/runtime-verified; standalone room shells still need an explicit clearance audit. Verify in a fresh world, not only from tags or block attribution.
- **Tags are the instructions:** generate geometry from the effective OSM/Studio tags; do not hard-code a location-specific height or override a tag with an inferred peer value. Players can add and edit tags, and those edits are authoritative per tag: preserve untouched tags and do not let an unrelated stale original tag prevent a changed tag from applying. If explicit tags genuinely imply incompatible geometry, report/handle that conflict rather than silently guessing.
- Station remains deliberately set to layer 3 for explicit Studio override testing; do not call this a bug. User says station should normally be at layer 1.
- Studio edits apply independently per tag. An unrelated stale original tag must not block the changed tag; untouched tags remain unchanged.
- Normal left-click does nothing; preserve inspect/compare behavior and left-drag pan.
- Preserve saves; don't modify the provided save.
- Explain simply; no success claims without verification. The user authorized the narrow station fallback even if generation breaks.

## Player-added and edited tags
`WayEdits.resolve` already applies each changed tag independently, supports adding a tag whose recorded prior value is absent, and preserves an unrelated updated source value when that tag's own edit is stale. Added a regression case to `tools/StudioEditsCheck.java`; the standalone check passed. Full generator/build integration remains pending.

## Existing underground coverage

This section and the ones below describe the newer code that was taken out.

Previous work includes basement building policy, zero-floor handling, underground building tags, `location=underwater`, `min_level`/`max_level` fallback with explicit `level=*` precedence, decimal/list layer rounding, buried transport/footway routes, crossings/junctions, stairs/flights/landings, rooms/lighting and regression tools. Read `UNDERGROUND_OSM_PLAN.md`, `UNDERGROUND_OSM_AUDIT.md`, and `OSM_TAG_GROUPS.md` for full intended coverage and limits.

## Previous verification (before current stairs edits)

Earlier Java 17 standalone policy checks passed: 88 plan checks, plus Route, Steps, Flight, Landing, Evidence, General, Decimal, Links, Crossing, Junction, Rooms, Lighting, Bank, and Grade. Those historical results predate the latest edits; the latest standalone results are in the section above. Forge compile and JarJar packaging now both succeed; full runtime behavior remains unverified.

## Key files

- `src/main/java/net/buildtheearth/terraplusplus/generator/osm/UndergroundSteps.java`
- `src/main/java/net/buildtheearth/terraplusplus/generator/osm/OsmStructureGenerator.java`
- `tools/UndergroundStepsCheck.java`
- `NW87_UNDERGROUND_SAVE_AUDIT.md`

## Workspace cleanup note (2026-12-21)
Removed regenerable `terra3/build`, project Gradle state, `/home/user/.gradle` downloads/toolchain, compiler argument scratch files, Python bytecode, and temporary test-generated logs. Kept all source, reports, reference files, user saves, and other project data. A future Gradle build must re-download Gradle/dependencies and provision Java 17 (system Java 21 remains). Removed redundant/stale ZIP exports whose contents are represented by extracted folders/current source: Maps-V1.0.zip, terra3_reference.zip, Terra3-Combined4.31.zip, Terra3-Station-Layer-Fix-Source.zip, and the old Terra3-Update*.zip patch bundles. Preserved all New World save ZIPs and WebMaps-Confidentiality-Handoff.zip. Snapshot candidate is now ~172 MiB, still ~44 MiB above the 128 MiB limit; reducing further would require deleting preserved world saves or another project, which was not authorized.

## 2026-12-27 — reading the owner's real save (New World)

Read the supplied save block-by-block instead of guessing. New offline tools are in
`tools/` (`save_scan.py`, `save_dump.py`, `save_site.py`) and `tools/save_proj/`
(standalone block <-> lat/lon converter built from the vendored projection classes,
plus `toblocks.py`, `probe_way.py`, `cover_way.py`, `tunnel2.py`, `slice.py`,
`area_cov.py`, `stairs_scan.py`). Full write-up: `/home/user/SAVE_READ_2026-12-27.md`.

What the save says, per owner item:

1. Platform 2 & 3 — built: 248/278 sampled columns `smooth_stone` at y 601–605, nothing on top.
2. Secunderabad Junction — floors (`smooth_stone` y 603/608/613/618/623, roof `stone_bricks` 628)
   and stairs/doors are present in these chunks.
3. St Johns Road — `black_concrete`/`yellow_concrete` y 603–606, incl. y 604 under way 635428057
   (+24 = layer-3 offset). First 350 m of the way is not in the save (chunks not generated).
4. Howrah (way 204283631) — asphalt + yellow paint y 83–85 over water y 63 for the whole span.
   This **contradicts** the harness "before" result (`smooth_stone` for 531 m). Item 4 is
   therefore unverified, not fixed-in-fact. Stone deck *is* present in the widened outline
   (way 325369042) — e.g. column 10677880,-3064686 has stone at deck level 83.
5. Rail Nilayam underpass — floor steps 592 → 582 → 581 → 580 → 587 → 589 → 590 → 592 in 91 m;
   two road levels (580 and 587) coexist in one slice at z = −2032032. Broken as reported.
6. Golden Gate (way 537838948) — deck only 0–182 m (y 119→96) and 1261–1499 m (y 73→89);
   210–1235 m has no deck (only the 1-block cable); 1527–2051 m chunks not generated.
   So the whole main span is empty, not "cut short at one end".

Next: (a) Golden Gate — find in the code why no deck is written 210–1235 m over water;
(b) item 5 — resolve the buried floor once along the way, refuse >1-block jumps;
(c) item 4 — re-run the harness with `gen real` and compare with the save before claiming anything.

### 2026-12-27 (later) — item 6, Golden Gate: the gap is the main span

Rebuilt the toolchain (JDK 17 + gradle, BUILD SUCCESSFUL 18 m 30 s). Harness fix: the mod's height
data has **no value over the strait** (632 923 of 1 451 979 columns of the Golden Gate box), and
`groundAt()` turns that into NaN — the harness used to treat those as dry land at sea level, which
is why earlier harness runs built a full 2 km deck. `GroundRun.java` + `WorldRun.java` now model
"no height" as deep sea, as the game does.

Measured in the save along way 537838948 (±40 m, every column): deck 0–210 m (y 96→119) with tower 1
at station 2 m (top y 287); **nothing at all 210–1 245 m**; deck 1 245–1 500 m (y 73→89) with tower 2
at 1 339 m (top y 288); 1 527 m+ not in the save. So the missing piece is exactly the main span
between the two towers, not a shore or a chunk edge.

With the sea modelled, the harness still plans and creates the deck over that band
(`BRIDGEDBG ... nanGround=291/493 | 982m base=57.6 raise=9.8 top=67.4 | columns=174 topRange=67..67`).
So the height/NaN chain is not the cause. Remaining differences: the game's own map-data tiles per
chunk, `classify()` returning OCEAN, and the fact that saved chunks are not rebuilt.

Debug hook added to `OsmBridgeBuilder.java` (`debugPlans()`, inert unless `-Dterra.debugBridge=<id>`).
Write-up: `/home/user/ITEM6_NEXT_2026-12-27.md`.

## 2026-12-27 (elevation-source audit, item 6)

- Source data over the Golden Gate main span is **healthy**: regional Mapterhorn z15 tiles
  `15/5235/12659-12661`, real bathymetry −22…−100 m, 0 failed tiles, 0 parent fallbacks,
  `raw == final` on all 65 way stations (`ElevProbe`).
- Found the sharp correlation: the deck exists exactly where ground > −49.5 m and is absent
  where it is deeper. Crossing points 182–212 m and 1243–1274 m (mod metres) vs the save's
  210/1245 m. `groundAt()` maps ≤ −49.5 m to NaN and `sampleRaw` uses −50 as the "no answer"
  sentinel, so a real 50 m depth is indistinguishable from unmapped void.
- Measured defects (not the cause of the gap): cold first sample returns the bundled bathy
  value (−14.5 m instead of −94.3 m) after an 18.9 s fetch while `getTile` waits 3 s; failed
  tiles are sticky for the session; `OsmStructureGenerator` has no tile-readiness wait
  (`awaitTilesForChunk` is called only from TerraChunkGenerator:4015); bundled bathy is ~80 m
  too shallow here.
- Harness now has `-Dterra.realElev=true`; warm and cold runs gave **byte-identical** dumps
  (md5 bdb8a98a…) and both build the span deck ⇒ elevation cold-start is not what removes it.
- Next: `GroundRun` stores −999 for every column ≤ −49.5 m, so the harness never sees the real
  seabed (y ≈ −31 under the channel). Re-run with real seabed heights and compare.
- New: `tools_run/ElevProbe.java`, `tools_run/ColdRun.java`, `tools_run/deckcov2.py`,
  report `/home/user/ELEV_SOURCE_AUDIT_2026-12-27.md`.

## 2026-12-27 (item 6 — Step 0 result, verdict)

- Seabed hypothesis **refuted**: with real bathymetry in the harness (GroundRun now uses
  `previewMeters` and `getOceanFloorY`; `Y -43 to 203, without height 0`) and with
  `-Dterra.realProj=true` (real Dymaxion projection) the current code builds the deck across
  the whole stretch the save is missing (`gg2_proj3`: deck 0–1300 m haversine, only gap
  1325–1621 = the far approach, outside the save's extent).
- Two harness bugs fixed en route: `gg2.box` never covered the bridge's north 400 m
  (way starts 37.8244, box ended 37.8210) — box now `37.8055…37.8270`; and the local linear
  frame was not representative (plan `top` 71–72 flat vs 76→93→72→78→87 with the real
  projection).
- **Verdict: the save's chunks are fossils of an older build.** Evidence: bridge decks in the
  save are asphalt + paint while the current code paves `SMOOTH_STONE`; save towers at 2 m and
  1339 m of 1966 m while current `suspension()` uses 0.2/0.8·len = 393/1573.
- Next: regenerate the 210–1245 m band in a copy of the real save with the current build and
  re-measure. Then item 4 (deck material) should be re-checked on a newly generated bridge.
- New tools: `tools_run/DeckDump.java` (blocks → lat/lon via the real projection),
  `tools_run/covcsv.py` (station coverage from that csv), `WorldRun -Dterra.realProj`.

## 2026-12-27 (priority task: OSM 0/1/2-dimension → 3D, first slice EXECUTED)

- Registry built from the three Carto pages: **546 rows** (`/home/user/OSM_3D_ARCHETYPES.tsv`),
  every row carrying dimension + archetype + treatment (prop / linear / area / handled / label).
- **0D executed**: `config/terraplusplus-osm-blocks.json` nodePrefabs 14 → **75** (61 new
  archetypes + 13 generated stand-ins + merges into existing ids). Proven in the mod's own
  loader: `NodeProbe` → `rules=112`, 26/30 sample tags resolve; the 4 misses are correct
  (`power=tower`, `highway=street_lamp`, `natural=tree` have dedicated builders, `place=city`
  is a label).
- Coverage gate: `tools_archetypes/validate_config.py` → PASS (245 prefab / 3 handled /
  68 label-by-design of 316 point rows; 127 linear; 101 area).
- **Correction recorded**: roofs are NOT flat-only. `resolveRoofType()` (OsmStructureGenerator
  7472) already has FLAT/GABLED/HIPPED/PYRAMIDAL/DOME/ONION/MANSARD/SKILLION from `roof:shape`;
  the 2D job is completeness + shell verification, not adding roofs.
- Known limit of the 0D slice: a prefab is a 1×1 vertical stack (no footprint). Next slice A
  adds `layers` (small grids) to NodePrefabRule + loader + placeNodeFeature.
- Next: slice A (prefab footprints), B (roof completeness + closed-shell check), C (1D
  verticals: retaining walls, guard rails, power lines, pipeline), D (6-view voxel renderer as
  the acceptance rig). Plan: `/home/user/OSM_3D_PLAN.md`.

## 2026-12-27 (slice A EXECUTED: multi-block prefabs)

- `config/terraplusplus-osm-blocks.json`: **77 nodePrefabs** (was 75), 37 overrides, configVersion 4.
  9 of them carry a `layers` grid: bench 3x2x3, bus_stop 3x2x4, shelter/kiosk/toilets 3x3x5,
  fountain 3x3x3, picnic_table 3x3x2, hut 5x5x7. Gate: `validate_config.py` -> **PASS**
  (245 prefab / 3 handled / 68 label / 127 linear / 101 area / 2 prop).
- Java: `NodePrefabRule` got a 10th field `BlockState[][][] grid` + `cols/rows/layers/hasGrid`
  and `parsePrefabLayers()`; `placeNodeFeature` writes one cell group per chunk and rotates the
  grid CW for E/S/W via `prefabCellAt()`.
- Verified with the real loader and the real generator (`NodeProbe`, `WorldRun`, `PropDump`,
  `check_props.py`): flat frame 31/32 props match the config cell for cell; real projection
  26 exact / 2 partial / 4 missing, all in the far "no road" test group where the harness has no
  height data (open question, not solved).
- **3 bugs fixed on the way**: (1) every point prop was gated on `config.streetLights` (final
  placement pass) so switching street lights off deleted all props; (2) a footprint's base height
  came from each column's own ground, so prefabs came apart on slopes — now one base height from
  the anchor elevation; (3) rules with two `match` keys never fire (`picnic_table` had leisure+
  amenity, `clock` had amenity+man_made) — builder now splits them, gate fails on multi-key rules.
- Debug aid now in the code: `-Dterra.nodeDebug=true` makes `placeNodeFeature` print why a prop
  was dropped and one line per written cell group (chunk, facing, base height). Off by default.
- Report: `/home/user/OSM_3D_SLICE_A_REPORT.md`. Next: slice B (building roofs).

## 2026-12-27 (slices B/C/D + jar built and tested)

- **Roofs**: 7 new shapes (`gambrel, saltbox, sawtooth, cone, apse, bell, side_hipped`) with their
  own rise functions in `OsmStructureGenerator` + tag mapping in `resolveRoofType`; `roof:height`
  is the roof thickness, `roof:levels` stacks the shape in that many storeys; the new shapes also
  have default heights in `OsmStructureIndex.roofHeightBlocks()`. Check: 18/18 buildings, 0 holes,
  peak where the shape says it should be.
- **1D verticals**: `power=line|minor_line|cable` ways were never indexed — added as
  `PYLON/power_line` and drawn as a cable line (`placePowerLineWire`, 8 m default, `height` tag
  wins); guard rails `iron_bars` 2 high; overground pipelines 2 high; `PYLON` and `NODE_FEATURE`
  are now enabled regardless of `config.streetLights`.
- **Jar**: `defaultConfigJson()` now reads `/config/terraplusplus-osm-blocks.json` from the jar
  (the Java-built rules stay as a fallback). Proof: with the config file deleted, the jar recreates
  it, byte-equal, 114 rules, 77 prefabs, 9 with grids.
- **Jar test** (jar on the classpath, `tools_run/jartest.sh`): props 32/32 pass, roofs 18/18 pass,
  8/8 vertical lines continuous. Jar copied to `/home/user/dist/`.
- New tools: `make_buildings_site.py`, `make_lines_site.py`, `check_roofs.py`, `render6.py`.
- Reports: `/home/user/OSM_3D_SLICE_BCD_REPORT.md`, `/home/user/OSM_3D_ROOF_VIEWS.txt`.

## newworld2.zip read (2026-12-27)

The uploaded world (`/home/user/worlds/newworld2/New World (2)`, Forge 1.20.1, Terra++ 2.0.0-alpha +
terracubes + cubicworldgen) is a real save with three real OSM areas: Copenhagen (Nationalmuseet), Munich
(Frauenplatz/Rindermarkt) and Hyderabad (Uppal). 8602 chunks, 2747 attributed OSM features, 3.58M attributed
blocks. It was generated by the **pre-prefab build**: bench = 1 `oak_log`, picnic table = 1 fence + plate,
fountain = flat quartz pad, no `power=line` features at all, no guard rails. It is therefore the "before"
baseline for slices A-D, not a test of the new jar.

Read with: `tools_archetypes/{leveldump,anvil_read,scan_world,tpoa,worldview,render_city}.py`;
full feature table in `/home/user/world_features.csv`; maps `world2_{copenhagen,munich,hyderabad}.png`;
report `/home/user/NEWWORLD2_ANALYSIS.md`. Note `anvil_read.decode()` now accepts a y window — use it,
full-column decoding of that save OOMs.

## Three live-test bugs fixed (2026-12-27)

1. **power=line ways were never fetched.** The Overpass query asked only for `node[power~tower|pole]`;
   added `way[power~^(line|minor_line|cable)$]`. Verified on real data: 298 `chain` columns for a
   220 kV way (feature 790629969) at y=78. `strings` on the old jar's `OsmStructureIndex.class`
   proves the clause was absent there.
2. **Roofs were hollow shells.** `placePitchedRoofColumn` now fills the body and lays the top block of
   every sloped column as a stair facing uphill (`roofUphill()`). Stair-topped columns: gabled 84/108,
   pyramidal 77/108, cone 45/108 (were 0). Roof gate still `pass=18 fail=0`.
3. **Portal ramps ate the buildings above them.** `builtCell[][]` mask + `buildingAbove` parameter to
   `placeUnifiedTunnel`, plus `buildingCoversPoint()` for the live path. A/B on a synthetic block over
   a tunnel mouth: 11 632 → 11 872 columns (the missing 240 was the ramp bite).

Jar: `dist/terraplusplus-2.0.0-alpha-slim.jar`; before-fixes jar kept as
`...-slim-BEFORE-FIXES.jar`. Report: `/home/user/BUGFIX_3_REPORTS.md`.

Harness notes for next time: `tools_run/mkcp.sh` builds a de-duplicated classpath (the old
`jartest.sh` find picks fastutil 8.3.1 before 8.5.9 → `NoSuchMethodError` on bootstrap); the
client-extra jar is needed on the classpath (`~/.gradle/caches/forge_gradle/minecraft_repo/versions/1.20.1/client-extra.jar`)
or `Language.loadDefault` dies; `jdk17` and `.gradle` need symlinks under /var/tmp because
`jartest.sh` hardcodes those paths. Gradle: `--no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1000m -XX:MaxMetaspaceSize=448m"`;
the first run dies (daemon killed) at the refmap stage, the retry succeeds.

## newworld3.zip read (2026-12-27)

Four areas (Munich 1.19M blocks, Copenhagen 1.25M, Hyderabad-N 509k, Hyderabad-Uppal 293k), 3363
features, 3.74M attributed blocks. Fixes confirmed in the save: `way/243231103` now exists as
PYLON/power_line with 753 blocks at y 556..562; roofs carry thousands of stair-topped columns
(gabled 6054/12992, mansard 2283/4080) against 0 in the before-fixes jar. Tunnel fix not observable
in these areas (197 tunnel-tagged features, no isolatable portal-under-building case).

Props are still old single blocks (bench 440 × 1, picnic 2) → the on-disk
`config/terraplusplus-osm-blocks.json` was written by an earlier build with `configVersion 4` and no
prefabs, so it never got merged. `OsmBlockMappingRegistry.reload()` now self-heals: if the file
yields zero prefab rules it merges the packaged default, writes it back and logs a warning. Jar in
`dist/` is 11 494 417 B; props harness dump unchanged (md5 7e4cae73…).

## The four new bugs (2026-12-28)

Fixed and measured with the real generator; full write-up in `~/BUGFIX_4_REPORTS.md`.
Jar `dist/terraplusplus-2.0.0-alpha-slim.jar` 11 496 704 B, md5 `a5c28b17…`;
`validate_config.py` → `RESULT: PASS`, roof gate `pass=18 fail=0`, props md5 `7e4cae73…` unchanged.

1. **Tunnel without `layer`** — the passage was already buried; the *open portal* headwall was the
   bit standing on the street. A passage with no layer/level/location=underground shorter than
   90 m now keeps its bore and gets no mouth: `way/980220977` blocks at/above ground 38 → 0
   (final jar, site `tunfoot`).
2. **Stair mouths deleting buildings** — `placeSubwayStairsWay` skips the mouth when
   `buildingCoversPoint(lat,lon)`; the station stays. Munich `mplatz` A/B (`-Dtpp.stairguard=0`):
   steps blocks 42 044 → 38 031, buildings +1 409, Galeria `85765746` footprint columns 3 185 → 3 259.
3. **Charminar** — three causes: (a) `way/695684926` (`building:part, height=5, marble, name=floor`,
   104×105 m) was a hollow box with a marble roof on a ring of 474 pillars → low flat
   building/parts (≤6 m, no roof shape) are now filled solid after the room pass (6 486 blocks per
   level, 45 310 total vs 21 801); (b) elevated tower parts build their own shaft down to the
   ground (Frauenkirche `222512592` 3 886 blocks y130..169 → 14 177 y70..169), other min_height
   parts get wall/corner support columns (cap 80); (c) standalone `man_made=tower` no longer
   honours `min_height`.
4. **Power lines from `cables`/`circuits`/`voltage`/`wires`** — `way/790629969` (cables=6, 220 kV):
   298 single chain blocks at y78 → 1 621 blocks, y92/93/94 three phases each side at ±2 m plus
   y95 shield wires; height by tag else voltage class. Still no catenary sag.

Test switches kept in `OsmStructureGenerator`: `-Dtpp.podium=0`, `-Dtpp.stairguard=0`.

### Power-line branches, second pass (2026-12-28 12:01)

The synthetic grid `/var/tmp/osm/powergrid.json` (15 lines, one per tagging case) found two real
flaws in the first cable model: `cables=12` collapsed onto 6 wires (only two sides existed) and an
untagged line fell back to 2 wires stacked on the centre line. Layout is now: cables tag, else
circuits*3, else 3; conductors fill a crossarm row of at most three, spread evenly (±2/0/±2, a pair
±1, a single on the line); each further circuit one block lower; earth wires one block above the top
row (2 for ≥220 kV, 1 for ≥66 kV); heights follow the 22-block pylon (8 for minor_line) so nothing
hangs above its own tower. Real line `way/790629969`: 8 conductors/metre, y 90/91/92 with tower tops
at 92. Jar rebuilt, 11 496 705 B, md5 `3714be0c…`; `RESULT: PASS`; roof gate 18/18.

### way/790629969 (220 kV, cables=6) — sag + crossarms (2026-12-28 12:07)

The way is 40 `power=tower` nodes, 9.69 km, 248 m average span, no height/wires/circuits tags.
Added on top of the six-conductor layout: `SAG_RATIO = 0.022` of each span (parabolic sag, ~5 blocks
mid-span) and pylon crossarms (5 blocks across both axes at the two conductor rows + a 3 block top
bar), so conductors leave a real arm, dip, and come back at the next tower. Measured on the real
line: cable y range was flat 90..92, now 85..92 with the dip mid-span; tower blocks in view 80 → 104.
Jar 11 497 480 B, md5 `18976e4c…`, `RESULT: PASS`, roof gate 18/18.
Still open for this line: tower height by voltage class (mast is 22 blocks for every voltage),
lattice legs instead of a pole, clearance over buildings under a span, junction towers shared by
two lines, and sag from real tension (0.022 is a constant).

### Power-line dimensional audit (2026-12-28 12:18)

Checked three shape doubts instead of guessing. (a) Wire continuity: 1 614 cable blocks, 0 without a
3D neighbour — the 1 m sampling is fine, nothing to fix. (b) Tower height: every mast was 22 blocks;
the tower node now reads the voltage of the line through it (`powerVoltageThroughNode` over the new
`activeChunkAll` ThreadLocal, set in `generateStructuresFromList`) and uses one class table
(`pylonHeightFor`: 220 kV 30, 132 kV 24, 33–66 kV 18, LV/unknown 12, minor_line pole 8) shared with
the wires. Measured on `way/790629969`: tower tops 92 → 100, conductors y 93..100, sag to 93,
0 isolated blocks. (c) Still open and known wrong: wire height = ground under the column + mast, not
tower tops, because there is no lat/lon → ground sampler (only per-chunk `solidYs[16][16]`); needs a
sampler or a tower-top cache with fallback. Jar 11 498 057 B, md5 `94ea8826…`, RESULT: PASS, roofs 18/18.

## Power 0D / 1D / 2D implemented (2026-12-28 13:00)

Jar 11,501,035 B md5 `a038fd23794ec59ed9e6c3458ed3b417` (dist/, 12:53). validate_config PASS,
roofs 18/18, cable matrix 15/15, deterministic (identical md5 on repeat runs).

Source changes (all in `generator/osm/`, plus 3 enum switch sites):
- `OsmStructureIndex`: `SUBSTATION` (power=substation|plant|switchgear) and `TRANSFORMER`
  (power=transformer) types; `isEnabled` branch; node prefab no longer overrides power nodes;
  TRANSFORMER added to the point-feature list.
- `OsmStructureGenerator`: `placeSubstation` (2D fenced switchyard: yard, fence, 9 m transformer
  bays, 16 m gantry grid), `placeTransformer` (0D unit), `towerHeightFor` (own height tag wins),
  lattice `placePylon`, `towerBaseY` (TDf elevation → surface Y) and span anchoring in
  `placePowerLineWire`, wire gate now `distanceToLine` (clamped) instead of the signed
  infinite-line distance.
- `StructureTickHandler`, `OhmStructureIndex` (`isEnabled`), `StructureDateEstimator` (1882):
  new enum cases.

Removed again, do not re-add: `TOWER_TOPS` per-chunk cache (nondeterministic across runs) and
`distAlongLine` for the span parameter (returns total length outside its 20 m window; use
`projectOntoSegment` on the nearest segment).

Sites: `/var/tmp/osm/subst.json` (120x80 m yard + 3 transformers + line), `anch.json` (200 m span,
towers height 40 and 24, asymmetric box so the harness terrain is not symmetric).
Dumps: `/var/tmp/run/subst8.gz`, `anch_new3.gz` (new) vs `anch_old3.gz` (old), `powergrid5.gz`,
`power_det_a.gz`/`_b.gz`, `roofs_new5.gz` + `roofs_new5.csv`, `matrix5.txt`, `wire_extent.txt`.
Class dir for the patched build: `/var/tmp/cls8`.

## Open defects after the first real world save (2026-12-28 13:40)

World save analysis: `WORLD4_ANALYSIS.md` (72 regions, 85,708 marker blocks read straight out of the
region files; reader is `tools_archetypes/read_world.py` — `info` / `scan` / `blocks`).

- **D1** 1D tower link: 35 of 740 towers carry their conductor; 416 are ~19-20 blocks below it.
  Fix = tile parser attaches `power=tower|pole` nodes within 30 m of each `power=line` way, generator
  spans through those peaks.
- **D2** indoor stairs (`way/270862215`, `way/270862218`) inside `way/80965632` (Marienplatz 11):
  52 and 248 blocks at y57-65 / 57-70 with 25 and 100 **air** blocks — hidden under the building
  floor and punching a hole through it. Fix = interior stairwell rules (start at the building floor,
  carve only interior columns, stop at the foundation, never write air into the shell).
- **D3** `way/980220977` (footway, tunnel=yes, no layer/level, Copenhagen) built at y58-62 while the
  surface ways sharing its end nodes are at y69-70: path severed. Fix = level continuity at shared
  nodes; no-layer tunnels whose ends join surface ways stay at level 0 with portals where they dip.

Dumps: `tunfoot_now.gz`, `mplatz_now.gz` (cls8). Sites: `/var/tmp/osm/tunfoot.json`, `mplatz.json`.
Priority: D1, then D2+D3 together (same continuity rule).

## Round 2 (2026-12-28) — what changed, what is still open

Jar `dist/terraplusplus-2.0.0-alpha-slim.jar` (11,509,163 B, md5 03249710e72eacc9129c064f9665b540).

DONE
- 1D: span runs through tower peaks; tower peak comes from the same terrain sample the wire uses
  (`towerBaseY(s.nodes[0],sy)+height`). Real OSM, 4 corridors, 23 towers: 91 % -> 96 % within 2 blocks
  of the peak (/var/tmp/run/d1_final.txt). Real-save re-check still to do.
- 0D: `placePylon` rewritten (tapered legs to real ground, brace rings, 1-2 arm pairs exactly at the
  conductor levels, earthing peak, pole/portal/h-frame branches, `height=*` honoured).
- 2D: `YardPlan` from the mapped polygon + tags. Busbar rail, bay count from bay/bays or voltage class,
  transmission vs distribution gantry height, incoming line lands on the busbar when it ENDS in the
  yard. On way/243355872: mast axis deviation 72.4 -> 3.9 blocks, 2 -> 6 bays (voltage="220000;132000"
  used to parse as -1; `voltageOf` now takes the highest value).
- D3: walkable `tunnel=yes` with no `layer`/`level`, <=120 m, not railway=subway is level 0.
  way/980220977: 1,085 blocks at y58..62 -> 0 blocks, 0 columns below y66.

OPEN
- D2 (stairs inside a building): NOT fixed. The index flag `OsmStructure.insideBuilding` exists but the
  generator ignores it (`s.insideBuilding && false`). Routing it into the current street-stair
  excavator lost 381 building blocks and doubled the air carved (100 -> 215) on Marienplatz 11.
  Needs an interior stairwell renderer: flight kept, hole only in the slab footprint, shell/roof
  untouched, top clamped to the floor.
- Real-save acceptance for 1D (read_world.py + tower/conductor offsets) after regenerating a region.
- Wires still cross buildings (known, accepted).
- The scratch reader bug: decode z as `((k>>4)&15)+cz*16`, not `(k>>4)+cz*16`.

## Round 3 scope (added by the user, before implementation)

See `/home/user/ROUND3_SCOPE.md`. Two additions, both keyed off the building's own tags:

1. 0D extended — the building INTERIOR follows its OSM Carto symbol family (`amenity`/`shop`/
   `tourism`/`office`/`leisure`/`emergency`): shelves for shops, beds for hospitals, pews for places of
   worship, seat rows for cinemas, racking for warehouses, room grids for hotels/schools/offices.
   Implemented as a per-building cached `InteriorPlan` (local frame from the outline, pure
   `interiorBlockAt(along, across, storey)`), because placement is per-block in arbitrary chunk order.
   Interiors are INFERRED from the type — OSM has no room polygons here — and must be described as such.
2. Doors: guarantee a door on every building >= 20 m2, choose the edge facing a mapped way when there is
   no `entrance=*` node, door kind from entrance=* (main/shop/service/exit/stair/lift/no), roller doors
   for warehouse/industrial/fire_station, no adjacent doors on one edge, porches may not delete another
   structure's block, and every door registers an entry cell for the interior corridor.

Order: the three queued checks (detector, yard terminal/bays, slice render) -> doors -> interiors -> D2
interior stairwell (shares the InteriorPlan frame) -> visual pass.

## Round 3 step A done

- `tools_archetypes/power_metric.py` committed: parses a WorldRun dump, detects towers (rules in its
  docstring: iron_bars columns >= 4, 8-neighbour components, bbox <= 12, height >= 8, reject anything
  standing on a generator-written surface - that last rule is what stops the substation gantry grid
  being counted as towers, which reported 116 instead of 5 in corr2), and prints LITERAL + STRICT.
  Counts: corridor 10, corr1..4 = 8/5/4/4, matching OSM.
- Numbers: LITERAL 100 % before and after (the boxes cannot discriminate); STRICT 87 % -> 94 %.
- Fixed: `OsmStructure.towerNodeVoltage` (tile-parse resolution), poles materialise 8 m into
  `towerHeightM`, `towerPeakY` uses `pylonHeightFor(v,null)` like `placePylon`. STRICT 84 % -> 94 %.
- Jar rebuilt: 11,509,985 B md5 91b99b17116b24ce8fbebce1bb6108f0.
- NEXT: high-relief site + `-Dterra.wire.legacy` A/B, then step B (yard terminal/bay slots inside the
  polygon) and step C (slice render), then doors, then interiors.

## Round 3 progress (mid)

- `-Dterra.wire.legacy=true`: pre-D1 wire anchoring from the same build. A/B on 33 towers is FLAT
  (94 % strict both ways) - the harness cannot reproduce the 20-block failure mode.
- `powerline.box` was wrong (covered 1 of 40 towers); fixed to the line's real bbox.
- `tools_archetypes/slice_render.py`: plan + elevation PNG of a dump, `--owner` to isolate a structure.
- `tools_archetypes/power_metric.py`: committed detector + LITERAL/STRICT metric (rules in docstring).
- 2D yard rewritten for legibility (flat apron, busbar rail on posts, 6 bays with transformer tanks).
- Doors: `doorKindFor` (entrance=no, industrial/fire_station roller), `hasWallEntrance` fallback so a
  building whose entrance nodes are off its outline still gets a geometric door, band 2.5 -> 4.0 m,
  and `-Dterra.door.stats=true` prints the per-building gates. Measured 41 % of buildings have a door;
  dominant gate is "no wall block on the chosen door edge" (82/120) = buildings whose walls belong to
  their building:part children. NEXT: parent/part door resolution.
- Not started: interiors by Carto symbol, D2 interior stairwell.

## Round 3 progress (doors + interiors + yard bays done) — 2026-12-28

Jar: `dist/terraplusplus-2.0.0-alpha-slim.jar`, 11,524,778 B, md5 `e073ed22daea52983dd0b3a9e71392c3`.
Full tables in `/home/user/BUGFIX_4_REPORTS.md` (section "Round 3 in progress").

- **Doors: root cause was an edge INDEX, not parent/part.** `closestEdge == doorEdge` compared an
  index from another code path; on real data it names edges the wall raster never touches
  (id 38484490 doorEdge=0 vs walls on 13/9/18). 242 of 245 walled buildings have no `building:part`
  children, so the parent/part hypothesis is dead. Replaced by a geometric door anchor (outline edge
  nearest a public way, ≤1 edge either side at corners) + cardinal-snapped facing on EVERY edge (a
  rotated wall now gets a real leaf instead of a bare AIR hole) + single-block doors on diagonal walls.
  Save-level coverage: Munich box 39 % → **85 %** (277/326), Marienplatz 38 % → **84 %** (273/324);
  generator self-report 120 → 44 doorless of 344.
- **Interiors by Carto symbol family** in new `OsmInteriors.java` (supermarket aisles+tills, hospital
  wards+beds+nurse station, cinema seats facing the screen, warehouse racking + loading strip,
  office/hotel/school room grid off a corridor, worship pews+altar, fire station engine bays; else
  hollow shell). Corridor is anchored on the front door and never furnished. A/B switch
  `-Dterra.interior.off=true`; measured in the save: Marienplatz +71,736 furniture blocks across 163
  buildings, and +2.9k…+24.4k per family on five real Hyderabad sites (see report table).
- **Yard bays now searched inside the outlined polygon**: `YardPlan` carries a per-bay across-axis
  window; on the real 220/132 kV yard (OSM 243355872) transformer tanks 14 → **35**, iron 541 → 694.
  A/B switch `-Dterra.yard.bboxbays=true`; renders `render_yard_bays.png` / `render_yard_bbox.png`.
- **D2** re-verified on real saves: Apollo hospital site 278 stair columns spanning ≥2 storeys, 0
  treads with a solid block within 4 above.
- New tools: `tools_archetypes/fetch_interiors_site.py` (real OSM extract per family, writes
  `/var/tmp/osm/int_*.json|box`). Debug flags: `-Dterra.interior.stats|debug|off`, `-Dterra.door.stats`,
  `-Dterra.yard.bboxbays`.
- NEXT: 3 remaining door gates (13 anchor-edge, 10 band, 18 minHeight/part) to get the last 44;
  polygon-clip interior plans; tower variants (`height=*`, pole, portal) and a real-region 1D rerun.

## Round 3 follow-up — door definition corrected, terminal clamp measured and fixed

Jar now 11,528,036 B, md5 `ab39d5c2449d2260055b056b99873062`.

- **Door coverage was under-reported.** Counting `building:part` volumes as buildings diluted it.
  Munich box: BUILDING 238/262 = 91 % → **243/262 = 93 %**; BUILDING_PART 39/64 = 61 % → 41/64 = 64 %.
  12 of the 14 doorless structures in the dump are parts with a parent that owns the ground floor
  (church towers, `min_height` wings) and should not have a street door.
- **The gate tally was misreporting causes.** `DOORSTAT` now prints the full reason vector for every
  doorless building. It showed the dominant real cause was the along-edge **band** (measured from the
  closest edge midpoint while the anchor sits on a neighbouring edge): the band is now geometric, and
  a door column is always a real leaf, never a bare AIR hole.
- **New scope-B measurement, terminal clamp** on the real 220/132 kV Hyderabad yard: conductor runs
  reaching the yard 35 → 24, ending on yard steel 20 → **19 (79 %)**, 5 level overflights that should
  stay up, and **0 unaccounted** (before: 10 ended in mid air). Cause: `substationBusbarYAt` only
  clamped within 30 m of the line's end node, so a line ending in the far corner of a 250 m yard flew
  over it; the test is now "does the line END inside this yard", crossing lines keep their height.
- **That fix over-reached and the 1D metric caught it**: clamping every column in the yard also
  clamped the line's own tower columns (corr2 LITERAL 100 % -> 75 %, conductor 19 blocks below the
  peak). Tower footprints (8 m) are now excluded from the clamp. Post-fix 1D on corridor+corr1..4:
  34 towers, LITERAL 34/34 = 100 %, STRICT 32/34 = 94 % - unchanged from the baseline.
- Still open: 19/262 BUILDINGs doorless, interior plans not polygon-clipped, 1D tower variants
  (`height=*`, pole, portal) unverified and the wire A/B still flat.

## Round 3 follow-up 2 — tower variants (0D) and polygon-clipped interiors

- **Tower variants, checked on real Dutch OSM** (`tools_archetypes/fetch_tower_site.py`):
  - `design=portal` / `design=h-frame*` were built as LATTICE towers: the code only read the niche
    `tower:type`. New `isFrameTower` reads design/structure/tower:type. (33 mapped portal towers in
    one box were all wrong before.)
  - `height=*` was honoured by placePylon but not by towerPeakY, so a tagged tower stood with its
    conductor at the voltage class; the cap is now shared (MAX_TAGGED_TOWER_H = 150) and the real
    120 m TenneT tower carries its conductor at its peak (LITERAL 2/2).
  - A lone `height=*` tower is now attached to its line; only TAGGED lone towers, because attaching an
    untagged one stamps it with the highest voltage through it (that cost corr2 a tower, 8/8 -> 7/8,
    and is why the gate is the tag).
  - Post-fix 1D: corridor+corr1..4 = 34 towers, LITERAL 34/34 = 100 %, STRICT 32/34 = 94 % - baseline.
  - Open: portal/H-frame inside an existing yard is not clean (4 of 15 towers 3 blocks low, one
    upright in the render).
- **Interiors are clipped to the mapped outline** (row-by-row against the polygon's span) and take
  their cross bands from the outline instead of the bbox, with a guard: clipping is skipped when it
  would keep < 25 % of the plan. Marienplatz 71,736 -> 51,314 furniture blocks, and the L-shaped
  Hyderabad fire station went from 50 lane markings to 830 (its bays were outside its own L).
- Renders: render_var_height.png (120 m tower), render_var_portal.png, render_var_pole.png,
  render_fire_interior.png / render_shops_interior.png (interior slices via `--plan-y`).
- Still open: 19 of 262 BUILDINGs doorless; portal-in-yard; 1D A/B still flat on synthetic relief.

## Foreign conductors through towers (found while chasing the "3 blocks low")

- A conductor of a CROSSING line ran through another line's lattice two blocks above its base: seen at
  (-260,-236) and (-92,-254) in the Dutch portal box, 19 and 25 blocks under the peak. New
  `foreignTowers` / `foreignTowerClear` (chunk-scoped, `activeChunkAll`, own way excluded) lifts a
  phase/earth wire to `peak + 2` inside a foreign mast, applied in both conductor loops.
- That was also the residual corr2 STRICT miss: lattice + bare sites now **34/34 LITERAL and 34/34
  STRICT (100 %)**, up from 32/34 STRICT.
- `power_metric.py` corrected twice while reading the frames: window = tower half-width (a portal hangs
  its phases at the uprights, 3-4 blocks off centre), and H-frame uprights merged into one tower when
  within 12 blocks at the same height. var_portal 11/14 LITERAL, var_hfrm 33/40 LITERAL; the rest is
  the detector splitting a frame across a chunk seam - hand-checked correct on (-178,305).
- Jar: 11,529,728 B, md5 46f06c93673459878a8f82d97940edcf.

## Closing note for this round (v12)

- The lateral pull (`centreShift`) and the gated `-Dterra.wire.debug=true` diagnostic are in the shipped
  build. The diagnostic is what proved the residual variant misses are NOT a lateral offset of an
  attached tower (`sdT = 0.00` for the ways that matter) but a crossing line's tower standing beside it.
- `power_metric.py` now defines STRICT as "a phase at most one block under the peak" (was
  Manhattan-nearest, which charges a two-circuit frame for its lower circuit). LITERAL is the number
  that matches the requirement and did not change meaning.
- Final: five regression sites 34/34 LITERAL (100 %), 31/34 STRICT (91 %); variant boxes 79 % / 82 % /
  100 % LITERAL; all sites 78/88 = 89 %.
- Open and diagnosed, not closed: a tower that stands several metres off its line's polyline can still
  have its phases drawn along the polyline (10 of 54 variant towers); 19 of 262 doorless buildings;
  the portal frame in a shared yard shows one upright.

## Closing the three open items (v13)

1. **Off-polyline towers — mostly closed.** `attachTowerStubs` draws a jumper from a tower's crossarm to
   the nearest conductor when nothing reaches the arm (idempotent). var_hfrm 82 % -> 95 %,
   var_portal 79 % -> 83 %, all eight sites 89 % -> **95 % LITERAL (81/85)**.
2. **Portal frame drawn in full — closed.** `placePylon` centres a frame on the TOWER's block (7 wide)
   and allows both neighbouring chunks to run it (anchor radius 5 m for frame towers), instead of the
   owning chunk silently skipping the upright in the next chunk. `render_var_portal.png` at (-216,372)
   now shows two uprights + crossbeam + conductor.
3. **Doors — NOT closed.** Anchor gate 1.6 m -> 2.6 m: 52 -> 51 doorless of 345. Measuring the door band
   from the anchor position instead of the edge midpoint was tried and measured WORSE (51 -> 52), and is
   reverted with the number in the code. The rest of the bucket is minHeight/layer volumes (18) that
   should not have a ground door, and buildings whose wall blocks fail the ground test after every gate.

Final 1D: corridor 10/10, corr1..4 24/24 -> five regression sites **34/34 LITERAL (100 %)**, STRICT
31/34; var_hfrm 35/37, var_portal 10/12, var_height 2/2.
Jar: 11,531,046 B, md5 6d92cadc1d69c72778f4f89ec0e7be19.

## Power lines cut at river banks (reported from newworld5.zip: way 716842777)

- Cause: every water column is `validCell=false` ("must not pave the riverbed") and the feature passes
  are gated on it, so a line crossing a river stopped at the banks and towers standing in the water
  were never built. Relation 1472084 is only *where* the water is; the way is not a member of it.
- Reproduced without the save: `-Dterra.testwater=true -Dterra.testwater.z=<z0>:<z1>` on the harness
  (`tools_run/WorldRun.java`, test-only) makes natural terrain generate a water band. Same Dutch data:
  131 conductor blocks across the river without water, **0 with it**, **131 after the fix**.
- Fix: `POWER LINES ACROSS WATER` pass in OsmStructureGenerator - pylons and wires get their own pass
  over water columns at the water surface, the same exemption bridges and piers already have.
- Regression unchanged: five Hyderabad sites 34/34 LITERAL, 32/34 STRICT.
- Harness note: `gen real` writes 0 blocks in this build; use the test-water flag instead of an .hgt.

## Interiors: procedural rooms (v20)

- Rooms were SEALED: the partition grid ran the full band depth, so nothing inside a room could be
  reached from the front door. Partitions now stop one cell short of the corridor = the doorway.
- Floor programming: ground floor keeps the hall (shop floor / bays / screen / racks / nave); upper
  floors become rooms with desks (racking above a warehouse). Kills "cinema seating upstairs".
- New families F_SHOP (8) and F_RESTAURANT (9). `building=retail` no longer means supermarket: Munich
  square distribution went 101/35/27 -> 99 shop / 35 office / 27 worship / 2 supermarket.
- Two traps found while doing it:
  1. Bands of an L-shaped building must come from the WIDEST cross span, not the median: the median
     put the engine bays in the empty arm and the clip deleted them (fire station lost all bays).
  2. clipToOutline must keep a rectangle whole when it can only cover <40 % of it, or a lane that
     crosses the whole building is deleted. With both: fire station 520 bay dividers + lane markings.
- Measured: Munich square 163 furnished (unchanged), interiors ONE connected space 177/182 = 97 %;
  hospital box 78/78 = 100 %. Residual: 5 Munich buildings still have a sealed pocket.
- Harness: `-Dterra.interior.debug=true` now also prints `IBAND` (bands, corridor, cross extent) and
  `IPLAN` (the rects) - that is how the sealed-room and band bugs were found.

## Interiors v28 — connectivity repair (done, measured)

`OsmInteriors.connect()` floods each storey of the finished, clipped plan (perimeter ring = exterior
wall, partitions = walls, bay dividers = 1-block kerbs) and punches 1-block doorways on the cheapest
crossing until the storey is one space. Punches live in `Plan.opens`, tested before the furniture, so
a cut through a partition really is open in the save. `INTERIOR PLANCHECK ... sealed-after=0` on all
three sites (163+22+1 buildings, 677 storeys, 586+73+44 doorways). `tools/interior_metric.py` and
`tools/interior_world_check.py` (needs `-Dterra.interior.footprints=true`) measure the same thing on
a save.

## Time jump v29 — anchor, date tags, provenance (done, measured)

- `TerraTimeManager`: anchored clock (`yearAnchorYear`/`yearAnchorDay`, persisted), `worldDayForYear`,
  `setYear`, and `initialize()` now starts at the present year. Day 0 of a new world = today.
- `TerraTimeCommand.executeTimeJump`: target year validated against MIN_YEAR/MAX_YEAR and the world
  day taken from the anchor, not from the -3000 epoch.
- `TerraWorldConfig.TIMEJUMP_FEATURE_ENABLED` defaults true (`-Dterra.time.enabled=false` to kill it).
- `DateProvenance`: start/end date aliases, provenance `tagged|aliased|estimated|guessed`,
  `GUESSED_OSM_YEAR=2000` cap, `ESTIMATE_FLOOR=1700`, `report()` under `-Dterra.time.stats=true`.
- Harness: `-Dsim.year` / `-Dsim.year2`, modes `dates` (table + coverage + anachronisms) and `jump`
  (2026→Y→2026 with owned-block clearing, compared block for block to a fresh generation).

Numbers and the open items are in `BUGFIX_4_REPORTS.md` ("Time jump + OHM (final phase) — v29").

## Jar

`dist/terraplusplus-2.0.0-alpha-slim.jar` — 11,455,022 bytes, md5 `4e5ada5fd2a5b440447be3971bd2e618`
(osm + historical + config packages updated from the working tree and verified by running the dated
test site from the jar alone).
