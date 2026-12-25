# OSM tag groups for generator placement

> **2026-12-22:** the owner asked for the old Terra3 underground code back, and it is back. Where this file names `UndergroundPlan` (basement bands, `min_level`/`max_level`, decimal depths), it describes the newer code that was taken out. See `CURRENT_HANDOFF.md`.

Goal: group tags by meaning, so each group drives one placement decision.
Scope: the 69 real OSM keys the generator reads (`src/main/java/.../generator/osm/`). The 38 `minecraft:*` and
`namespace:*` entries are block names, not OSM tags, and are excluded. Keys found by a regex over string literals
may include a few non-tag words; this list is a working set, not a verified complete inventory.
Sources: OSM wiki pages listed in `OSM_TAG_NOTES.md`. Code references are from source reading, not runtime tests.

**Editing contract:** Tags are player-editable inputs, not immutable OSM facts. Generation must honor tags players add or change, apply edits independently per key, retain unedited keys, and avoid letting unrelated stale source values block an edit. Recheck this through Studio edit, clone/copy, cache-refresh and regeneration paths.

---

## G1. Vertical position: "where is it relative to ground?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| location | underground / underwater / overground / roof / bridge... | OsmStructureIndex (only underground/underwater checked) |
| indoor | Simple Indoor Tagging flag | OsmStructureIndex |
| tunnel | underground passage (yes, building_passage, culvert, covered...) | OsmLayerRules, OsmStructureIndex |
| covered | roofed over | OsmStructureIndex |
| bridge, bridge:structure | elevated crossing | OsmLayerRules, OsmStructureGenerator |
| tunnel:structure | tunnel shape hint (box, tube, arch...) | OsmLayerRules; buried route renderer varies arched crown clearance for arched/tube profiles |

**Rule for G1:** these tags only give a *class* (surface / elevated / underground / passage). They do not give depth.

## G2. Floor depth: "how many floors down?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| layer | vertical order at a crossing; negative = below ground | OsmStructureIndex, OsmLayerRules, UndergroundPlan (underground decimals/lists round away from zero) |
| level | floor number; 0 ground, -1 basement; ranges like -2;-1 | OsmStructureIndex, OsmLayerRules, UndergroundPlan |
| min_level, max_level | lower/upper building-floor bounds when `level=*` is absent | UndergroundPlan fallback for building/part features; `max_level` is required |
| building:levels:underground | basement-storey count | UndergroundPlan recognizes mixed basements; explicit negative `level=*` or `min_level`/`max_level` values define bands. Without explicit floor IDs, it now synthesizes one depth band per storey (capped at 16), starting at negative `layer=*` or band 1. |

**Rule for G2:** explicit negative `level=*` values are floor IDs; `layer=*` is the independent stacking fallback. For buildings, mixed above/below-ground classification uses `building:levels:underground`, while mapped negative `level=*` values determine basement bands. A count without explicit floor IDs synthesizes one depth band per basement storey, starting at negative `layer=*` when supplied or band 1 otherwise (maximum 16 shells for safety).

## G3. Above-ground volume: "how tall is the part above ground?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| building:levels | floors above ground; 0 = none | OsmStructureIndex preserves zero; explicit zero skips above-ground shell placement except `building=roof` |
| height | total height | MicrosoftIndex, OsmStructureIndex, OvertureOsmIndex |
| building:min_level | levels between ground and the bottom of a raised part | OsmStructureIndex |
| min_height, building:min_height | bottom height of a part | OsmStructureIndex, OvertureOsmIndex |
| roof:shape, roof:height, roof:direction, roof:material, roof:colour | roof form | OsmStructureGenerator |

**Rule for G3:** `building:levels=0` means no above-ground floors. Do not clamp it to 1. If G1 says underground and
G3 says zero above-ground floors, there is no above-ground volume.

## G4. Underground building classes (decision group, combines G1 + G2 + G3)
| Class | Signals | Generator result |
|---|---|---|
| SURFACE | no underground signals, levels >= 1 | normal above-ground building |
| UNDERGROUND_ONLY | (location=underground/underwater) OR (building/building:part=underground/tunnel) OR (building:levels:underground>0 AND building:levels=0) OR (purely negative level span) | no above-ground hall; underground volume only, at G2 depth |
| SURFACE_WITH_UNDERGROUND | building:levels>=1 with `building:levels:underground>0` or negative `level=*` values | above-ground hall plus mapped underground band(s) |
| BUILDING_PASSAGE | tunnel=building_passage | ground-level archway through the building |

**Precedence:** UNDERGROUND_ONLY is checked before any "monumental" height rule. `train_station` is currently in the
monumental list, which forces full height. That list must not override this class.

Building 1158884368 (Rajiv Chowk): `building:levels=0`, `building:levels:underground=2`, `layer=-2` → **UNDERGROUND_ONLY**. A previous saved-world inspection found a surface shell at Y 276-285; the source now routes this tag combination underground, but fresh-world placement still needs verification.

## G5. Passage and stair connectivity: "does this way connect to that one?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| highway=steps | flight of steps | OsmStructureIndex, OsmStructureGenerator |
| incline | up / down direction of travel | OsmStructureIndex |
| conveying | moving walkway direction | OsmStructureIndex |
| escalator | escalator | OsmStructureIndex |
| handrail, handrail:left/right/center | handrail presence | OsmStructureGenerator, OsmStructureIndex |
| width, lanes | size of passage | OsmStructureIndex |
| shared node | the OSM definition of connected | used for stair matching, but proximity is also accepted |

**Rule for G5:** two ways are connected only if they share an OSM node. Proximity (line distance) can be a logged
fallback, never the rule. This removes the 25-block mis-link to the Yellow Line tube at 2.08 m.

## G6. Rail: "is this a railway, and what kind?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| railway | rail, subway, light_rail, platform, station, tram, monorail... | OsmStructureIndex, OsmLayerRules |
| subway | subway flag (`subway=yes`) | OsmLayerRules |
| public_transport | station / stop class | OsmStructureIndex |
| name (on rail) | line name | used for labelling only |

**Rule for G6:** rail type decides shape (SUBWAY_TUBE vs RAIL_HORSESHOE). Depth comes from G2 (one rule), not from
a rail-specific `layer` rule.

## G7. Surface identity (what the feature is; no placement effect)
amenity, shop, tourism, historic, man_made, aeroway, natural, landuse, leisure, golf, barrier, power, waterway,
wetland, religion, type, artwork_type, memorial, generator:source, tower:type, area, cutting, embankment, door,
entrance, end_date, start_date, name, building (value: train_station, church, etc.)

**Rule for G7:** used for classification and labels only. Do not let G7 values override G1–G4.

## G8. Rendering only (no placement effect)
building:material, building:colour, building:color, colour, material, roof:colour, surface

**Rule for G8:** colour and material only pick block palettes.

---

## Precedence (single pipeline the generator should follow)
1. Classify vertical position (G1) and floor depth source (G2).
2. Compute above-ground volume (G3). Zero above-ground floors means none.
3. Set building class (G4). UNDERGROUND_ONLY wins over monumental heights.
4. Connect passages by shared node only (G5). Proximity is a logged fallback.
5. Apply rail shape (G6), identity (G7), and palette (G8).

## Remaining OSM tag audit candidates
`step_count`, `ramp`, `access`, `foot`, `disused:*`, `abandoned:*`, `construction`, `razed`, `operator`, and `network` still need a deliberate decision about whether they affect underground geometry or only lifecycle/access metadata. They must not be added to placement heuristics without evidence.

## Applied placement decisions (verify end-to-end before release)
- `building:levels=0` with underground-level evidence is underground-only; do not generate an above-ground hall.
- For buildings/parts, explicit `level=*` is used first; otherwise `max_level` with optional `min_level` supplies the mapped floor span. Independent tunnel stacking still uses negative `layer=*`; indoor/associated floor tags can select the local level instead.
- Basement counts synthesize one depth band per storey when explicit negative floor IDs are absent (maximum 16 bands); an explicit negative `layer=*` selects the starting band. Explicit `level=*` / `min_level` / `max_level` bands take precedence.
- Preserve other tags and source data; proximity never substitutes silently for an OSM connection.

## Rules from the OSM "Tags" wiki page (read 2026-11-28)
- A tag is key=value. Each element holds one value per key. A key missing from an element may have a default or
  inherit from a parent (e.g. a building part inheriting from its building). The generator does not model inheritance
  for most keys; it reads only the element's own tags.
- Keys can carry namespaces, e.g. `building:levels:underground` is namespace `building:levels`, sub-key `underground`.
  `OsmStructureIndex.getTag` does an exact lookup (`tags.has(key)`), so namespaced keys like `handrail:left`,
  `disused:highway`, `building:levels:underground` are only found if named exactly. Any prefix rule must be explicit.
- Values can be semicolon lists (`level=-2;-1`). The generator's level parser already splits these.
- Some keys are "discardable" metadata that editors may remove; they must not drive placement.
- The page points to these pages that matter for this bug and were not yet read in depth:
  Homonymous keys (same key, different meaning), Counterintuitive keys and values, Synonymous tags, Deprecated tags.
  `layer` and `level` are the likely homonym cases.
