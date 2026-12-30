package net.buildtheearth.terraplusplus.generator.osm;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.StairsShape;

/**
 * Surface helpers kept after the underground removal (option 1, 2026-12-14):
 * the avalanche-gallery cover for roads and rail on slopes, and the stair-block helper
 * used by surface steps. Moved unchanged from the removed tunnel code (formerly {@code TunnelGeometry}).
 */
public final class SurfaceCovers {

    private static final BlockState
        AIR               = Blocks.AIR.defaultBlockState(),
        STONE_BRICKS      = Blocks.STONE_BRICKS.defaultBlockState(),
        SMOOTH_STONE      = Blocks.SMOOTH_STONE.defaultBlockState(),
        POLISHED_ANDESITE = Blocks.POLISHED_ANDESITE.defaultBlockState(),
        SMOOTH_QUARTZ     = Blocks.SMOOTH_QUARTZ.defaultBlockState(),
        GRAVEL            = Blocks.GRAVEL.defaultBlockState(),
        RAIL              = Blocks.RAIL.defaultBlockState(),
        SEA_LANTERN       = Blocks.SEA_LANTERN.defaultBlockState(),
        GLOWSTONE         = Blocks.GLOWSTONE.defaultBlockState(),
        STONE_WALL        = Blocks.STONE_BRICK_WALL.defaultBlockState();

    /** Open-air clearance (blocks) above outdoor steps. */
    public static final int STAIR_AIR_CLEARANCE = 4;

    private SurfaceCovers() {}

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

        /** Records {@code y} as engineered open headroom carved in this column. */
        default void markOpenBore(int y) {}

        /** Returns {@code true} if an earlier pass in this column carved {@code y} as open headroom. */
        default boolean isCarvedBore(int y) {
            return false;
        }
    }

    public static BlockState makeStairState(Block stairBlock, Direction uphillFacing) {
        Direction dir = (uphillFacing != null && uphillFacing.getAxis().isHorizontal())
            ? uphillFacing : Direction.NORTH;
        return stairBlock.defaultBlockState()
            .setValue(StairBlock.FACING, dir)
            .setValue(StairBlock.HALF, Half.BOTTOM)
            .setValue(StairBlock.SHAPE, StairsShape.STRAIGHT)
            .setValue(StairBlock.WATERLOGGED, false);
    }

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
                        carveAir(w, y);
                    }
                }
            }
            return;
        }

        // Clear gallery interior above road/rail surface
        int fromY = isRail ? surfaceY + 2 : surfaceY + 1;
        for (int y = fromY; y < roofY; y++) {
            carveAir(w, y);
        }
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
        // Never overwrite an existing rail or intrude into an already-carved bore
        if (w.get(y).is(Blocks.RAIL) || w.isCarvedBore(y)) return;
        // Prevent gravity-falling gravel ballast if natural cave air is directly underneath
        if (state == GRAVEL && y - 1 >= w.minY() && w.get(y - 1).isAir()) {
            w.set(y, SMOOTH_STONE);
            return;
        }
        w.set(y, state);
    }

    private static void carveAir(ColumnWriter w, int y) {
        if (y < w.minY() || y > w.maxY()) return;
        if (w.isWater(y)) return;
        if (w.get(y).is(Blocks.RAIL)) return;
        // Never undercut an adjacent track's rail, or the gravel ballast directly under a rail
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
    }
}
