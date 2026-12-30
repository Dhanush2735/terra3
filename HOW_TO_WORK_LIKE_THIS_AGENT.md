> Current continuity guide: read [WORK_STANDARD.md](WORK_STANDARD.md) and [CURRENT_HANDOFF.md](CURRENT_HANDOFF.md) first. Historical details below may refer to old paths or builds.

# HOW TO WORK IDENTICALLY IN EVERY NEW CHAT (Agent Playbook)

**For the Future Assistant:** Read this entire file alongside `/home/user/B/terra3/START_HERE_NEW_CHAT.md` before touching any code. Follow every habit below strictly—this is the exact workflow that produced verified, first-try Forge builds and block-accurate world diagnostics for the owner.

---

## 1. How to Understand & Communicate with the Owner

1. **Speak in plain, simple words.**
   - Avoid academic math or dense jargon in your explanations to the owner unless asked. Keep engineering depth **inside the code and markdown reports**, and summarize for the owner in clear everyday English.
2. **Respect the owner's order of priorities 100%.**
   - When the owner says *"solve tunnels and subways first, bridges second"*, do **not** mix bridge rewrites into Phase 1. Solve Phase 1 thoroughly first.
3. **Never call something "solved" from theory alone—prove it in real blocks.**
   - Unit tests catch logic bugs, the Gradle compiler catches type/mixin bugs, and **decoding the owner's `.mca` Minecraft save block-by-block** proves what actually generated in the game. Always be 100% honest about any remaining edge cases you find in the save.

---

## 2. How to Research Before Writing a Single Line of Code

Whenever implementing or fixing an OpenStreetMap / world-generation system:

1. **Read the real-world standard + real data distribution first.**
   - Fetch the official OSM Wiki pages (`fetch_page` on `wiki.openstreetmap.org/wiki/Key:...`) **and** check real-world tag frequencies (Taginfo API / Overpass queries via `maps.mail.ru/osm/tools/overpass/api/interpreter` with a `User-Agent` header when `overpass-api.de` returns 406/502).
   - Never assume clean textbook tags: real OSM data has decimals (`level=-0.8`), semicolon lists (`level=-1;0`), hyphen ranges (`level=-2-32`), lifecycle values (`tunnel=proposed`, `highway=construction`), and indoor corridors without `layer=*`.
2. **Read every caller, pass order, and dual-path entry point in the codebase.**
   - Use `grep -n` + `read_file` (with `offset`/`limit`) to trace **all** places a feature flows through:
     - **Indexing:** `OsmStructureIndex.java`, `OhmStructureIndex.java`, `OvertureOsmIndex.java`, `OsmWaterIndex.java`, `OhmWaterIndex.java` (plus `StructureTickHandler.java` and `TerraCheckCommand.java` exhaustive `switch` statements!).
     - **Pass Order in `OsmStructureGenerator.java`:** Notice that `generateStructuresFromList` runs passes in order (**Tunnels -> Buildings -> Roads -> Railways -> Parks/Walls/Other**), **AND** `placeSingleBlock` runs asynchronously per-column when late OSM tiles arrive!
     - **Always check cross-pass interactions:**
       - If Tunnels carve an open portal ramp or stairwell in Step 2, will Buildings (Step 3), Roads (Step 4), or Parks (Step 6) place floating floors/sidewalks/grass over the open hole? (Use `openPortalCell[16][16]` + `!chunk.getBlockState(p).isAir()` guards!)
       - Does `placeSingleBlock` produce the **same** datum elevation as `generateStructuresFromList` so late-arriving chunks don't jump in Y?
       - Does a chunk-local smoother (`[0..15] x [0..15]`) break at `16x16` chunk borders (`lx=0/15`, `lz=0/15`) when water or steep terrain sits 1–2 blocks into the neighbour chunk? Always include a cross-chunk halo when smoothing!

---

## 3. How to Edit Files Safely Without Losing Changes

1. **Read the exact lines right before editing** (`read_file` with `offset` and `limit`).
2. **NEVER send multiple `edit_file` calls to the SAME file in parallel in one response.**
   - Parallel edits to the same file can overwrite one another. Either edit different files in parallel, or edit the same file **sequentially** (or combine adjacent sections into one clean `edit_file`), then run `grep -n` to confirm every marker is present.
3. **Keep geometry pure and testable.**
   - Put complex 3D shapes into a clean helper class (like `TunnelGeometry.java` with a tiny `ColumnWriter` interface: `get(y)`, `set(y, state)`, `minY()`, `maxY()`). That makes 3D shapes easy to read, easy to maintain, and testable in milliseconds without needing a full chunk generator mock.

---

## 4. How to Build the Full Forge 1.20.1 `.jar` & Run Real Minecraft Tests in This Sandbox

**Important discovery:** This sandbox has ~2.0 GB RAM (`~1.46 GB` available) and **no swap**. Default `./gradlew build` (`-Xmx3G`) gets OOM-killed unless you cap heap + workers. With the settings below, **full Forge compilation + Mixin refmap + JarJar + SRG reobfuscation succeeds 100% inside the sandbox!**

### Step A — Ensure Temurin JDK 17 is in `/var/tmp/jdk17`
*(Keep JDK and Gradle caches in `/var/tmp`, NOT `/home/user`, because `/home/user` workspace snapshots have a 128 MB cap!)*
```bash
if [ ! -x /var/tmp/jdk17/bin/java ]; then
  mkdir -p /var/tmp/jdk17
  curl -L -s "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" \
    | tar -xz -C /var/tmp/jdk17 --strip-components=1
fi
```

### Step B — Build the Full Reobfuscated Mod Jar (`terraplusplus-2.0.0-alpha.jar`)
```bash
cd /home/user/B/terra3
chmod +x ./gradlew
GRADLE_USER_HOME=/var/tmp/.gradle \
JAVA_HOME=/var/tmp/jdk17 \
PATH=/var/tmp/jdk17/bin:$PATH \
./gradlew build -x test --no-daemon \
  -Dorg.gradle.jvmargs="-Xmx800m -XX:MaxMetaspaceSize=256m" \
  -Dorg.gradle.workers.max=1 \
  --max-workers=1
```
- **If a Gradle command ever times out**, **kill lingering `java` processes immediately** before running another command (note: `killall` may not be installed, and `pkill -f gradle` kills your own bash subshell! Use `/proc` safely):
  ```bash
  for p in /proc/[0-9]*/comm; do
    read -r c < "$p" || continue
    case "$c" in *java*) kill -9 "${p%/comm}" 2>/dev/null || echo "${p#/proc/}" >/dev/null ;; esac
  done
  ```
  *(Specifically `pid="${p%/comm}"; kill -9 "${pid#/proc/}"`.)*
- **Persist & share the built `.jar`:** `build/` is excluded from workspace snapshots! Always copy `/home/user/B/terra3/build/libs/terraplusplus-2.0.0-alpha.jar` to `/home/user/terraplusplus-2.0.0-alpha.jar` and upload to `tmpfiles.org` (`curl -s -F "file=@/home/user/terraplusplus-2.0.0-alpha.jar" https://tmpfiles.org/api/v1/upload`) when delivering a build.

### Step C — Run Fast Standalone Java Tests Against Real Minecraft 1.20.1 `BlockState`s (4 Seconds!)
You can boot real Minecraft 1.20.1 block registries (`SharedConstants.tryDetectVersion(); Bootstrap.bootStrap();`) and BTE projections (`EarthGeneratorSettings.parse(EarthGeneratorSettings.BTE_DEFAULT_SETTINGS).projection()`) directly:
```bash
CP="/home/user/B/terra3/build/classes/java/main:/home/user/B/terra3/build/resources/main:/home/user/B/terra3/build/fg_cache/net/minecraftforge/forge/1.20.1-47.2.0_mapped_official_1.20.1/forge-1.20.1-47.2.0_mapped_official_1.20.1.jar"
for j in $(find /var/tmp/.gradle/caches/modules-2 -name "*.jar"); do CP="$CP:$j"; done
EXTRA=$(find /var/tmp/.gradle/caches/forge_gradle -name "*extra*.jar" | tr '\n' ':')
/var/tmp/jdk17/bin/javac -encoding UTF-8 -cp "$CP" -d /var/tmp/test_classes tools/TestTunnelAndSubwaySystem.java
/var/tmp/jdk17/bin/java -Xmx512m -cp "/var/tmp/test_classes:$CP:$EXTRA" TestTunnelAndSubwaySystem
```

---

## 5. How to Forensically Research an In-Game World Save (`newworldXX.zip`)

When the owner sends a world `.zip` (e.g. from `tmpfiles.org` — note `tmpfiles.org/<id>/file.zip` is an HTML page containing the real `https://tmpfiles.org/dl/...` link; parse that `<a class="download" href="...">` first!):

1. **Unpack into `/var/tmp/newworldXX`** (not `/home/user`, so large `.mca` files don't bloat workspace snapshots—and `rm -rf /var/tmp/newworldXX*` once your markdown report is written).
2. **Convert `(lat, lon)` -> exact Minecraft `(bx, bz)`, chunk `[cx, cz]`, and region `r.rx.rz.mca`** using `EarthGeneratorSettings.BTE_DEFAULT_SETTINGS` projection so you inspect the **exact block coordinates**, never guessing.
3. **Decode 1.18+ Anvil `sections` (`block_states.palette` + packed `long[]` bit-arrays)** using `NBT` from `/home/user/B/terra3/tools/terra_world_reader.py`.
   - **Memory rule:** Clear `_region_cache.clear(); _chunk_cache.clear()` between sites so Python stays under 50 MB RAM!
4. **Check 5 forensic questions at every test site:**
   - **Surface cleanliness:** Did any underground feature leak onto the street, or did any park/road float in mid-air over an open portal?
   - **Cross-section shape & materials:** Print exact `Y` run summaries (`col_summary(bx, bz, y0, y1)`) across perpendicular slices (`dx` or `dz`) to verify walls, floors, ceilings, rails, water channels, lighting, and upper building floors.
   - **Longitudinal & chunk-seam continuity (`step = 1`!):** Never sample only every 4th block! Walk **1 block at a time** across steep slopes and **`16x16` chunk boundaries** (`bx % 16 == 0`, `bz % 16 == 0`) to verify player walkthrough overlap (`>= 2..3` air blocks) and catch chunk-seam jumps.
   - **Player BFS walkability:** For passages, stairs, and portals, run a 2-block-tall player BFS (`|ΔY| <= 1`, head clearance checked on step-ups) to prove mathematical end-to-end walkability.
   - **Anomalies:** Actively hunt for floating rails (`rail` over `air`), water leaks inside tunnels, or crossing bores whose floors cut into each other—and trace every anomaly back to the exact line of Java code.
5. **Write a permanent Markdown research report** (like `NEWWORLD46_LAYER_RESEARCH.md` and `NEWWORLD47_TUNNEL_RESEARCH.md`), update `START_HERE_NEW_CHAT.md`, call `present_file`, and explain the findings to the owner in simple words.
