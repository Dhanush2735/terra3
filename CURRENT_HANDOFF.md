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
