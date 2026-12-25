# Placement tags: status and rules (25-tag set)

Scope: the 25 tags the user chose that decide where generated blocks go (underground, level, elevated, indoor).
Usage counts: Taginfo, all keys (`/home/user/taginfo/keys_all.csv.gz`, read 2026-12-04).
Code status: checked against `OsmStructureIndex.java` and `OsmLayerRules.java` on 2026-12-04.

Defaults used (user answered "no" to rule-design confirmation, so these defaults apply):
- `location` underground/underwater wins over other tags.
- `layer` and `level`: a negative `layer` decides the depth of every buried way. `level` counts only without one (owner, 2026-12-23: "layer>level").
- Level tags alone do not change a building's underground state, except the fully-underground rule below.

| # | Tag | Taginfo uses | Code status | Rule |
|---|---|---|---|---|
| 1 | `location` | 4.4M | read | `underground` / `underwater` override other tags |
| 2 | `layer` | 16.5M | read | first depth source for all buried features (user rule); a positive value keeps paths and platforms above ground, and gives bridges, their approach streets, platforms and the stations on viaducts 8 blocks each (`BRIDGE_RULES.md`) |
| 3 | `level` | 2.5M | read | depth of buried ways without a negative `layer`; half floors count. Height of a bridge without a positive `layer` |
| 4 | `indoor` | 1.1M | read | indoor room/area: no surface placement |
| 5 | `covered` | 2.5M | read | roofed passage; no depth change |
| 6 | `tunnel` | 6.1M | read | `culvert` and `building_passage` = surface passage; other active values = buried |
| 7 | `tunnel:structure` | - | read | shape hint for tunnels (box, cut_and_cover, etc.) |
| 8 | `bridge` | 7.4M | read | elevated surface, see `BRIDGE_RULES.md` |
| 9 | `bridge:structure` | - | read | type of the bridge; with `bridge:movable` and `bridge:support` (read since 2026-12-24) |
| 10 | `cutting` | 0.09M | read | relief only; no depth change |
| 11 | `embankment` | 0.3M | read | a street or track that leads on from a bridge is its ramp; else no change |
| 12 | `incline` | 1.8M | read | relief only; no depth change |
| 13 | `building:levels` | 44.4M | read | above-ground floors only (OSM wiki) |
| 14 | `building:levels:underground` | 0.9M | **read (added 2026-12-04)** | with `building:levels=0` and value >= 1, the building is fully underground (station hall, way/relation 1158884368) |
| 15 | `building:part` | 5.0M | read | building part; same rules as `building` |
| 16 | `height` | 28.5M | read | vertical extent only |
| 17 | `min_height` | 0.3M | read | vertical extent only |
| 18 | `highway` | 3rd most used key | read | road/footway type; underground rule via tunnel/location/level |
| 19 | `railway` | 58th | read | rail type; subway via `subway` and `layer` |
| 20 | `subway` | 0.08M | read | marks subway elements |
| 21 | `entrance` | 5.6M | read | stair or entrance marker |
| 22 | `door` | 0.5M | read | stair or entrance marker |
| 23 | `handrail` | 0.75M | read | stair feature |
| 24 | `conveying` | 0.04M | read | escalator/moving-walk feature |
| 25 | `escalator` | 0.0001M | read | escalator feature |

Not in the set (kept unused for placement): `level:ref` (label only), `roof:levels` (roof only), `addr:floor` (labels only).

## Implemented so far
- **Layer first (earlier decision):** `OsmLayerRules.levelBoundsForDepth(layer, level)` returns no level bounds when `layer <= -1`. In code, and since 2026-12-23 used for every buried way.
- **Station hall by tags (2026-12-04, step 1):** added `OsmLayerRules.isFullyUndergroundByLevelTags(levelsRaw, undergroundLevelsRaw)`; `OsmStructureIndex.java` reads `building:levels:underground` and ORs the result into `parsed.underground` for buildings. Underground buildings use the existing underground placement path (`placeUnifiedTunnel`). Backup of the three files before this edit: `/home/user/B/terra3/backup_tags_step1/`.
  - Not yet tested in game. Compile check: Java 11 cannot parse existing `case ... ->` code (32 errors in the untouched file as well), so this is not a real build check.
  - This covers the footpath point 28.632893, 77.219703 only if the station is building `1158884368` with `building:levels=0` and `building:levels:underground=2` in the download. The four footpaths outside the hall are not covered.

## Stairs (in code since 2026-12-23)
- Each end takes the floor of the path it shares a map node with, so the depth of a stair follows the tags of the paths it joins.
- An end that joins nothing uses the stair's own tags: `layer` first, then the `level` range.
- `step_count` is not used.

### Earlier draft (2026-12-04), not used
Source: way 164675824 (tags `layer=-1`, `level=0;-1`, `incline=up`, `step_count=40`) and its connected ways (API check).
- A stair with a `level` range takes its floors from that range: start floor = lower end, end floor = upper end, along the way direction when `incline=up`. Depth = deepest floor in the range.
- `layer` only decides the depth when no `level` range is present.
- `step_count=*` sets the rise when present; the current fallback guess is used when it is not.
- Dry run on the Delhi map (`/home/user/steps_check/stair_level_dry_run.py`): 73 stairs, 35 with a `level` tag, 20 would change depth. 15 of the 20 go from layer -4 to level -1. This needs a decision (see below).
- Not in code. No Java edit made.

## Open items
- Check that the tags above are downloaded (Overpass key selection). Secondary gap from earlier notes.
- Remove the `[level0-diag]` diagnostic only after user approval.
