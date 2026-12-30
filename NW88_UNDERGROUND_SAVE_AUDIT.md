# New World (88) — read-only underground save inspection

## Scope and integrity

Inspected `/home/user/newworld88.zip` read-only; no save blocks or files were changed. The archive contains six version-3 `terra_osm_attribution` region ledgers and the corresponding Anvil regions. This is inspection of saved output, not a fresh generation run. The save does not include a matching JAR/build identifier, so it cannot by itself establish which exact source revision produced it. The runtime log separately reports `NW36-R3` for the New World (88) session.

## Rajiv Chowk `highway=steps` way 660372896

The save contains 147 attributed placements for OSM way 660372896, tagged `highway=steps`, `incline=up`, `layer=-4`, `level=-1`.

Reading the actual saved block palettes at those attributed positions found:

- 24 stone-brick stair blocks (`half=bottom`, `shape=straight`, `facing=north`), all at Y=263.
- 118 full stone-brick blocks, 4 sea lanterns, and 1 light block among the other attributed positions (Y=263–267).
- The 24 stair-block X/Z positions form one orthogonally connected component, spanning X=9358542–9358549 and Z=-3103767–-3103760.
- At each of the 24 stair positions, the two blocks above it (Y=264 and Y=265) are air in the saved chunk palettes.

This archive therefore differs from the earlier NW87 audit: actual stair-state blocks are now present, and every saved tread position inspected has two blocks of headroom. The connected tread positions are positive evidence for the tested steps case. The remaining full blocks cannot all be classified as passage obstructions from attribution alone; some may be the tunnel casing. This targeted check does not prove an uninterrupted walkable route beyond the tread patch, all approach/portal geometry, other routes, junction/crossing behavior, every chunk boundary, live placement ordering, or the latest workspace source/JAR.

## Surface-to-underground steps: way 164675824

The save has 460 attributed placements for way 164675824. Its tags are `highway=steps`, `tunnel=yes`, `incline=up`, `level=0;-1`, `layer=-1`, `step_count=40`, and `ramp=no`. Actual saved blocks at those placements are 355 stone bricks, 76 smooth-stone blocks, 18 light blocks, and 11 sea lanterns; **no stair block states** were present. The placements occupy Y=266–270. At four sampled positions across the way, the terrain surface is Y=278. So this saved build rendered a buried passage several blocks below the surface, not stairs reaching the surface; the palette does not by itself tell whether its internal corridor is walkable at every point.

This exposed a source gap: the earlier flight parser rejected `level=0;-1`, and its placement pass had no surface portal case. The current source now accepts level 0 as a real surface landing when an incline direction is given, plans the flight from underground to the surface (or the reverse), and opens the route core through the ground where the roof meets the surface. Both the generation pass and final repair use the same portal rule. The new policy checks pass and the full Forge compile/JarJar build succeed. The supplied save is unchanged and still shows the old output; the new portal geometry has not yet been validated in a fresh game world.

## Other log observations

The companion runtime log shows successful terrain initialization and structure placement, followed by normal shutdown. It does not provide a tunnel traversal result. It also logs missing FlatBuffers classes during VIDA fetches; this remains a packaging/runtime issue to resolve rather than dismiss based on a later successful fetch.

## Verification boundary

This is stronger evidence than tag-policy checks because it inspects the saved block palettes. It is still not a full game walk test or a fresh-world test from a verified build. Do not ask the user to perform testing until implementation and verification work is complete.
