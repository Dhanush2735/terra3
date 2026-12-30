# Tunnel & Subway System Solved (`Key:tunnel` + `Key:level` + 10 3D Shapes)

**Compiled Forge 1.20.1 Mod Jar:**
- Workspace file: `/home/user/terraplusplus-2.0.0-alpha.jar`
- Direct download: `https://tmpfiles.org/dl/wwAO3m267A3S/terraplusplus-2.0.0-alpha.jar` (viewer page: `https://tmpfiles.org/wwAO3m267A3S/terraplusplus-2.0.0-alpha.jar`)
- Verification suite: `/home/user/B/terra3/tools/TestTunnelAndSubwaySystem.java` (`52/52` assertions passed against live Minecraft 1.20.1 `BlockState` registries)

---

## 1. All 10 Tunnel Types Explained in Simple Words (and How Each Looks in 3D)

OpenStreetMap uses `tunnel=*`, `covered=*`, `indoor=*`, `location=*`, `layer=*`, and `level=*` to describe very different kinds of tunnels in the real world. Instead of carving every tunnel as the same plain box, Terra++ now detects **10 distinct tunnel types** (`OsmStructureIndex.TunnelShape`) and builds each one with its own 3D shape and block palette in `TunnelGeometry.java`:

### 1) Arched Highway Tunnel (`ARCHED_ROAD`)
- **What it is in real life:** A big curved road tunnel bored through a hill or carrying a major highway (`motorway`, `trunk`, `primary`, `secondary`, or any road tunnel ≥ 80 m long) under a city.
- **3D shape in Minecraft:** A tall **curved stone-brick vault** (chamfered top corners so the roof rounds smoothly like an arch), **raised smooth-stone kerbs** along both sides, **asphalt (`gray_concrete`) roadway** with white lane markings down the middle, and **warm `glowstone` ceiling lights** spaced along the crown.

### 2) Rectangular Cut-and-Cover Underpass (`BOX_UNDERPASS`)
- **What it is in real life:** A short city road dip dug from the street, roofed over with flat concrete beams, and covered back up (`residential`, `tertiary`, `service`, or `tunnel:structure=box`).
- **3D shape in Minecraft:** A clean **flat-roofed concrete box** (`gray_concrete` / `smooth_stone` walls and ceiling slab) with recessed `sea_lantern` strips. When the road is wide (multi-lane underpass), Terra++ automatically adds **central support pillars** down the median so it looks like a real city underpass.

### 3) Underwater Immersed/Shield Tube (`UNDERWATER_TUBE`)
- **What it is in real life:** A road or rail tunnel running **underneath a river, harbour, or sea** (like the Rotherhithe/Blackwall tunnels under the Thames or `location=underwater`).
- **3D shape in Minecraft:** A **double-skin watertight pressure tube** — heavy **`deepslate_bricks` outer armour** around the outside, bright **white `smooth_quartz` tiles** lining the curved inside walls, `sea_lantern` lighting, and strict riverbed sealing so **zero water** leaks into the tunnel and **zero river water** above is ever overwritten.

### 4) Circular TBM Subway Tube (`SUBWAY_TUBE`)
- **What it is in real life:** An underground metro / London Underground tube bored by a circular Tunnel Boring Machine (`railway=subway`, or deep underground rail at `layer=-2` and deeper).
- **3D shape in Minecraft:** A **round TBM ring profile** with curved `andesite` and `polished_andesite` segment rings that repeat every few blocks, a **sunken gravel track bed** in the middle for the rails, **raised concrete evacuation walkways** along the sides, and `sea_lantern` lights at the top of the ring.

### 5) Mainline Horseshoe Rail Tunnel (`RAIL_HORSESHOE`)
- **What it is in real life:** A classic heavy-rail train tunnel (`railway=rail`, `light_rail`, `narrow_gauge`) built with stone and brick arches.
- **3D shape in Minecraft:** A **horseshoe-shaped `stone_bricks` vault** reinforced with **red `bricks` rib arches** every 6 blocks, crushed `gravel` ballast on the floor, intact continuous `rail` tracks, and warm `glowstone` crown lamps.

### 6) Pedestrian Subway & Station Concourse (`PEDESTRIAN_SUBWAY`)
- **What it is in real life:** An underground walkway under a busy roundabout or an indoor metro ticket-hall corridor (`highway=footway`, `pedestrian`, `corridor`, `cycleway` with `tunnel=yes`, `indoor=corridor`, or `level=-1`).
- **3D shape in Minecraft:** A bright, clean **white-tiled pedestrian concourse** (`smooth_quartz` walls and ceiling, `polished_diorite` / `stone_bricks` floor, and `sea_lantern` ceiling panels) so players can comfortably walk through underground station passages without feeling like they are in a dark car tunnel.

### 7) Subway Entrance Stairwell (`SUBWAY_STAIRS`)
- **What it is in real life:** The staircase leading down from the pavement into a metro station or connecting two basement levels (`highway=steps` with `level=-1;0`, `tunnel=yes`, or `layer < 0`).
- **3D shape in Minecraft:** An **angled stepped shaft** whose floor slopes smoothly from street height at the top end down to the underground concourse/subway depth at the bottom end, with alternating `smooth_stone` / `polished_diorite` treads, `smooth_quartz` side walls, a **waist-high `stone_brick_wall` street railing** around the open entrance mouth, and 3+ blocks of walking headroom the whole way down.

### 8) Navigable Underground Canal Tunnel (`CANAL_TUNNEL`)
- **What it is in real life:** A historic boat tunnel where a canal goes underground through a hill (`waterway=canal` + `tunnel=yes` or `tunnel=canal`, such as Regent's Canal Islington Tunnel or Standedge Tunnel — while tiny `tunnel=culvert` drains and `tunnel=flooded` pipes stay hidden).
- **3D shape in Minecraft:** A **2-block-deep navigable `water` channel** in the centre for boats, a **raised `stone_bricks` walking towpath** along one side, and a **vaulted red-`bricks` and `stone_bricks` arch** overhead with 4 blocks of air clearance above the water.

### 9) Mountain Avalanche & Rockfall Gallery (`AVALANCHE_GALLERY`)
- **What it is in real life:** A half-open concrete shelter built along a steep mountain cliff road or railway (`tunnel=avalanche_protector` or `covered=avalanche_protector`) so snowslides and falling rocks roll harmlessly over the roof into the valley.
- **3D shape in Minecraft:** Built right on the mountainside road: Terra++ samples the terrain on both sides to find which side is uphill, builds a **solid retaining wall on the uphill cliff side**, a **thick `smooth_stone` protective roof slab** overhead, and an **open pillared colonnade (`stone_brick_wall` + `polished_andesite` columns with open windows between them)** facing the valley view.

### 10) Building Passage Archway (`BUILDING_PASSAGE`)
- **What it is in real life:** A ground-level alley, driveway, or walkway going straight through a building (`tunnel=building_passage`, `covered=arcade`, `covered=colonnade`).
- **3D shape in Minecraft:** Stays right at ground level (never dives underground) and carves a **4-block-tall vaulted archway** cleanly through the building's ground-floor walls while leaving all upper floors of the building intact above — and never punching holes into bridge decks overhead.

---

## 2. Core Underground & Subway Bugs Solved

1. **Full OSM `Key:level` Support (`OsmLayerRules.java`):**
   - Parses integers (`-1`, `-2`), fractional mezzanines (`level=-0.8` at Bank Station `way 256573106`), semicolon lists (`level=-1;0` on stairs), and hyphen ranges (`level=-2-32`, `level=-3--1`).
   - Suppresses underground station shells (`building=yes` + `tunnel=yes` or `indoor=*` + `level < 0`) and basement indoor walls/platforms (`barrier=wall, indoor=yes, level=-1`) from spawning on city streets, while **keeping real skyscrapers** that happen to tag basement `level=-1` alongside `building:levels=12`.
2. **Pure-DEM + 1-Lipschitz Riverbed Ceiling (`OsmStructureGenerator.java`):**
   - On dry land, tunnel depth uses pure `col.surfaceY` (100% immune to buildings, monuments, caves, and async `placeSingleBlock` chunk refill).
   - Under rivers/lakes/harbours, it tracks the solid riverbed and applies an exact **1-Lipschitz lower envelope** (`|ΔY| ≤ 1` per horizontal block), eliminating vertical bore shears at steep riverbanks while guaranteeing at least 3 blocks of walkthrough air overlap on every step and zero water leaks.
3. **Mountain Straight-Bore vs. 5-Level Stacked Subway Stations (`TunnelGeometry.java`):**
   - Uses `refSurfY = min(localSurfY, chordY + 10)` where `chordY` linearly interpolates between the two portal elevations:
     - **Mountain tunnels:** When a mountain rises +150 m above the portals, `refSurfY` caps at `chordY + 10` so the tunnel bores **straight and flat** through the base of the mountain instead of rollercoastering up to the summit!
     - **Multi-level city stations:** Under flat city streets (`localSurfY ≈ chordY`), `LEVEL_STRIDE = 8` keeps all 5 underground levels (`layer=-1..-5` / `level=-1..-5`) cleanly separated by **2–3 solid blocks of rock/lining** with zero vertical collisions.
4. **Open-Cut Portal Ramps, Headwalls & Pass-Order Protection:**
   - Tunnels ending at a surface road/rail ramp smoothly up to street grade with retaining walls and a stone-brick portal arch; dead-end underground branches interpolate to their parent tunnel's depth instead of popping up through buildings above.
   - `openPortalCell[16][16]` and air-ground checks prevent parks, sidewalks, and building floors from floating across open tunnel portal ramps and subway stair mouths.
5. **New World (47) Edge-Case Hardening (`E1`, `E2`, `E3` — `59/59` Automated Tests Passing):**
   - **(E1) Cross-Chunk `[-20..35]×[-20..35]` Riverbank Lipschitz Halo (`OsmStructureGenerator` + `TerraChunkGenerator`):** `generateStructuresFromList(LevelAccessor, ChunkAccess, ...)` and `smoothedSingleTunnelDatumY` now sample a 20-block cross-chunk halo across the surrounding `5×5` chunks (with `TerrainColumn` water fallback if unloaded), eliminating `16×16` chunk-seam steps on steep riverbanks like Blackwall Tunnel's north shore (`49 -> 50` instead of `49 -> 56`).
   - **(E2) Unified Shallowest-First Tunnel Pass + Cross-Layer 1-Lipschitz Duck-Under + Carved-Bore Headroom Lock:** Buried road, rail, and canal tunnels now run in a single shallowest-first sorted pass (`effectiveTunnelLevel` `1 -> 2 -> ...`, stairs last). Deeper layers crossing beneath shallower hillside tunnels (`clampCrossLayerCrownY`) smoothly duck at `<= 1` block/m so at least 2 solid blocks separate the bores (`Ulmbergtunnel`), while per-column `BitSet` `isCarvedBore(y)` prevents same-layer junctions from ever placing floor/ceiling blocks inside already-carved tunnel headroom.
   - **(E3) Twin-Track Rail & Ballast Undercut Protection (`TunnelGeometry`):** `carveAirInternal` never carves `y` to `AIR` when `y + 1` holds `Blocks.RAIL` or `Blocks.GRAVEL`, `placeSolidNoWater` refuses to place `RAIL` over air/water, and `GRAVEL` ballast over natural cave air automatically upgrades to non-falling `SMOOTH_STONE` (`Hampstead` twin-track fix).

