# Forensic World Inspection: `New World (59)`

- **Save inspected:** `New World (59)`, from `newworld59.zip` (11.1 MB download, 130 entries). Zip integrity check passed.
- **Method:** read-only. Save data read from `level.dat`, `stats/`, and region `.mca` files. No game was run and no Java build was run (Java 17 is unavailable here).
- **Compared against:** save 57 (`NEWWORLD57_PHASE_RESEARCH.md`).
- **Map data:** OpenStreetMap, re-fetched for the 25 level-0 footways in the diagnostic log plus the 3 projection anchor ways. This is a subset of the earlier 49 no-layer footpaths, not the full set.

---

## 1. Session data

| Item | Save 57 | Save 59 |
|---|---|---|
| Game mode | 1 (creative) | 1 (creative) |
| Time played | 10,326 ticks | 5,219 ticks |
| World spawn | (9358621, 200, -3103827) | (9358491, 200, -3103724) |
| Last player position | (9358519.9, 286, -3103714.1), above ground | (9358489.9, 337.1, -3103687.2), above ground, flying (`fly_one_cm` 198,848) |

The player was flying high above the station area at the end of the session.

---

## 2. Block columns (save 59)

| Point (block x, z) | Result |
|---|---|
| Station hall centre (9358528, -3103721) | Ground at Y 275–276. **No hall above ground.** Same as save 57. |
| Platform area (9358490, -3103700) | Rail at Y 241. Same as save 57. |
| Player spawn (9358522, -3103727) | Ground Y 275–276. **Stone bricks at Y 281–282** (save 57 had oak leaves here). |
| Outside hall, west (9358420, -3103650) | Black concrete at Y 277. Same as save 57. |
| Test (9358505, -3103726) | Rail/deepslate bricks at Y 241–246. Ground Y 275–276. |
| Test (9358547, -3103764) | Ground Y 275–276. |
| Test (9358440, -3103770) | Ground Y 275–276. |
| Test (9358496, -3103733) | Stair-like blocks at Y 257–267. Ground Y 275–276. |
| Test (9358501, -3103695) | Stair blocks at Y 244–245; glowstone at Y 250. Ground Y 275–276. |

### New in save 59: stone-brick layer at Y 281–282 (source found)

A stone-brick layer at Y 281–282 appears in the station area. Its source is the two `corridor` ways 1306328996 (127 blocks, Y 282–283) and 1306328983 (70 blocks, Y 281–282). These are not footways, so this is not the footpath fix. The layer floats above the ground at Y 275–276. Whether it is intended (an upper floor of the hall) needs an in-game check.

## 3a. Tunnels, subways, and steps are filled (save 59)

Attributed blocks per way (from `phase_nw59/tunnel_fill_59.py`):

| Way | Kind | Layer / level | Blocks | Y range |
|---|---|---|---|---|
| 660372896 | steps | -4 / -1 | 995 | 240..254 |
| 660097252 | steps | -4 / -1 | 886 | 241..255 |
| 660097255 | steps | -4 / -1 | 28 | 239..247 |

These stairs are the layer -4 subway stairs. Their depth now comes from `layer` (`levelBoundsForDepth` added in the layer-first change). Their block volume fills Y 240–255, which is the same height as the platform rail at Y 241. The user reports the tunnels, subways, and steps are filled with blocks.

**Likely cause:** the layer-first change (`OsmLayerRules.levelBoundsForDepth`) moved these stairs to the depth of `layer=-4`, deeper than the old `level=-1` depth. This is not yet confirmed. No save 57 counts exist to compare, because the save 57 zip was deleted.

---

## 3. Level-0 footpaths (save 59)

Checked against the 25 level-0 footways in the diagnostic log (23 are in the subset map; 2 could not be fetched):

| Result | Count |
|---|---|
| Footways with zero attributed blocks | **20** |
| Footways with blocks | 3 (80499764: 20 blocks; 80499787: 2; 1306311540: 2) |

Save 57 had 20 of 49 with zero blocks. Save 59 has 20 of 23 with zero blocks in this subset. The gap is still present.

---

## 4. Findings

1. **The footpath gap is still present** in save 59, with the same pattern as save 57.
2. **A stone-brick layer at Y 281–282** comes from two corridor ways, not footways. It is not the footpath fix.
2a. **Subway stairs are filled with blocks** (Y 240–255), likely caused by the layer-first change in this session. Needs a game check and a decision.
3. **The station hall is still not above ground.** Same as save 57.
4. **The rail platform at Y 241 is unchanged** from save 57.
5. **This save alone cannot say** which Java build made it. The game log is needed.

---

## 5. Limits

- The map covers 25 footways, not all 49 level-0 footpaths.
- Two footways from the diagnostic log (720546574, 1236278172) were not in the subset map.
- The stair rise test (`rise_test/rise_test57.py`) was not repeated for save 59. It needs the full map, which was not rebuilt.
- The floating layer may come from a different generation step. No code was checked for it.

## 6. Open items

- Check the floating layer in game: stand at (9358522, 282, -3103727) and look down.
- Check the footpath gap in game at 164675808 and 80499763.
- Find out which jar made save 59 (game log `latest.log` or the `terraplusplus` jar SHA-256).

## Files

- `/home/user/newworld59.zip` (downloaded save, kept; can be deleted).
- `/home/user/phase_nw59/` (probe, footpath check, and outputs: `nw59_probe.out`, `check_level0_59.out`, `world_check_59.out`).
- `/home/user/B/terra3/NEWWORLD59_PHASE_RESEARCH.md` (this report).
