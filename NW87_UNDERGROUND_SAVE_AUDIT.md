# New World 87 — underground save inspection

## Scope and handling

Inspected `/home/user/newworld87.zip` read-only. The archive was not modified. Its TPOA attribution ledgers are version 3, and all 14 non-empty Anvil region files inspected parsed without chunk-data errors. The save contains test-area region groups for Rajiv Chowk and Bank Station. No `latest.log` was included, so this audit cannot establish which source revision/JAR generated the save or explain generation/refresh ordering.

This is a save-content/attribution check, not a fresh generation test. Attribution links provide feature IDs and saved block positions, while chunk palette inspection confirmed representative blocks at those positions. It does not prove every connector is walkable or that geometry remains correct after a cold rebuild.

## Rajiv Chowk, Delhi

- Station way `1158884368` (`building=train_station`, `building:levels=0`, `building:levels:underground=2`, `layer=-2`): 46,118 attributed blocks, Y=255–260.
- Station part way `1158884365`: 13,652 attributed blocks, Y=255–260.
- Platform way `660097249` (`level=-2`, `layer=-4`, `location=underground`): 993 blocks, Y=255–260.
- Footways `660097256` and `660372868` (`level=-1`, `layer=-4`): 578 and 260 blocks, Y=263–267.
- Yellow Line ways `660097246` and `660097247`: 6,559 and 6,710 blocks, Y=239–247.

Representative palette columns contain station shell blocks, a clear interior, mapped floor/platform blocks, and buried footway blocks at the corresponding attributed heights. The saved feature IDs therefore demonstrate that underground building/part, platform, footway, and rail placement exists at this test site. The height ranges are consistent with the saved feature tags, but are not by themselves proof of portal continuity or a correct generated source revision.

## Bank Station, London

- Platform relation `8104234` (`railway=platform`, `indoor=yes`, `level=-3`, `layer=-3`, `tunnel=yes`): 730 blocks, Y=48–54.
- Central Line ways `42366122` and `150893513`: 9,810 and 8,159 blocks, Y=47–63.
- Buried stair ways `569024760` (`incline=down`) and `569024761` (`incline=up`), both tagged `level=-6;-4`, `layer=-6`, `tunnel=yes`: 276 and 591 blocks, Y=26–46.

The station/platform, both rail directions, and both stair features are represented in the save attribution. Representative palette columns include stair-state blocks as well as tunnel shell and track materials. The station-area terrain grid is around Y=75–79, placing these features below ground. Their presence is useful evidence that these feature classes are reaching placement in this save; the stair-state directions, full-span clearance, cross-chunk continuity, and refresh idempotence still need dedicated checks.

## Screenshot finding: Rajiv Chowk steps are currently rendered as a corridor

The screenshot position is approximately X=9358562, Y=264, Z=-3103778. The nearby OSM stair way `660372896` is tagged `highway=steps`, `incline=up`, `layer=-4`, `level=-1`, with handrails. Its saved TPOA ledger has 143 placements at Y=263–267. Reading the actual saved block palette at all attributed positions found 116 stone-brick blocks, 24 gray-concrete blocks and 3 sea lanterns, with **no stair block states**. This confirms the user's report for the saved build: the steps tag was routed through the ordinary buried-path shell rather than rendered as stairs.

I have started a source fix for this specific same-level case: buried `highway=steps` ways without a planned level-changing flight now place oriented stair treads at the mapped floor, with `incline=up/down` (or a signed percentage) controlling the uphill facing. A regression policy check covers that classification/orientation. Multi-floor spans such as `level=-2;0` are intentionally not flattened into fake stairs; they still need endpoint-aware flight/portal handling. The save itself remains unchanged. After the source edit, all Java 17 underground policy checks passed, including the new `highway=steps` assertions. The full Forge `compileJava` task timed out twice during MCP `mergeMappings`, before it could report a compile result; the game behavior remains untested in a fresh world.

## Integrity and limitations

- `terra_world_reader.py` parsed all 14 non-empty region files with zero failed chunks.
- Its surface-only report produced warnings for empty/custom region files and some unrecognized surface palette colors. Those warnings do not test underground placement.
- No player edits were made and no save data was written back.
- No `latest.log` or matching JAR/build metadata was present. Do not attribute this save to the latest source changes without that evidence.
- Still required: compare a fresh build on newly generated chunks; inspect complete cross-sections and portals; verify track/stair continuity and headroom; revisit chunks and check that refreshes do not duplicate or leave stale geometry.
