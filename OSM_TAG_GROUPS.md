# OSM tag groups for generator placement

Goal: group tags by meaning, so each group drives one placement decision.
Scope: the 69 real OSM keys the generator reads (`src/main/java/.../generator/osm/`). The 38 `minecraft:*` and
`namespace:*` entries are block names, not OSM tags, and are excluded. Keys found by a regex over string literals
may include a few non-tag words; this list is a working set, not a verified complete inventory.
Sources: OSM wiki pages listed in `OSM_TAG_NOTES.md`. Code references are from source reading, not runtime tests.

---

## G1. Vertical position: "where is it relative to ground?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| location | underground / underwater / overground / roof / bridge... | OsmStructureIndex (only underground/underwater checked) |
| indoor | Simple Indoor Tagging flag | OsmStructureIndex |
| tunnel | underground passage (yes, building_passage, culvert, covered...) | OsmLayerRules, OsmStructureIndex |
| covered | roofed over | OsmStructureIndex |
| bridge, bridge:structure | elevated crossing | OsmLayerRules, OsmStructureGenerator |
| tunnel:structure | tunnel shape hint (box, tube, arch...) | OsmLayerRules |

**Rule for G1:** these tags only give a *class* (surface / elevated / underground / passage). They do not give depth.

## G2. Floor depth: "how many floors down?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| layer | vertical order at a crossing; negative = below ground | OsmStructureIndex, OsmLayerRules (tubes use it as depth) |
| level | floor number; 0 ground, -1 basement; ranges like -2;-1 | OsmStructureIndex, OsmLayerRules (footways use it as depth) |
| building:levels:underground | floors below ground (for buildings) | **not read anywhere** |

**Rule for G2:** one function converts floors-down to blocks: `BASE_DEPTH + (floors-1) * LEVEL_STRIDE`.
Source of floors: `building:levels:underground` for buildings, `level` for other features, `layer` only when
`level` is absent. Today tubes and footways use different sources for the same tag, which is the 12-vs-37
block gap.

## G3. Above-ground volume: "how tall is the part above ground?"
| Key | Meaning (OSM) | Used today in |
|---|---|---|
| building:levels | floors above ground; 0 = none | OsmStructureIndex (clamped to >=1, so 0 becomes 1) |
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
| UNDERGROUND_ONLY | (location=underground) OR (building=underground|tunnel) OR (building:levels:underground>0 AND building:levels=0) OR (purely negative level) | no above-ground hall; underground volume only, at G2 depth |
| SURFACE_WITH_UNDERGROUND | building:levels>=1 AND building:levels:underground>0 | above-ground hall plus underground volume |
| BUILDING_PASSAGE | tunnel=building_passage | ground-level archway through the building |

**Precedence:** UNDERGROUND_ONLY is checked before any "monumental" height rule. `train_station` is currently in the
monumental list, which forces full height. That list must not override this class.

Building 1158884368 (Rajiv Chowk): `building:levels=0`, `building:levels:underground=2`, `layer=-2` → **UNDERGROUND_ONLY**,
2 floors deep. Today it is built as SURFACE, 9 blocks tall at Y 276-285.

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

## Keys in OSM the generator does not read yet (gap list, not researched in depth)
`building:levels:underground` (critical, see G4), `step_count`, `ramp`, `access`, `foot`, `disused:*`, `abandoned:*`,
`construction`, `razed`, `operator`, `network`.

## Decisions still needed
1. Station default: proposed UNDERGROUND_ONLY when `building:levels=0` and `building:levels:underground>0`, matching OSM's meaning. Confirm?
2. Depth source: proposed `level` first, `layer` only when `level` is absent, for every buried feature type. Confirm?
3. Connectivity: proposed shared node only, with proximity as a logged fallback. Confirm?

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
