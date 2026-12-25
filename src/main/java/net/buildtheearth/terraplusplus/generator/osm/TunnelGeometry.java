package net.buildtheearth.terraplusplus.generator.osm;

import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.TunnelShape;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;

/**
 * Pure 3D cross-section, portal-ramp, stairwell, canal-vault, and gallery shape engine
 * for OpenStreetMap tunnels and subways.
 *
 * <p>Decoupled via {@link ColumnWriter} (matching {@link BridgeGeometryTest}) so both live chunk
 * generation ({@link OsmStructureGenerator}) and standalone block-level verification harnesses
 * execute the exact same geometry code.
 */
public final class TunnelGeometry {

    /** Crown depth of a level-1 buried tunnel below the natural terrain/riverbed datum. */
    public static final int BASE_DEPTH = 8;

    /**
     * Vertical centre-to-centre stride per underground layer ({@code level 1..5 -> 8, 16, 24, 32, 40}).
     * Paired with {@link #BORE_HEIGHT_TALL} ({@code 5}) and {@link #BORE_HEIGHT_COMPACT} ({@code 4}),
     * every pair of stacked layers retains {@code 2..3} untouched natural rock blocks ({@code 4..5}
     * solid blocks including ceiling and floor slabs) between open interiors.
     */
    public static final int LEVEL_STRIDE = 8;

    /** Crown-to-invert span for arched/circular bores (1 crown + 4 interior air + 1 floor = 6 blocks). */
    public static final int BORE_HEIGHT_TALL = 5;

    /** Crown-to-invert span for rectangular box & pedestrian bores (1 ceiling + 3 interior air + 1 floor = 5 blocks). */
    public static final int BORE_HEIGHT_COMPACT = 4;

    /** Crown-to-invert span for navigable canal tunnels (1 crown + 3 air + 2 water + 1 floor = 7 blocks). */
    public static final int BORE_HEIGHT_CANAL = 6;

    /** Maximum hill height above the straight portal-to-portal chord before mountain straight-boring engages. */
    public static final int MOUNTAIN_CHORD_CAP = 10;

    /** Open vertical air blocks above every stair step tread (ceiling sits at {@code floorY + 5}). */
    public static final int STAIR_AIR_CLEARANCE = 4;

    // ── BLOCK PALETTE ─────────────────────────────────────────
    private static final BlockState
        AIR               = Blocks.AIR.defaultBlockState(),
        WATER             = Blocks.WATER.defaultBlockState(),
        STONE_BRICKS      = Blocks.STONE_BRICKS.defaultBlockState(),
        DEEPSLATE_BRICKS  = Blocks.DEEPSLATE_BRICKS.defaultBlockState(),
        BRICKS            = Blocks.BRICKS.defaultBlockState(),
        SMOOTH_STONE      = Blocks.SMOOTH_STONE.defaultBlockState(),
        POLISHED_ANDESITE = Blocks.POLISHED_ANDESITE.defaultBlockState(),
        POLISHED_DIORITE  = Blocks.POLISHED_DIORITE.defaultBlockState(),
        SMOOTH_QUARTZ     = Blocks.SMOOTH_QUARTZ.defaultBlockState(),
        WHITE_CONCRETE    = Blocks.WHITE_CONCRETE.defaultBlockState(),
        GRAY_CONCRETE     = Blocks.GRAY_CONCRETE.defaultBlockState(),
        RED_CONCRETE      = Blocks.RED_CONCRETE.defaultBlockState(),
        YELLOW_CONCRETE   = Blocks.YELLOW_CONCRETE.defaultBlockState(),
        GRAVEL            = Blocks.GRAVEL.defaultBlockState(),
        RAIL              = Blocks.RAIL.defaultBlockState(),
        SEA_LANTERN       = Blocks.SEA_LANTERN.defaultBlockState(),
        GLOWSTONE         = Blocks.GLOWSTONE.defaultBlockState(),
        STONE_WALL        = Blocks.STONE_BRICK_WALL.defaultBlockState(),
        IRON_BARS         = Blocks.IRON_BARS.defaultBlockState();

    private TunnelGeometry() {}

    /** Abstraction over a single {@code (bx, bz)} vertical column. */
    public interface ColumnWriter {
        void set(int y, BlockState state);
        BlockState get(int y);
        int minY();
        int maxY();

        default boolean isWater(int y) {
            return get(y).is(Blocks.WATER);
        }

        default boolean isOpenBore(int y) {
            if (isCarvedBore(y)) return true;
            BlockState bs = get(y);
            return bs.isAir()
                || bs.is(Blocks.RAIL)
                || bs.is(Blocks.SEA_LANTERN)
                || bs.is(Blocks.GLOWSTONE)
                || bs.is(Blocks.LANTERN);
        }

        /** Records {@code y} as engineered open tunnel headroom carved in this column. */
        default void markOpenBore(int y) {}

        /**
         * Returns {@code true} if an earlier tunnel pass in this column explicitly
         * carved {@code y} as open tunnel headroom (distinct from open sky or natural caves).
         */
        default boolean isCarvedBore(int y) {
            return false;
        }
    }

    /** Crown-to-floor vertical span for a given buried {@link TunnelShape}. */
    public static int boreHeightFor(TunnelShape shape) {
        if (shape == null) return BORE_HEIGHT_TALL;
        return switch (shape) {
            case BOX_UNDERPASS, PEDESTRIAN_SUBWAY -> BORE_HEIGHT_COMPACT;
            case CANAL_TUNNEL                     -> BORE_HEIGHT_CANAL;
            default                               -> BORE_HEIGHT_TALL;
        };
    }

    /** Outer collar thickness beyond {@code innerHW} for a buried {@link TunnelShape}. */
    public static double wallCollarWidthFor(TunnelShape shape) {
        if (shape == TunnelShape.UNDERWATER_TUBE) return 1.5;
        if (shape == TunnelShape.PEDESTRIAN_SUBWAY || shape == TunnelShape.SUBWAY_STAIRS) return 1.0;
        return 1.2;
    }

    /**
     * Unified longitudinal reference surface combining local smoothed ground/riverbed with
     * mountain straight-chord boring:
     * <ul>
     *   <li>In cities &amp; gentle terrain ({@code localSurfY <= chordY + 10}): returns {@code localSurfY}
     *       so crossing tunnels at different {@code layer=*} tags share the exact same datum.</li>
     *   <li>Under rivers/lakes ({@code localSurfY < chordY}): returns {@code localSurfY} (smoothed riverbed)
     *       so the tunnel dips safely under the waterbed.</li>
     *   <li>Through mountains ({@code localSurfY > chordY + 10}): caps at {@code chordY + 10} so the tunnel
     *       bores straight from portal to portal instead of climbing to the summit.</li>
     * </ul>
     */
    public static int computeReferenceSurfaceY(int localSurfY, int chordY) {
        return Math.min(localSurfY, chordY + MOUNTAIN_CHORD_CAP);
    }

    /**
     * Places a single vertical column of a buried tunnel or its open-cut portal approach ramp.
     *
     * @param w               target column writer
     * @param shape           resolved tunnel shape (auto-upgraded to {@code UNDERWATER_TUBE} when {@code waterAbove})
     * @param isRail          true for railway/subway ways
     * @param isCycleway      true for cycleway tunnels
     * @param dist            perpendicular distance (metres) from way centreline
     * @param signedDist      signed perpendicular distance (metres; left/right of way direction)
     * @param innerHW         clear interior half-width (metres)
     * @param axialBlock      integer distance along the tunnel from its start node (for periodic ribs &amp; lights)
     * @param surfaceY        local natural ground/riverbed Y
     * @param tTopY           underground tunnel crown Y (already incorporating depth, connector interpolation, or portal rise)
     * @param waterAbove      true when river/lake/sea water sits above this column
     * @param allowOpenPortal true when approaching an unanchored dry-land surface portal and {@code tTopY >= surfaceY - 2}
     * @param roadFloor       carriageway pavement block for road tunnels
     * @param drawMarkings    true when yellow/white lane markings should be painted on road floors
     */
    public static void placeBuriedOrPortalColumn(
            ColumnWriter w,
            TunnelShape shape,
            boolean isRail,
            boolean isCycleway,
            double dist,
            double signedDist,
            double innerHW,
            int axialBlock,
            int surfaceY,
            int tTopY,
            boolean waterAbove,
            boolean allowOpenPortal,
            BlockState roadFloor,
            boolean drawMarkings) {

        TunnelShape effShape = (waterAbove && shape != TunnelShape.CANAL_TUNNEL)
            ? TunnelShape.UNDERWATER_TUBE
            : shape;
        double collar = wallCollarWidthFor(effShape);
        if (dist > innerHW + collar) return;

        int minY = w.minY() + 2;
        int maxY = w.maxY() - 2;
        int height = boreHeightFor(effShape);

        // Open-cut portal ramp & stone-brick portal headwall on dry land
        if (allowOpenPortal && !waterAbove && tTopY >= surfaceY - 2) {
            placePortalApproachColumn(
                w, isRail, isCycleway, dist, innerHW,
                surfaceY, tTopY, height, minY, maxY,
                roadFloor, drawMarkings);
            return;
        }

        // Standard sealed underground bore: keep at least 3 blocks below natural surface/riverbed
        int safeTopY = Math.min(tTopY, surfaceY - 3);
        int safeBotY = safeTopY - height;
        if (safeBotY < minY) {
            safeBotY = minY;
            safeTopY = safeBotY + height;
        }
        if (safeTopY > maxY || safeTopY >= surfaceY - 2) return;

        switch (effShape) {
            case SUBWAY_TUBE ->
                placeSubwayTube(w, dist, innerHW, axialBlock, safeBotY, safeTopY);
            case RAIL_HORSESHOE ->
                placeRailHorseshoe(w, dist, innerHW, axialBlock, safeBotY, safeTopY);
            case UNDERWATER_TUBE ->
                placeUnderwaterTube(w, isRail, dist, innerHW, axialBlock, safeBotY, safeTopY,
                    roadFloor, drawMarkings);
            case BOX_UNDERPASS ->
                placeBoxUnderpass(w, dist, innerHW, axialBlock, safeBotY, safeTopY,
                    roadFloor, drawMarkings);
            case PEDESTRIAN_SUBWAY ->
                placePedestrianSubway(w, isCycleway, dist, innerHW, axialBlock, safeBotY, safeTopY);
            case CANAL_TUNNEL ->
                placeCanalTunnel(w, dist, signedDist, innerHW, axialBlock, safeBotY, safeTopY);
            default ->
                placeArchedRoad(w, dist, innerHW, axialBlock, safeBotY, safeTopY,
                    roadFloor, drawMarkings);
        }
    }

    // ── 1. ARCHED_ROAD — Horseshoe Vaulted Highway / Mountain Bore ──

    private static void placeArchedRoad(
            ColumnWriter w, double dist, double innerHW, int axialBlock,
            int botY, int topY, BlockState roadFloor, boolean drawMarkings) {
        if (dist > innerHW) {
            // Rounded exterior arch collar (tapers inward at crown)
            int wallTop = dist > innerHW + 0.7 ? topY - 1 : topY;
            for (int y = botY; y <= wallTop; y++) {
                placeWallSafe(w, y, STONE_BRICKS);
            }
            return;
        }

        boolean rib = Math.floorMod(axialBlock, 8) == 0;
        boolean shoulder = innerHW >= 2.2 && dist > innerHW - 1.05;
        boolean raisedKerb = innerHW >= 4.0 && dist > innerHW - 0.75;

        // Crown with flush centreline lighting
        boolean light = Math.floorMod(axialBlock, 6) == 0 && dist < 0.75;
        placeSolidNoWater(w, topY, light ? SEA_LANTERN : (rib ? POLISHED_ANDESITE : SMOOTH_STONE));

        // Roadbed + markings
        BlockState floor = roadFloor != null ? roadFloor : SMOOTH_STONE;
        if (drawMarkings && !raisedKerb) {
            if (dist < 0.35) floor = YELLOW_CONCRETE;
            else if (Math.abs(dist - (innerHW - (innerHW >= 4.0 ? 0.85 : 0.35))) < 0.38) {
                floor = WHITE_CONCRETE;
            }
        }
        placeSolidNoWater(w, botY, floor);

        // Interior air + horseshoe upper shoulders + optional raised maintenance kerb
        for (int y = botY + 1; y < topY; y++) {
            if (y == topY - 1 && shoulder) {
                placeSolidNoWater(w, y, rib ? POLISHED_ANDESITE : STONE_BRICKS);
            } else if (y == botY + 1 && raisedKerb) {
                placeSolidNoWater(w, y, SMOOTH_STONE);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 2. BOX_UNDERPASS — Cut-and-Cover Concrete Box ─────────

    private static void placeBoxUnderpass(
            ColumnWriter w, double dist, double innerHW, int axialBlock,
            int botY, int topY, BlockState roadFloor, boolean drawMarkings) {
        if (dist > innerHW) {
            for (int y = botY; y <= topY; y++) {
                placeWallSafe(w, y, POLISHED_ANDESITE);
            }
            return;
        }

        // Flat reinforced roof slab with twin strip lights
        double lightLane = innerHW >= 4.0 ? innerHW * 0.5 : 0.0;
        boolean light = Math.floorMod(axialBlock, 6) == 0
            && Math.abs(dist - lightLane) < 0.65;
        placeSolidNoWater(w, topY, light ? SEA_LANTERN : GRAY_CONCRETE);

        // Roadway floor
        BlockState floor = roadFloor != null ? roadFloor : GRAY_CONCRETE;
        if (drawMarkings) {
            if (dist < 0.35) floor = YELLOW_CONCRETE;
            else if (Math.abs(dist - innerHW) < 0.4) floor = WHITE_CONCRETE;
        }
        placeSolidNoWater(w, botY, floor);

        // Wide twin-cell cut-and-cover boxes have central divider piers every 6 blocks
        boolean centerPier = innerHW >= 5.5 && dist < 0.45 && Math.floorMod(axialBlock, 6) == 0;
        for (int y = botY + 1; y < topY; y++) {
            if (centerPier) {
                placeSolidNoWater(w, y, POLISHED_ANDESITE);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 3. UNDERWATER_TUBE — Shield / Immersed Sub-River Tube ─

    private static void placeUnderwaterTube(
            ColumnWriter w, boolean isRail, double dist, double innerHW, int axialBlock,
            int botY, int topY, BlockState roadFloor, boolean drawMarkings) {
        if (dist > innerHW) {
            // Heavy watertight deepslate-brick outer casing, tapered at top/bottom corners
            boolean farOuter = dist > innerHW + 1.0;
            int y0 = farOuter ? botY + 1 : botY;
            int y1 = farOuter ? topY - 1 : topY;
            for (int y = y0; y <= y1; y++) {
                placeWallSafe(w, y, DEEPSLATE_BRICKS);
            }
            return;
        }

        boolean ring = Math.floorMod(axialBlock, 5) == 0;
        boolean light = ring && dist < 0.8;
        placeSolidNoWater(w, topY, light ? SEA_LANTERN : DEEPSLATE_BRICKS);

        if (isRail) {
            placeSolidNoWater(w, botY, DEEPSLATE_BRICKS);
            for (int y = botY + 1; y < topY; y++) {
                if (y == topY - 1 && dist > innerHW - 1.0) {
                    placeSolidNoWater(w, y, SMOOTH_QUARTZ);
                } else if (y == botY + 1 && dist > innerHW - 0.9) {
                    placeSolidNoWater(w, y, SMOOTH_STONE);
                } else if (y == botY + 1 && dist < 1.1) {
                    placeSolidNoWater(w, y, GRAVEL);
                } else if (y == botY + 2 && dist < 0.8) {
                    placeSolidNoWater(w, y, RAIL);
                } else {
                    carveAirPreserveRail(w, y);
                }
            }
            return;
        }

        BlockState floor = roadFloor != null ? roadFloor : SMOOTH_STONE;
        if (drawMarkings) {
            if (dist < 0.35) floor = YELLOW_CONCRETE;
            else if (Math.abs(dist - (innerHW - 0.5)) < 0.38) floor = WHITE_CONCRETE;
        }
        placeSolidNoWater(w, botY, floor);

        // Signature white/quartz tiled inner panels & curved shield haunches (like Blackwall Tunnel)
        boolean upperHaunch = dist > innerHW - 1.05;
        boolean tiledLiner = innerHW >= 3.2 && dist > innerHW - 0.45;
        for (int y = botY + 1; y < topY; y++) {
            if (y == topY - 1 && upperHaunch) {
                placeSolidNoWater(w, y, ring ? POLISHED_ANDESITE : SMOOTH_QUARTZ);
            } else if (tiledLiner && y < topY - 1) {
                placeSolidNoWater(w, y, y == botY + 1 ? SMOOTH_STONE : SMOOTH_QUARTZ);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 4. SUBWAY_TUBE — Circular / Octagonal TBM Metro Bore ──

    private static void placeSubwayTube(
            ColumnWriter w, double dist, double innerHW, int axialBlock,
            int botY, int topY) {
        boolean ringJoint = Math.floorMod(axialBlock, 4) == 0;
        BlockState liner = ringJoint ? STONE_BRICKS : POLISHED_ANDESITE;

        if (dist > innerHW) {
            // Circular octagon: outer ring spans mid-height (botY+1 .. topY-1)
            boolean innerRing = dist <= innerHW + 0.55;
            int y0 = innerRing ? botY : botY + 1;
            int y1 = innerRing ? topY : topY - 1;
            for (int y = y0; y <= y1; y++) {
                placeWallSafe(w, y, liner);
            }
            return;
        }

        // Crown + flush lighting
        boolean light = Math.floorMod(axialBlock, 6) == 0 && dist < 0.75;
        placeSolidNoWater(w, topY, light ? SEA_LANTERN : SMOOTH_STONE);

        // Structural invert slab
        placeSolidNoWater(w, botY, DEEPSLATE_BRICKS);

        boolean haunch = dist > innerHW - 0.95;
        for (int y = botY + 1; y < topY; y++) {
            if (y == topY - 1 && haunch) {
                // Upper curved TBM shoulder
                placeSolidNoWater(w, y, liner);
            } else if (y == botY + 1 && haunch) {
                // Lower curved TBM bench / emergency evacuation ledge
                placeSolidNoWater(w, y, SMOOTH_STONE);
            } else if (y == botY + 1 && dist < 1.05) {
                placeSolidNoWater(w, y, GRAVEL);
            } else if (y == botY + 2 && dist < 0.8) {
                placeSolidNoWater(w, y, RAIL);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 5. RAIL_HORSESHOE — Vaulted Mainline Railway Tunnel ───

    private static void placeRailHorseshoe(
            ColumnWriter w, double dist, double innerHW, int axialBlock,
            int botY, int topY) {
        boolean brickRib = Math.floorMod(axialBlock, 6) == 0;
        if (dist > innerHW) {
            int wallTop = dist > innerHW + 0.65 ? topY - 1 : topY;
            for (int y = botY; y <= wallTop; y++) {
                placeWallSafe(w, y, brickRib ? BRICKS : STONE_BRICKS);
            }
            return;
        }

        boolean light = Math.floorMod(axialBlock, 7) == 0 && dist < 0.75;
        placeSolidNoWater(w, topY, light ? SEA_LANTERN : (brickRib ? BRICKS : STONE_BRICKS));
        placeSolidNoWater(w, botY, SMOOTH_STONE);

        boolean shoulder = dist > innerHW - 1.0;
        for (int y = botY + 1; y < topY; y++) {
            if (y == topY - 1 && shoulder) {
                placeSolidNoWater(w, y, brickRib ? BRICKS : STONE_BRICKS);
            } else if (y == botY + 1 && dist < 1.25) {
                placeSolidNoWater(w, y, GRAVEL);
            } else if (y == botY + 2 && dist < 0.8) {
                placeSolidNoWater(w, y, RAIL);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 6. PEDESTRIAN_SUBWAY — Bright Tiled Concourse ─────────

    private static void placePedestrianSubway(
            ColumnWriter w, boolean isCycleway, double dist, double innerHW, int axialBlock,
            int botY, int topY) {
        if (dist > innerHW) {
            for (int y = botY; y <= topY; y++) {
                placeWallSafe(w, y, SMOOTH_QUARTZ);
            }
            return;
        }

        boolean light = Math.floorMod(axialBlock, 5) == 0 && dist < 0.7;
        placeSolidNoWater(w, topY, light ? GLOWSTONE : WHITE_CONCRETE);

        BlockState floor = isCycleway
            ? RED_CONCRETE
            : (Math.floorMod(axialBlock, 2) == 0 ? POLISHED_DIORITE : STONE_BRICKS);
        placeSolidNoWater(w, botY, floor);

        boolean cove = innerHW >= 2.4 && dist > innerHW - 0.6;
        for (int y = botY + 1; y < topY; y++) {
            if (y == topY - 1 && cove) {
                placeSolidNoWater(w, y, SMOOTH_QUARTZ);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 7. CANAL_TUNNEL — Brick-Vaulted Navigable Boat Bore ───

    private static void placeCanalTunnel(
            ColumnWriter w, double dist, double signedDist, double innerHW, int axialBlock,
            int botY, int topY) {
        if (dist > innerHW) {
            int wallTop = dist > innerHW + 0.65 ? topY - 1 : topY;
            for (int y = botY; y <= wallTop; y++) {
                placeWallSafe(w, y, STONE_BRICKS);
            }
            return;
        }

        // Arched brick crown with lanterns
        boolean light = Math.floorMod(axialBlock, 6) == 0 && dist < 0.75;
        placeSolidNoWater(w, topY, light ? SEA_LANTERN : BRICKS);

        // Sealed masonry trough bed
        placeSolidNoWater(w, botY, STONE_BRICKS);

        // Narrow raised brick towpath along one side when bore is wide enough
        boolean towpath = innerHW >= 2.5 && signedDist > innerHW - 1.0;
        boolean archShoulder = dist > innerHW - 0.95;

        for (int y = botY + 1; y < topY; y++) {
            if (y <= botY + 2) {
                placeSolidNoWater(w, y, towpath ? STONE_BRICKS : WATER);
            } else if (y == topY - 1 && archShoulder) {
                placeSolidNoWater(w, y, BRICKS);
            } else {
                carveAirPreserveRail(w, y);
            }
        }
    }

    // ── 8. OPEN-CUT PORTAL APPROACH & ARCH HEADWALL ───────────

    private static void placePortalApproachColumn(
            ColumnWriter w, boolean isRail, boolean isCycleway,
            double dist, double innerHW,
            int surfaceY, int tTopY, int height,
            int minY, int maxY,
            BlockState roadFloor, boolean drawMarkings) {

        int floorY = Math.max(minY, Math.min(surfaceY, tTopY - height));

        // Retaining side walls + street-level safety parapet
        if (dist > innerHW) {
            for (int y = floorY; y <= Math.min(maxY, surfaceY); y++) {
                placeWallSafe(w, y, STONE_BRICKS);
            }
            if (surfaceY + 1 <= maxY && !w.isOpenBore(surfaceY + 1)) {
                placeSolidNoWater(w, surfaceY + 1, STONE_WALL);
            }
            return;
        }

        // Solid sub-base + sloped carriageway/trackbed
        if (floorY - 1 >= minY) {
            placeSolidNoWater(w, floorY - 1, SMOOTH_STONE);
        }

        if (isRail) {
            placeSolidNoWater(w, floorY, GRAVEL);
            if (dist < 0.8 && floorY + 1 <= maxY) {
                placeSolidNoWater(w, floorY + 1, RAIL);
            }
        } else {
            BlockState floor = isCycleway ? RED_CONCRETE
                : (roadFloor != null ? roadFloor : SMOOTH_STONE);
            if (!isCycleway && drawMarkings) {
                if (dist < 0.35) floor = YELLOW_CONCRETE;
                else if (Math.abs(dist - innerHW) < 0.4) floor = WHITE_CONCRETE;
            }
            placeSolidNoWater(w, floorY, floor);
        }

        // Portal headwall ring right where the roof ducks below ground (tTopY == surfaceY - 2)
        if (tTopY == surfaceY - 2) {
            int clearTop = (innerHW >= 2.2 && dist > innerHW - 0.9) ? tTopY - 1 : tTopY;
            int carveStart = (isRail && dist < 0.8) ? floorY + 2 : floorY + 1;
            for (int y = carveStart; y < clearTop; y++) {
                if (y <= maxY) carveAirPreserveRail(w, y);
            }
            for (int y = Math.max(carveStart, clearTop); y <= Math.min(maxY, surfaceY + 1); y++) {
                placeSolidNoWater(w, y, y == surfaceY + 1 ? POLISHED_ANDESITE : STONE_BRICKS);
            }
            return;
        }

        // Open-sky cut ramp: carve clean air all the way above street level
        int carveStart = (isRail && dist < 0.8) ? floorY + 2 : floorY + 1;
        for (int y = carveStart; y <= Math.min(maxY, surfaceY + 3); y++) {
            carveAirPreserveRail(w, y);
        }
    }

    // ── 9. SUBWAY_STAIRS — Sloped Underground Entrance & Inter-Level Stairwell ──

    public static BlockState makeStairState(Block stairBlock, Direction uphillFacing) {
        Direction dir = (uphillFacing != null && uphillFacing.getAxis().isHorizontal())
            ? uphillFacing : Direction.NORTH;
        return stairBlock.defaultBlockState()
            .setValue(StairBlock.FACING, dir)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
            .setValue(StairBlock.WATERLOGGED, false);
    }

    public static void placeSubwayStairsColumn(
            ColumnWriter w,
            double dist,
            double innerHW,
            int axialBlock,
            int surfaceY,
            int stepFloorY,
            boolean waterAbove) {
        placeSubwayStairsColumn(
            w, dist, innerHW, axialBlock, surfaceY, stepFloorY,
            waterAbove, null, false, false, false);
    }

    public static void placeSubwayStairsColumn(
            ColumnWriter w,
            double dist,
            double innerHW,
            int axialBlock,
            int surfaceY,
            int stepFloorY,
            boolean waterAbove,
            Direction uphillFacing,
            boolean directionalStair,
            boolean escalator,
            boolean allowStepInBore) {
        if (waterAbove || dist > innerHW + 1.0) return;

        int minY = w.minY() + 2;
        int maxY = w.maxY() - 2;
        int floorY = Math.max(minY, Math.min(surfaceY, stepFloorY));
        // 4 full blocks of open air clearance above every step tread (ceiling at floorY + 5)
        int headTopY = floorY + STAIR_AIR_CLEARANCE + 1;
        boolean buried = headTopY < surfaceY;

        if (dist > innerHW) {
            int wallTop = buried ? headTopY : surfaceY;
            BlockState wallMat = escalator ? POLISHED_ANDESITE : SMOOTH_QUARTZ;
            for (int y = floorY; y <= Math.min(maxY, wallTop); y++) {
                placeWallSafe(w, y, wallMat);
            }
            // Waist-high street railing around the open stairwell mouth
            if (!buried && floorY < surfaceY && surfaceY + 1 <= maxY) {
                placeWallSafe(w, surfaceY + 1, escalator ? IRON_BARS : STONE_WALL);
            }
            return;
        }

        // Solid step backing + walkable directional StairBlock or flat landing tread.
        // Always honour placeSolidNoWater (never overwrite an already-carved escalator/tunnel
        // bore or rail below an upper stair/landing).
        if (floorY - 1 >= minY) {
            placeSolidNoWater(w, floorY - 1, STONE_BRICKS);
        }
        BlockState tread;
        if (directionalStair && uphillFacing != null) {
            tread = makeStairState(
                escalator ? Blocks.POLISHED_ANDESITE_STAIRS : Blocks.SMOOTH_QUARTZ_STAIRS,
                uphillFacing);
        } else if (escalator) {
            tread = POLISHED_ANDESITE;
        } else {
            tread = Math.floorMod(axialBlock, 2) == 0 ? SMOOTH_STONE : POLISHED_DIORITE;
        }
        placeFloor(w, floorY, tread);

        int airTop = buried
            ? headTopY - 1
            : Math.min(maxY, Math.max(surfaceY + 3, floorY + STAIR_AIR_CLEARANCE));
        for (int y = floorY + 1; y <= airTop; y++) {
            if (buried && y == airTop && isFloorOfPassageAbove(w, y)) break;
            carveAirPreserveRail(w, y);
        }
        if (buried && headTopY <= maxY) {
            boolean light = Math.floorMod(axialBlock, escalator ? 3 : 5) == 0 && dist < 0.7;
            placeSolidNoWater(w, headTopY,
                light ? (escalator ? SEA_LANTERN : GLOWSTONE) : SMOOTH_QUARTZ);
        }
    }

    /**
     * Places one column of the parallel side return gallery used by short underground
     * U-turn stairwells so foreshortened OSM stairs ({@code 2m-5m} between deep station
     * levels) maintain a walkable {@code 1:1} flight with {@code 4}-block air clearance
     * and return smoothly to the connected upper corridor.
     */
    public static void placeSubwayReturnGalleryColumn(
            ColumnWriter w,
            double signedDist,
            double stairInnerHW,
            int axialBlock,
            int surfaceY,
            int galleryFloorY,
            boolean openCrossoverToMain,
            boolean escalator,
            boolean waterAbove) {
        double divOuter = stairInnerHW + 0.85;
        double galOuter = divOuter + 2.1;
        if (waterAbove || signedDist < -stairInnerHW - 0.95 || signedDist > galOuter + 0.95) {
            return;
        }
        int minY = w.minY() + 2;
        int maxY = w.maxY() - 2;
        int floorY = Math.max(minY, Math.min(surfaceY - STAIR_AIR_CLEARANCE - 2, galleryFloorY));
        int headTopY = floorY + STAIR_AIR_CLEARANCE + 1;
        BlockState wallMat = escalator ? POLISHED_ANDESITE : SMOOTH_QUARTZ;

        boolean inOpenSpan = openCrossoverToMain
            ? (signedDist >= -stairInnerHW && signedDist <= galOuter)
            : (signedDist >= divOuter && signedDist <= galOuter);

        if (!inOpenSpan) {
            // Outer retaining wall or central divider wall between stair lane and return lane
            boolean isWallBand = openCrossoverToMain
                ? (signedDist < -stairInnerHW || signedDist > galOuter)
                : ((signedDist > stairInnerHW && signedDist < divOuter) || signedDist > galOuter);
            if (isWallBand) {
                for (int y = floorY; y <= Math.min(maxY, headTopY); y++) {
                    placeWallSafe(w, y, wallMat);
                }
            }
            return;
        }

        if (floorY - 1 >= minY) {
            placeSolidNoWater(w, floorY - 1, STONE_BRICKS);
        }
        BlockState floor = escalator
            ? POLISHED_ANDESITE
            : (Math.floorMod(axialBlock, 2) == 0 ? POLISHED_DIORITE : SMOOTH_STONE);
        placeFloor(w, floorY, floor);

        for (int y = floorY + 1; y < headTopY && y <= maxY; y++) {
            if (y == headTopY - 1 && isFloorOfPassageAbove(w, y)) break;
            carveAirPreserveRail(w, y);
        }
        if (headTopY <= maxY) {
            double galCenter = divOuter + 1.05;
            boolean light = Math.floorMod(axialBlock, 4) == 0
                && Math.abs(signedDist - galCenter) < 0.75;
            placeSolidNoWater(w, headTopY,
                light ? (escalator ? SEA_LANTERN : GLOWSTONE) : SMOOTH_QUARTZ);
        }
    }

    // ── 10. AVALANCHE_GALLERY — Mountain Rock-Shed Colonnade ──

    public static void placeAvalancheGalleryOverlay(
            ColumnWriter w,
            double dist,
            double signedDist,
            double innerHW,
            int axialBlock,
            int surfaceY,
            boolean upslopeOnPositiveSide,
            boolean isRail) {
        if (dist > innerHW + 1.1) return;
        int maxY = w.maxY() - 2;
        int roofY = surfaceY + 5;
        if (roofY > maxY) return;

        // Heavy protective concrete roof slab over carriageway + walls
        boolean light = Math.floorMod(axialBlock, 7) == 0 && dist < 0.75;
        placeSolidNoWater(w, roofY, light ? SEA_LANTERN : SMOOTH_STONE);

        if (dist > innerHW) {
            boolean onUpslopeWall = upslopeOnPositiveSide ? (signedDist >= 0) : (signedDist < 0);
            if (onUpslopeWall) {
                // Solid mountain-side retaining wall
                for (int y = surfaceY + 1; y < roofY; y++) {
                    placeSolidNoWater(w, y, STONE_BRICKS);
                }
            } else {
                // Open valley-side colonnade: pillars every 4 blocks + low parapet between
                boolean pillar = Math.floorMod(axialBlock, 4) == 0;
                if (pillar) {
                    for (int y = surfaceY + 1; y < roofY; y++) {
                        placeSolidNoWater(w, y, POLISHED_ANDESITE);
                    }
                } else {
                    placeSolidNoWater(w, surfaceY + 1, STONE_WALL);
                    for (int y = surfaceY + 2; y < roofY; y++) {
                        carveAirInternal(w, y, false);
                    }
                }
            }
            return;
        }

        // Clear gallery interior above road/rail surface
        int fromY = isRail ? surfaceY + 2 : surfaceY + 1;
        for (int y = fromY; y < roofY; y++) {
            carveAirInternal(w, y, false);
        }
    }

    // ── LOW-LEVEL SAFE WRITERS ────────────────────────────────

    private static void placeWallSafe(ColumnWriter w, int y, BlockState wallState) {
        if (y < w.minY() || y > w.maxY()) return;
        if (w.isWater(y) || w.isOpenBore(y)) return;
        w.set(y, wallState);
    }

    /** True when {@code y} is solid and right below the open space of another passage in this column. */
    private static boolean isFloorOfPassageAbove(ColumnWriter w, int y) {
        return !w.isCarvedBore(y) && w.isCarvedBore(y + 1) && !w.get(y).isAir();
    }

    /**
     * Floor of a stair or gallery. It may take the top block of the open space below it when three
     * free blocks remain there: passages half a floor apart otherwise lose their floor to the
     * headroom of the one below.
     */
    private static void placeFloor(ColumnWriter w, int y, BlockState state) {
        if (y - 3 >= w.minY() && w.isCarvedBore(y) && !w.isCarvedBore(y + 1)
                && w.isCarvedBore(y - 1) && w.isCarvedBore(y - 2) && w.isCarvedBore(y - 3)
                && !w.isWater(y) && !w.get(y).is(Blocks.RAIL)) {
            w.set(y, state);
            return;
        }
        placeSolidNoWater(w, y, state);
    }

    private static void placeSolidNoWater(ColumnWriter w, int y, BlockState state) {
        if (y < w.minY() || y > w.maxY()) return;
        if (w.isWater(y)) return;
        if (state == RAIL) {
            // Never place a floating rail block over air or water
            if (y - 1 < w.minY()) return;
            BlockState below = w.get(y - 1);
            if (below.isAir() || w.isWater(y - 1)) return;
            w.set(y, RAIL);
            w.markOpenBore(y);
            return;
        }
        // Never overwrite an existing rail or intrude into an already-carved tunnel bore
        if (w.get(y).is(Blocks.RAIL) || w.isCarvedBore(y)) return;
        // Prevent gravity-falling gravel ballast if natural cave air is directly underneath
        if (state == GRAVEL && y - 1 >= w.minY() && w.get(y - 1).isAir()) {
            w.set(y, SMOOTH_STONE);
            return;
        }
        w.set(y, state);
    }

    private static void carveAirPreserveRail(ColumnWriter w, int y) {
        carveAirInternal(w, y, true);
    }

    private static void carveAirInternal(ColumnWriter w, int y, boolean markBore) {
        if (y < w.minY() || y > w.maxY()) return;
        if (w.isWater(y)) return;
        if (w.get(y).is(Blocks.RAIL)) {
            if (markBore) w.markOpenBore(y);
            return;
        }
        // Never undercut an adjacent track's rail, or the gravel ballast directly under a rail
        // (e.g. twin-track bores 1 Y apart). Loose gravel with no rail above is dug out.
        if (y + 1 <= w.maxY()) {
            BlockState above = w.get(y + 1);
            if (above.is(Blocks.RAIL)) {
                return;
            }
            if (above.is(Blocks.GRAVEL) && y + 2 <= w.maxY() && w.get(y + 2).is(Blocks.RAIL)) {
                return;
            }
        }
        w.set(y, AIR);
        if (markBore) w.markOpenBore(y);
    }
}
