# Save 62 research: shared-depth footpath change (option B)

Source: `newworld62.zip` (tmpfiles, downloaded 2026-12-11; zip test OK; folder `New World (62)/`).
Spawn: (9358501, 200, -3103713). Same station area as save 60 (spawn 9358527, -3103722).
Regions: 16 files (18276–18279 × -6061..-6064), extracted to `/tmp/nw62/reg/` (may be cleared).
The zip does not include the game log, so the `SHARED FOOT DEPTH` line is not in this save.

## Stair columns, save 60 vs save 62 (same x/z; Y values from the probe)

### 660372930 (stairs, layer -4, level -1 in OSM; depth 4 → 1 under option B)
| Save 60 | Save 62 | Shift |
|---|---|---|
| stone_bricks Y244 | stone_bricks Y268 | +24 |
| smooth_quartz_stairs Y245 | smooth_quartz_stairs Y269 | +24 |
| glowstone Y250 | glowstone Y274 | +24 |
| stone_bricks Y259 | — | — |
| polished_andesite_stairs Y260 | — | — |

Reading: the stair block pattern moved up by exactly 24 blocks (3 levels × 8-block stride). This matches the change from depth 4 to depth 1. Strong evidence that save 62 was built with the shared-depth change.

### 660372928 (steps, depth 4 → 1)
- Save 60: stone_bricks Y257, smooth_stone Y258, smooth_quartz Y263/266, gravel Y264/267.
- Save 62: gravel Y261–267, clay Y268–270. No stair pattern.
- Reading: unclear. The save 60 pattern may belong to another structure. Not confirmed.

### 660097252 (steps, depth 4 → 1)
- Save 60 and save 62 identical: deepslate_bricks Y241, rail Y243, stone/gravel layers.
- Reading: the column appears to be the subway tube, not the stair. Not confirmed.

### 660372896 (steps, depth 4 → 1) and 660372909 (steps, depth 4 → 1)
- Save 60 and save 62 identical (gravel/clay/stone natural band). No tunnel in the column.
- Reading: sample columns do not hit the stair. Not confirmed.

### Station centre (9358528, -3103721)
- Identical in both saves (natural band).

## Junction 5569761521 (the join you asked about)
- Not checked. The lat/lon to x/z fit from the five test points has about 20-block error, too loose to find the junction block.
- Next step: a projection matched to Terra++ config, then probe the junction columns and check the footpath floors.

## Summary
- Save 62 contains the depth change for at least one stair (660372930), shown by the exact +24 shift.
- Junction join: not verified in this save.
- Other stair columns: unclear or unchanged; the sample points may not be on the stairs.
