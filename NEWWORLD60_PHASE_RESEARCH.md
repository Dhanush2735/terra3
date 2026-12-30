# Save 60 research: station fix test (tags step 1)

Source: `newworld60.zip` (tmpfiles link, downloaded 2026-12-10; zip test OK; 134 entries; folder `New World (60)/`).
Last played (save clock, IST): 2026-12-10 12:29. The zip has no log file, so the build that made it is NOT confirmed.
Scripts: `/home/user/phase_nw60/` (copies of the save 59 scripts with the save number changed).

## What this save was meant to test
Step 1 of the tag work: a building with `building:levels=0` and `building:levels:underground>=1` is treated as fully underground.
Target: station building 1158884368 (point 28.632893, 77.219703 = world x 9358528, z -3103721).

## Results

| Check | Save 59 | Save 60 | Meaning |
|---|---|---|---|
| Station column at the point, Y 275–282 | stone bricks, smooth stone, stone bricks at Y 281–282 (station building above ground) | dirt and grass only; no station blocks | Above-ground station blocks are gone at the point |
| Station-like blocks underground at the point | none seen | none seen | The hall is not visibly built underground at the point |
| Area scan, 169 columns, ±36 blocks, Y 230–290 | stone bricks 582, smooth stone 206, deepslate bricks 166, smooth quartz 85, rail 17 | stone bricks 60, smooth stone 58, deepslate bricks 53, smooth quartz 101, rail 17 | Fewer station-like blocks; rail and smooth quartz remain |
| No-layer level-0 footways with zero blocks | 20 of 23 | 20 of 23 | Footpath gap NOT fixed (expected; footpath fix is later in the plan) |
| Tunnel ways 164675824 / 164683606 / 164683607 | 525 / 553 / 539 blocks, Y 257–278/279/262 | identical | Gravel/stone fill NOT fixed |
| Save 60 total features in attribution parser | — | `parse_tpoa` returns 0 features for both saves | Attribution check not usable on these zips; region columns used instead |

## Plain reading
- The change did what it was meant to do in one way: the above-ground station blocks at the point are gone.
- It did not show the station built underground at the point. Either the underground placement path places it deeper than the scanned band, or it does not place it. The scan does not settle this.
- Footpaths and the tunnel fill are unchanged.

## Open
- Confirm which build made save 60 (no build marker in the zip).
- Check the underground station placement: depth of any station blocks under the hall footprint (scan Y 1–230), and the log lines from the build.
- The attribution parser (`parse_tpoa`) returns nothing for these zips; needs a separate look before it can be used for checks.
- The earlier point probe (`layer_check/point_probe.py`) needs the full Rajiv OSM file, which was deleted during cleanup; only the 28-way subset remains in /tmp.
- Save 59 tunnel fill cause still unknown.

## Addendum: the stone / gravel / clay / dirt bands (user observation)
User observed: stone exact at Y=260, gravel exact at Y=261–266.

Checked on save 60 region data (`phase_nw60/bands_60.py`, `bands_vs_surface_60.py`, `bands_world_60.py`):
- At the station point my column readout shows stone up to Y 259 and gravel from Y 260 (one block difference from the user's reading; check with F3 at that exact spot).
- Across 169 columns around the station (±36 blocks), gravel starts at Y 258–265 (most common 260); clay starts at Y 265–269 (most common 267); stone ends at Y 271–274 (most common 273). The band is not perfectly flat.
- The band does not follow the surface height. Columns with surface at Y 277–287 mostly start gravel near Y 260.
- Across 48 random columns over all 9 loaded region files, all 48 have gravel in Y 230–290 (start Y 259–271). So the band is present across the save, not only at the station.

Reading: the gravel/clay/stone/dirt bands look like the ground layers of this save, present everywhere near Y 255–278. The tunnel ways 164675824, 164683606, 164683607 sit inside this band, which fits the "fill" finding: built blocks are present in the column, but the air for the tunnel is not carved, so the ground layers occupy the tunnel space. This is an inference; not yet tested by a change.
Next test: check whether the air volume inside a tunnel way is carved in the generator (search the carve/ground-fill order), and confirm the band in game at one spot with F3.

## Addendum 2: exact blocks and the code path (checked)
Exact blocks at 9358528, -3103721 in the save 60 region file (`phase_nw60/exact_y_60.py`):
- Y 256–259: stone; Y 260–266: gravel; Y 267: clay.
- The user saw stone at 260 and gravel 261–266 in game. One-block difference. Not yet resolved; the save file and the game may differ, or the F3 reading may be one block off.

Order of writing (code reading, `TerraChunkGenerator.java`, `TunnelGeometry.java`):
1. Terrain column pass (`pLand`, line ~7277) calls `fillRegionalRock`. For land with the "unconsolidated GLiM class" (`UndergroundGeology` source 1), it writes a loose layer from `sy-7-thickness` to `sy-8`: gravel where y <= sy-11, clay above. Thickness is 6 to 12 blocks, set by a sine formula.
   - Check: at this point sy = 277. Layer runs 270-thickness to 269. Gravel to 266, clay 267–269 fits thickness 10. This matches the save.
2. Structures are placed later, in `runStructures` (`refreshStructuresForChunk`), so tunnel blocks come after the terrain.
3. Tunnel carving (`TunnelGeometry.carveAirInternal`) sets air, but skips a block when the block directly above it is GRAVEL or RAIL ("never undercut supporting gravel ballast"). The rule applies to all tunnels, not only rail. A gravel run is therefore left in place, except where the block above is not gravel.

Candidate cause of the gravel/stone fill in the tunnel ways (164675824, 164683606, 164683607): step 3 leaves the terrain's gravel in the tunnel space. Not yet confirmed by a test change.
Next test: change nothing yet; check the carve order (upward loop) against a column in save 60, and check whether the skip rule explains which Y values keep gravel.
