# Gravel fill in tunnels: change step 1 (2026-12-10)

## Cause (from code and save 60 columns)
- `TunnelGeometry.carveAirInternal` digs a tunnel's air from bottom to top.
- It skipped any block when the block above was GRAVEL or RAIL. The block above had not been dug yet, so every gravel stack was kept.
- Terrain gravel (`fillRegionalRock`, loose layer under the surface) therefore stayed inside tunnels.

## Change
File: `src/main/java/net/buildtheearth/terraplusplus/generator/osm/TunnelGeometry.java`, function `carveAirInternal`.
- Still skip when the block above is RAIL.
- Skip when the block above is GRAVEL only if the block two above is RAIL (ballast directly under a track).
- Loose gravel with no rail above is now dug out.

Backup: `/home/user/B/terra3/backup_gravel_fix/TunnelGeometry.java` (md5 075213fc68beb967f81109ff7b88a164).

## Checks done here
- Grep: new condition present once; old condition gone.
- Java 11 parse errors: 15 before, 15 after (same pre-existing errors from newer syntax). Not a real build check.

## Not checked yet (needs Windows build, Java 17)
1. Fresh world at the Delhi test tunnels (ways 164675824, 164683606, 164683607): count gravel left inside the bore. Before: 525 / 553 / 539 blocks in total.
2. Stairs and floors still present.
3. Rail and twin-track tunnels: ballast under rails still there, no missing rails.
4. No gravel with air underneath (can fall on chunk update).

## Not done
- Shape spec table (step 2 of the 3D plan).
- Ground height check against real elevation (step 1 of the 3D plan).
