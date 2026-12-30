# Forensic World Inspection: `New World (57)` (Rajiv Chowk phase)

- **Save inspected:** `New World (57)`, from `newworld57.zip` (23.9 MB download, 146 entries). Zip integrity check passed.
- **Method:** read-only. Save data read from `level.dat`, `stats/`, region `.mca` files and attribution `.bin` files. No game was run and no Java build was run (Java 17 is unavailable here).
- **Compared against:** save 56 (`NEWWORLD56_PHASE_RESEARCH.md`) and the staircase check in `rise_test/`.

---

## 1. Session data

| Item | Save 56 | Save 57 |
|---|---|---|
| Game mode | 1 (creative) | 1 (creative) |
| Time played | 8,188 ticks | 10,326 ticks |
| Total world time | 8,574 ticks | 11,297 ticks |
| World spawn | (9358522, 200, -3103727) | (9358621, 200, -3103827) |
| Last player position | (9358481.6, 266, -3103733.3), underground | (9358519.9, 286, -3103714.1), above ground |

The player ended above ground at Y 286, about 9 blocks above the street at that spot. The spawn point moved about 130 blocks away.

---

## 2. Block columns (save 57)

| Point (block x, z) | Result |
|---|---|
| Station hall centre (9358528, -3103721) | Ground at Y 277. **No hall above ground.** Same as save 56. |
| Platform area (9358490, -3103700) | Rail at Y 241, station blocks at Y 244–269. Platform structure present. Same as save 56. |
| Player spawn (9358522, -3103727) | Dirt and grass at Y 275–278, oak leaves at 281–283. Above-ground trees. |
| Outside hall, west (9358420, -3103650) | Black concrete at Y 277. No change. |

---

## 3. Staircases (same measurement as `rise_test`)

Drop = height change along the stair, measured on the saved blocks.

| Way | Save 56 drop | Save 57 drop | Predicted (old rule) | Predicted (new rule) |
|---|---|---|---|---|
| 660097252 | 1 | 2 | 8 | 0 |
| 660372896 | 1 | 1 | 8 | 0 |
| 660372909 | 1 | 2 | 8 | 0 |
| 660372928 | 8 | 8 | 8 | 8 |
| 660372930 | 10 | 10 | 8 | 8 |
| 660097255 | 25 | 25 | 25 | 25 |
| 582355776 | 27 | 27 | 25 | 25 |
| 660097253 | 26 | 26 | 25 | 25 |

Save 57 matches save 56 on every stair checked.

---

## 4. Findings

1. **Save 57 does not show the stair fix.** The three single-level stairs are still flat, as in save 56. The new rule would predict flat for them, so flat is what the new rule expects. But the old rule already gave flat in the saved world, so this save can't tell the two rules apart.
2. **The three "flat" stairs don't drop by 8 in either save.** So my copy of the old rule did not describe what the saved world contains. The gap is in the copy, or the game builds those stairs differently. The save can't say which.
3. **The station hall is still not above ground** in save 57. The hall fix may have been active, but the save doesn't prove which build produced it.
4. **Saves 56 and 57 are not proof of any fix.** Neither save shows a change caused by this session's Java edits. Those edits are not compiled.

---

## 5. Limits

- Only the five fallback staircases and three reference stairs were checked, not all 20.
- Twelve staircases still have no prediction.
- Which jar built each save is unknown.

## 6. Open items

- Build the mod with Java 17, then generate a new test world. Use the spots in `rise_test/test_locations.out`.
- Confirm which jar built saves 56 and 57 (SHA-256).
- Decide whether the single-level staircases should be flat or drop, using a new world rather than these saves.

## Files

- `/home/user/newworld57.zip` (downloaded save, kept).
- `/home/user/phase_nw57/` (probe and output).
- `/home/user/rise_test/rise_test57.out` (staircase measurement on save 57).
- `/home/user/B/terra3/NEWWORLD57_PHASE_RESEARCH.md` (this report).
