# Save 61 research: gravel fix and caves

Source: `newworld61.zip` (tmpfiles, downloaded 2026-12-11; zip test OK; folder `New World (61)/`). Zip moved to `/tmp/saves_moved/` to keep the workspace under the size limit.
Scripts: `/home/user/phase_nw61/`.

## Tunnel test points (fix for gravel inside tunnels)
Same six points in save 60 and save 61 (`tunnel_pts_61.py`).

| Point | Save 60 | Save 61 | Reading |
|---|---|---|---|
| 660372930 | gravel Y 261–264, clay 266–268 | gravel gone; smooth quartz Y 265, clay 266–268 | Gravel inside bore removed |
| 660372928 | gravel Y 264 and 267, smooth quartz 263 and 266 | gravel Y 267 only; smooth quartz 266 | Gravel at Y 264 removed |
| 660097252 | gravel Y 261–267 | gravel Y 261–267 | No change (natural band; not confirmed as tunnel) |
| station centre, 660372896, 660372909 | gravel Y 260–266 | same | No change (natural ground layer) |

Reading: the gravel fix removed gravel inside the bore at 660372930 and 660372928. Other points show the natural ground band, which is expected.

## Caves covered by gravel
Scan of 6 region files, same sample method in both saves (`cave_gravel_61b.py`). "Cave" here means any underground air pocket. Natural caves and our tunnels both appear as air pockets, so this does not separate them.

| | Save 60 | Save 61 |
|---|---|---|
| Columns with valid chunks | 382 | 338 |
| Columns with an air pocket underground | 112 | 115 |
| Gravel floor under an air pocket | 5 | 4 |
| Gravel ceiling over an air pocket | 0 | 0 |

Reading: in this sample, gravel covering air pockets is rare, and it did not increase. The sample is small. The user's observation may come from a spot not in the sample.

## Not checked
- Stairs in save 61.
- Tunnel ways 164675824, 164683606, 164683607 by block count.
- Caves at the spot the user saw; coordinates needed.
