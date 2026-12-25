> **Replaced on 2026-12-24 by `BRIDGE_RULES.md`** for everything about bridges. Kept as history.

# OSM `Key:layer` Solved (`2026-11-28`)

Implements OpenStreetMap `layer=*` vertical ordering rules in Terra3 according to
`https://wiki.openstreetmap.org/wiki/Key:layer?uselang=en-GB`.

## What Was Wrong Before

1. **`layer < 0` alone hid above-ground buildings and buried surface railways**
   - `OsmStructureGenerator` aborted any building or building part with `s.layer < 0` while ignoring `location=underground`, so ground buildings with a stray `layer=-1` disappeared and true `location=underground` boxes (without `layer=-1`) generated on top of streets.
   - `placeRailway` buried any railway with `s.layer < 0` even without `tunnel=*` or `location=underground`.
2. **Road, footway, and cycleway tunnels painted the surface**
   - `placeRoadNearest` and `placeFootway` ignored `s.tunnel`, drawing deep road/pedestrian tunnels on top of ground terrain, blocking surface trees/doors/bridge piers, and rejecting above-ground buildings via `FootprintAlignment.sitsOnRoad` and `TerraChunkGenerator.isInsideAnyStructure`.
   - Sub-river tunnels stopped at water edges because `waterCell` disabled `validCell` before tunnels ran.
3. **Stacked tunnels collided at one fixed depth**
   - `placeTunnel` hardcoded `sy - 8` regardless of `layer=-1` vs `layer=-2..-5`, and twin/crossing bores walled off each other's interiors.
4. **`tunnel=building_passage` hit solid building walls**
   - Ways tagged `tunnel=building_passage` or `tunnel=avalanche_protector` were treated as buried tunnels or blocked by `hasBuildingAbove`, leaving archways sealed shut.
5. **Waterway culverts carved open trenches through roads**
   - `OsmWaterIndex` and `OhmWaterIndex` carved `tunnel=culvert`, `covered=*`, and `location=underground` drains as open-air surface streams.
6. **Tag & OHM bridge gaps**
   - `parseLayer` used plain `Integer.parseInt` (failing on `+1`, semicolon lists, decimals, or extreme typos like `layer=50`), `man_made=bridge` outlines did not donate `layer` to unlayered decks inside them, and `OhmStructureIndex` let `highway=*`/`railway=*` shadow `bridge=*`.

## How It Works Now

- **`OsmLayerRules.java` (single source of truth)**:
  - Clamps `layer=*` to `[-5, 5]` (default `0`), handling `+1`, lists (`-1;-2`), and decimals.
  - Enforces the OSM Wiki hierarchy: negative `layer` alone never makes a building, road, railway, park, or river underground — `location=underground` or an active buried `tunnel=*` (`yes`, `culvert`, `pipe`) is required.
  - Bridges always stay elevated (`effectiveBridgeLayer` in `[1..5]`), so `bridge=yes + layer=-1` creek bridges still span above water (`+8` blocks) while long viaducts (`layer=2`, `layer=4`) keep seamless height across tile boundaries.
  - Buried rail and road tunnels stack cleanly by `effectiveTunnelLevel` (`1..5`, 6-block vertical stride) and run before `waterCell` filtering so sub-river bores stay intact beneath riverbeds without touching the water above. Twin/crossing bores preserve open interiors instead of sealing each other with wall blocks.
  - `tunnel=building_passage` and `tunnel=avalanche_protector` stay on the ground and carve a 3-block ground-floor archway through buildings while leaving upper storeys intact.
  - `placeRoadNearest` ranks only carriageways that actually cover `(lat, lon)` via `OsmLayerRules.surfaceRoadRank`: contextual `layer` wins where valid (`steps`, `covered`, `indoor`), while bare invalid `layer` tags on side streets cannot override main roads.
  - `OsmWaterIndex` and `OhmWaterIndex` skip subsurface culverts/pipes/covered channels while keeping open rivers with bare `layer=-1` on the surface.
  - `FootprintAlignment` and `TerraChunkGenerator` skip `tunnel || underground` features when checking surface building overlaps, road centrelines, and tree placement.
  - `/terracheck here` and `/terracheck find <id>` report `TEST here LAYER` counts and per-feature `layer/tunnel/underground/passage/validLayerCtx` fields.

## Files Changed

1. `src/main/java/net/buildtheearth/terraplusplus/generator/osm/OsmLayerRules.java` (new)
2. `src/main/java/net/buildtheearth/terraplusplus/generator/osm/OsmStructureIndex.java`
3. `src/main/java/net/buildtheearth/terraplusplus/generator/historical/OhmStructureIndex.java`
4. `src/main/java/net/buildtheearth/terraplusplus/generator/water/OsmWaterIndex.java`
5. `src/main/java/net/buildtheearth/terraplusplus/generator/water/OhmWaterIndex.java`
6. `src/main/java/net/buildtheearth/terraplusplus/generator/osm/FootprintAlignment.java`
7. `src/main/java/net/buildtheearth/terraplusplus/generator/TerraChunkGenerator.java`
8. `src/main/java/net/buildtheearth/terraplusplus/generator/osm/OsmStructureGenerator.java`
9. `src/main/java/net/buildtheearth/terraplusplus/commands/TerraCheckCommand.java`

## Verification

- Full Forge Gradle build (`./gradlew build` on JDK 17.0.21): **BUILD SUCCESSFUL**, producing `build/libs/terraplusplus-2.0.0-alpha.jar` and `terraplusplus-2.0.0-alpha-slim.jar`.
- Standalone verification suite (`TestOsmLayerRules`): **56 passed, 0 failed** across `OsmLayerRules`, `OsmStructureIndex`, `OhmStructureIndex`, `OsmWaterIndex`, `OhmWaterIndex`, and `FootprintAlignment`.
