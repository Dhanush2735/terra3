# Forensic World Inspection: `New World (56)` (Rajiv Chowk phase)

- **Save inspected:** `New World (56)`, from `newworld56.zip` (12.4 MB download, 126 entries, 21 MB uncompressed). Zip integrity check passed.
- **Source of the save:** user-supplied tmpfiles link. Not verified beyond the zip check.
- **Method:** read-only. Save data parsed from `level.dat`, `stats/`, and region `.mca` files with `terra_world_reader.py`. No game was run, and no Java build was run (Java 17 is unavailable here).
- **Compared against:** save 55's copies of region `r.18278.-6062` and `r.18278.-6063` (in `rajiv_three_way_regions/`). The `newworld55.zip` archive itself was deleted earlier.

---

## 1. Session data (from `level.dat` and `stats`)

| Item | Value |
|---|---|
| Game mode | 1 (creative) |
| Time played | 8,188 ticks (about 6.8 minutes) |
| Total world time | 8,574 ticks |
| World spawn | (9358522, 200, -3103727), at Rajiv Chowk station |
| Last player position | (9358481.6, 266.0, -3103733.3), facing -54° |
| Flying | off (mayfly on) |

The player stood on `polished_diorite` at Y 265, with air at Y 266–268 and stone at Y 270. That is an empty underground space. It is not a block-inside-ground problem.

---

## 2. Block columns at four sample points

Each entry lists the solid runs in the column, top of the world downwards. Runs at Y ≥ 200, plus any run at least 4 blocks tall, are shown.

| Point (block x, z) | Save 55 (old) | Save 56 (new) |
|---|---|---|
| Station hall centre (9358528, -3103721) | Stone bricks at Y 276–278 and 284–285. Hall above ground. | Ground at Y 277 (grass). **No hall above ground.** |
| Platform area (9358490, -3103700) | Rail at Y 241. Smooth stone at 244 and 264. Smooth quartz at 269. Stone bricks at 275–278 and 284–285. | Rail at Y 241. Smooth stone at 244 and 264. Smooth quartz at 269. **Stone bricks above ground gone.** |
| Player spawn (9358522, -3103727) | Smooth quartz at Y 272–278. Stone brick wall at 279. Stone bricks at 284–285. | Smooth quartz at Y 272–278. **Stone brick wall and above-ground bricks gone.** Oak leaves at 281–283. |
| Outside hall, west (9358420, -3103650) | Black concrete at Y 277. | Black concrete at Y 277. No change. |

---

## 3. Findings

1. **The above-ground station hall is gone in save 56.** At the hall centre, save 55 has stone bricks at Y 276–285. Save 56 has only ground at Y 277. The hall's tags (`building:levels=0`, `building:levels:underground=2`) were fixed in code in this session, so the change may come from that fix. **This is not proven.** The jar in the workspace is the earlier build from 08:56, which does not include the change. I don't know which jar produced save 56.
2. **The underground hall is still missing.** None of the four sample columns show a hall-type block underground. The step that would build the hall underground has not been written yet.
3. **The platforms exist in the world.** Rail at Y 241 and station-type blocks (smooth stone, smooth quartz) at Y 244–269 appear in both saves. This supports the earlier view that the platform "zero blocks" result comes from the attribution record, not from the world. The attribution record was not re-checked in save 56.
4. **Region -6064 is empty in both saves** (0 bytes). The world has no chunks south of about z = -3104256. So the long subway lines beyond that point are not in the save. The subway lines were not re-checked column by column in save 56.

---

## 4. Limits

- Four sample columns only. A full scan of the station footprint was not run.
- The interpretation "phase" means this per-save forensic report, matching the earlier NEWWORLD49 and NEWWORLD50 reports. If another meaning was intended, this report should be redone.
- No in-game behaviour was observed.

---

## 5. Open items

- Confirm which jar built save 56 (SHA-256 of the jar used).
- Write the underground hall, once the depth is decided.
- Re-check the platform attribution records in save 56.
- Scan the full station footprint in save 56 for hall-type blocks underground.

## Files

- `/home/user/newworld56.zip` (downloaded save, kept).
- `/home/user/phase_nw56/` (probe scripts and output files).
- `/home/user/B/terra3/NEWWORLD56_PHASE_RESEARCH.md` (this report).
