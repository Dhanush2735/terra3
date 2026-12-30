# Bridges and everything that belongs to them (since 2026-12-24)

Owner's rule: "terrain has to be generated exactly according to tags", "use layer as a priority and level as next". Code: `OsmBridgeBuilder.java`, called by `OsmStructureGenerator` for whole chunks and by `StructureTickHandler` for the live path. This replaces `BRIDGE_SYSTEM_SOLVED.md`, `BRIDGE_WATER_GENERATION_FIXED.md` and the bridge part of `OSM_LAYER_SOLVED.md`.

## Height
- 8 blocks per `layer`; without a positive `layer` 8 per `level`; without both 8. Counted from what passes below, so a bridge over a valley stays at the height of the street and does not rise on top of it.
- One smooth line per bridge, from the street at one end to the street at the other. It no longer follows the ground of every single column.
- Ways side by side with the same `layer` lie at one level, wherever the map cuts them into pieces. The same for pieces one behind the other.
- A walkway inside a building part that hangs in the air lies on its `min_height` (the high walkways of Tower Bridge).

## Ramps and stairs
- The ramp climbs inside the bridge as far as nothing passes below (1:8, at most 1:4), the rest on the streets that lead up (1:4, tracks 1:8, at most 64 m). A half slab lies in front of every step, so roads and paths need no jump.
- `highway=steps` that lead to a bridge are built with it, one stair block per step, with railings and supports. Where stairs lead up the bridge keeps its full height to the end.
- A path that meets a footbridge in its middle (platforms) climbs at 1:2.

## What belongs to a bridge without the tag
- A piece of street between two bridges: with a `layer` of its own, or too short to come down and climb again.
- A street or track with a positive `layer`, or `embankment=yes`, that leads on from a bridge: it is the ramp and falls over its whole length. `embankment=yes` is solid, the rest stands on piers.
- Platforms and squares with a positive `layer` (then `level`) beside a bridge: at its height, platforms one step higher.
- A station building with a positive `layer` that a rail viaduct runs through stands at 8 x its own `layer`. The tracks keep theirs and pass through it.
- A positive `layer` on anything that hangs on nothing changes nothing, as underground.

## Shape
- Type: `bridge:movable`, then `bridge:structure`, then `bridge`, of the way, else of the `man_made=bridge` outline around it. Without all of them the name, the material and the age; never the length alone. A viaduct of today stands on piers, an old one on arches.
- All 19 types follow the sample bridges of `BridgeGeometryTest`. Movable bridges lie closed.
- `width`, `lanes`, `surface`, `material`, `colour`, `sidewalk`, `covered`, `lit=no` are read.
- An outline is a deck of its own only when no way runs over it.
- Railings stand on the outer edge only. Rails form an unbroken line that turns and climbs with the track, on the ground as well.

## Piers and towers
- At every mapped `bridge:support` (node, way or building), towers of cable bridges at `pylon` or `tower`, else at the two supports. Without them at even distances, moved up to 8 m, or with the legs apart, to keep off streets, tracks and lower bridges. Towers move too.
- Where a building of 15 m or more stands at the place of a tower, that building is the tower.

## Buildings
- The deck and the room above it stay free, so a bridge runs through a gate tower. A building without a tagged height ends below the bridge.
- A flat building part at the height of the deck is the deck a second time and is not built.
- Parts with a `min_height` of 3 or more are built over water too.

## How it is made
- Every height depends on the map and the ground alone, never on the chunk that asks. Plans are made once. On a worker thread the class waits up to 2.5 s for a missing map tile, on the server thread never; what lacks a tile is good for one chunk only.
- `AsyncStructureManager` prepares the bridges of a chunk before it is queued.

## Checks
- `tools/BridgeCheck.java`: every type from street to street, heights, clearance, stairs, ramps, platforms, stations, supports, and that the order of the chunks changes nothing.

## Not handled
- Tags that contradict each other: at the approach of Tower Bridge the pavement has `layer=1` for 254 m and the road beside it none.
- `ramp=*`, `maxheight`, `bridge:support=lift` and pipelines on bridges are not read.
