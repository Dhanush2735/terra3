# New World (89) — read-only underground save inspection

## Handling

Inspected `/home/user/newworld89.zip` without editing the archive or any save data. The report checks the actual saved block palettes and the version-3 OSM attribution ledger. The save reflects a build with the level-0 flight/portal behavior: unlike NW88, it now contains stair blocks for way 164675824 and reaches the surface. This is still a saved-block inspection, not a complete in-game walk test.

## Way 164675824 — surface to underground stairs

Tags: `highway=steps`, `tunnel=yes`, `incline=up`, `level=0;-1`, `layer=-1`, `step_count=40`, `ramp=no`.

- 332 attributed placements span X=9358582–9358606, Y=266–279, Z=-3103845–-3103832.
- Actual palette counts at those placements: 200 stone bricks, 83 smooth-stone blocks, 35 stone-brick stairs, 8 light blocks, and 6 sea lanterns.
- The 35 stair states are bottom-half, straight, facing west; their Y values rise from 267 to 279 toward the surface. A sampled surface endpoint has smooth stone at Y=279 and air above it. This is evidence that the saved generation now builds the surface-to-underground flight rather than leaving it as a flat buried tunnel.
- One saved stair position, `(9358592, 274, -3103838)`, has a full stone-brick block two blocks above it at Y=276. That block is attributed to the same way. The natural ground surface there is grass at Y=278. This leaves too little clear headroom at that tread, so the tunnel-clearance rule is not yet satisfied everywhere on this way.
- At the other 34 tread positions, the two blocks above are air or non-colliding light blocks. The one stone-brick obstruction is the concrete failure to fix next.

The current source now raises the minimum roof for a planned stair flight and checks headroom relative to the tread itself (not just its support floor). The final repair pass clears the tunnel core again after later placement. The source compiles, JarJar packaging succeeds, and the underground policy suite passes after this correction. This newest source fix is not present in the supplied NW89 save and has not yet been checked in another fresh world.

## Ways 164683607 and 582355770 — shared-node height mismatch

These two buried footways do share OSM node `5569761522`. Both records have the same tags: `highway=footway`, `tunnel=yes`, `level=-1`, `layer=-2`. At shared voxel columns around X=9358615–9358616, Z=-3103829 to -3103828, the terrain surface is Y=278, but their saved floors differ:

- Way `582355770`: gray-concrete floor at Y=258 and stone-brick roof at Y=262 (band 2 relative to the local surface).
- Way `164683607`: gray-concrete floor at Y=266 and stone-brick roof at Y=270 (band 1).

That is an 8-block floor-height mismatch at the shared node, so the two passages do not meet. The source cause was that direct shared-node floor evidence accepted indoor/corridor/steps peers but ignored ordinary buried `footway`/`cycleway` peers. That left `layer=-2` in control on way 582355770 even though the shared path explicitly says `level=-1`.

Current source fix: when two buried pedestrian ways share the same OSM node, a peer's explicit negative `level=*` can now resolve the junction depth against `layer=*`. Conflicting level evidence still prevents an override. The targeted policy check reproduces this exact case: old fallback gives band 2 / Y=258; shared `level=-1` evidence selects band 1 / Y=266. The broader standalone suite passes, and Forge compile/JarJar packaging succeed. This fix was made after NW89; the archive still contains the mismatch and remains unchanged. The corrected meet has not yet been checked in a newly generated world.

## Way 660372896 — same-level underground steps

This save has 146 attributed placements, including 24 stone-brick stair states at Y=263. Those treads form one orthogonally connected X/Z set, and all 24 have air at Y=264 and Y=265. This remains positive evidence for the separate same-level steps case.

## Verification boundary

The actual block palettes confirm stairs and a surface landing for way 164675824, but also reveal one headroom obstruction. They do not prove every tread/approach is traversable, nor do they test all portals, routes, crossings, chunk boundaries, or async placement order. Do not ask the user to test until the latest roof-clearance fix is verified from a new build in a fresh world. The supplied save is untouched.

## Later source-policy update: layer before level

After this archive was inspected, the user directed that route depth use `layer=*` first and `level=*` only as fallback. Under the current policy, both ways `164683607` and `582355770` should therefore select band 2 from their shared `layer=-2`, rather than letting `level=-1` move one way to band 1. This is a source-policy change only; this old save has not changed, and the layer-first result still needs verification in a newly generated world.
