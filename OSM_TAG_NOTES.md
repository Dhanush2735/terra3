# OSM tag reference for the generator (underground / indoor / rail)

Purpose: for each tag the generator reads, record (1) what OpenStreetMap says it means,
(2) what the generator does with it today, and (3) the gap to fix.

Sources: OpenStreetMap Wiki pages Key:layer, Key:level, Key:tunnel, Key:location, Key:indoor,
Key:building:levels:underground, Key:building:min_level, Tag:highway=steps, Tag:railway=subway
(read 2026-11-28). The `tags.ca` link is a domain-for-sale page, not a tag reference, and was ignored.
Code references are from reading `src/main/java/.../generator/osm/` (not yet runtime-verified).

Scope: this covers the ~20 tags that decide underground placement. The wiki documents tens of
thousands of tags. The rest of the generator's keys are listed at the end as "not yet researched".

---

## 1. Tags that place things underground

### layer=*
- **OSM meaning:** vertical order where two features cross. Higher = above. Negative = below ground.
  It is an ordering, not a depth in metres. It does not mean two features connect.
- **Generator today:** for tunnels/subways, `layer` is turned into a depth (`effectiveTunnelLevel`,
  `tunnelCrownDepthBlocks`). For buildings, a negative `layer` is ignored (`isUndergroundBuilding` ignores it).
- **Gap:** the same `layer=-4` gives different depths depending on the feature type. Footways use
  `level` (12 blocks down), subway tubes use `layer` (37 blocks down). Same tag, two rules.

### level=*
- **OSM meaning:** floor number. 0 = ground, -1 = basement. Also used as a range (`-2;-1`).
- **Generator today:** used for footway depth and for stair floors (`parseLevelBounds`,
  `undergroundLevelFloorOffset`). `level=-1` maps to a 12-block floor offset.
- **Gap:** `level` is used for footways but not the same way for tubes. Needs one rule for all buried ways.

### tunnel=*
- **OSM meaning:** an underground passage built for a road or similar. Values include `yes`,
  `building_passage` (passes through a building at ground level), `culvert`, `covered=yes`.
- **Generator today:** `isActiveTunnelTag` plus special handling for `avalanche_protector` and
  `building_passage`. Reasonable coverage.
- **Gap:** no check that a buried way actually links to the feature it is near. Used as "connected"
  by proximity (see endpoint matching below).

### location=*
- **OSM meaning:** where a feature is relative to ground, roofs, bridges, buildings. Documented values
  include `underground`, `underwater`, `overground`, `roof`, `bridge`, etc. (14 documented values).
- **Generator today:** only `underground` and `underwater` are treated as underground
  (`isUndergroundLocation`). Other values are not checked for placement.
- **Gap:** a clearly documented placement tag is only partly used.

### indoor=*
- **OSM meaning:** Simple Indoor Tagging flag. Used with `level`, `layer`, `building`, `location=indoor`.
- **Generator today:** `isActiveIndoorTag` decides upper indoor levels and some underground flags.
- **Gap:** `indoor=yes` with `layer<0` is treated as underground only for non-building features.

### building:levels=*
- **OSM meaning:** number of floors **above** ground.
- **Generator today:** parsed with `Math.max(1, value)` for height, so `0` becomes 1 floor. Raw value
  (`rawExplicitLevels`) is used for the underground test and is 0 when tagged 0.
- **Gap:** `building:levels=0` is a real value meaning "no above-ground floors". The height code
  clamps it to 1, so a 0-floor building is built as a 1-floor building.

### building:levels:underground=*
- **OSM meaning:** number of floors **below** ground. Documented for nodes and areas; the wiki says
  it should not be used on ways.
- **Generator today:** **not read anywhere in `src/main/java`.** No hits in the osm package.
- **Gap:** this is the direct cause of building 1158884368 (Rajiv Chowk). It says 2 floors underground,
  and the generator builds it as a full above-ground hall at Y 276-285. See `UNDERGROUND_OSM_AUDIT.md`.

### building:min_level=*
- **OSM meaning:** number of levels filling the space between ground level and the bottom of a
  building part. Used for raised or elevated bases (e.g. a building on stilts).
- **Generator today:** parsed into `minHeight` with `building:min_level * METRES_PER_FLOOR`.
- **Gap:** none found on this pass; treat as working until a test shows otherwise.

### building=* (train_station, underground, tunnel)
- **OSM meaning:** building type. `building=underground` and `building=tunnel` are documented
  underground values.
- **Generator today:** `underground` and `tunnel` subtypes are underground. `train_station` is
  treated as monumental and gets full height (`monumentalOrTallUse`). Nothing checks whether the
  station is underground.
- **Gap:** a station can be a station and be underground at the same time. Its underground tags should
  override the monumental above-ground height.

---

## 2. Tags on stairs and subway lines

### highway=steps
- **OSM meaning:** a flight of steps on a footway or path. Connects to other ways only where it shares a node.
  Related: `incline=up/down` (direction of travel), `step_count`, `conveying`, `handrail`.
- **Generator today:** stairs are promoted to subway stairs when an endpoint touches a buried tunnel.
  Endpoint matching uses shared nodes OR line distance (`endpointTouchesTunnel`).
- **Gap:** line-distance matching counts ways that do not share a node. Shared nodes are the OSM
  definition of "connected."

### railway=subway
- **OSM meaning:** city rail "always completely separated from other traffic, often underground." Usually
  paired with `tunnel=*`.
- **Generator today:** shape `SUBWAY_TUBE`, bore height 5, floor offset from `layer`.
- **Gap:** this tube's floor offset (37) is far from the footways that share its station (12). Pairing
  picks the largest offset difference, which can choose a tube that does not share a node.

---

## 3. Endpoint matching rule (generator, not OSM)
- **Current:** shared node OR line distance <= tunnel half-width + 0.65 m.
- **OSM rule:** a connection is a shared node. Proximity alone does not connect features.
- **Proposed:** require a shared node for "connected" in the stair planner. Keep proximity only as a
  fallback when no shared node exists, and log when the fallback is used.

---

## 4. Not yet researched (generator reads these; needs wiki pass)
`covered`, `incline`, `conveying`, `escalator`, `handrail` (and `handrail:left/right/center`), `entrance`,
`door`, `step_count`, `height`, `min_height`, `building:part`, `roof:*`, `bridge`, `bridge:structure`,
`tunnel:structure`, `subway`, `public_transport`, `station`, `platform`, `surface`, `width`, `lanes`,
`oneway`, `access`, `foot`, `colour`, `material`, `network`, `operator`, `disused:*`, `abandoned:*`.

## 5. Open decisions (need user answer before code changes)
1. For a building with underground tags and no above-ground floors, should the generator:
   (a) place the whole building underground, or (b) skip the above-ground hall and build only the underground parts?
2. Should one depth rule apply to all buried ways (footways, tubes, roads), using `level` where present and `layer` only as a fallback?
3. Should endpoint "connected" require a shared OSM node, with proximity only as a logged fallback?

## Data pipeline check: are tags being dropped on fetch? (2026-11-28)
- Overpass query (`OsmStructureIndex.buildQuery`) selects ways by key family (building, highway, railway, bridge, etc.).
  Tag values are not stripped there. Matched ways come back with all their tags.
- Conversion (`convertApiToOutGeom`) copies ways with `o.deepCopy()`, so every tag survives.
- Therefore `building:levels:underground` on building 1158884368 does reach the generator. Nothing reads it.
- Real fetch-side limit (secondary): a feature is only downloaded if it matches one of the listed key families.
  A feature whose only relevant tag is outside those families (e.g. `layer`/`level` alone) is never fetched.
- Conclusion: the primary cause is the generator ignoring tags it receives, not the download step.
