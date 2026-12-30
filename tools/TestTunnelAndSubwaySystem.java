import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.TerraDensityFunctions;
import net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmBlockMappingRegistry;
import net.buildtheearth.terraplusplus.generator.osm.OsmLayerRules;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureGenerator;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmNode;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.TunnelShape;
import net.buildtheearth.terraplusplus.generator.osm.TunnelGeometry;
import net.buildtheearth.terraplusplus.util.TerraCachePaths;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.TickContainerAccess;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Comprehensive verification suite for OSM Key:layer + Key:level + Key:tunnel
 * and all 10 3D TunnelGeometry cross-sections, stacking stability, mountain
 * straight-bore profiles, underwater tubes, subway stairs, canal tunnels,
 * avalanche galleries, and New World (46) regressions.
 */
public class TestTunnelAndSubwaySystem {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + name + "]: " + detail);
        }
    }

    /**
     * Regression for endpoint planning on warm disk caches: a tile file must be
     * parsed into memory before areTilesLoaded() reports success, because the
     * following getStructuresForChunk() endpoint query is intentionally cache-only.
     */
    private static void runDiskOnlyEndpointTileRegression() {
        final double lat = 37.12345;
        final double lon = -122.45678;
        final long osmId = 9_876_543_210_123L;
        int latTile = (int) Math.floor(lat / 0.01);
        int lonTile = (int) Math.floor(lon / 0.01);
        long key = ((long) latTile << 32) | (lonTile & 0xFFFFFFFFL);

        Path tileFile = null;
        byte[] previousFile = null;
        boolean hadPreviousFile = false;
        OsmStructureIndex index = null;
        try {
            Path diskDir = TerraCachePaths.dir("osm_structures_v6");
            Files.createDirectories(diskDir);
            tileFile = diskDir.resolve(Long.toHexString(key) + ".json");
            if (Files.exists(tileFile)) {
                previousFile = Files.readAllBytes(tileFile);
                hadPreviousFile = true;
            }

            String json = "{\"elements\":[{\"type\":\"way\",\"id\":" + osmId
                + ",\"nodes\":[101,102],\"geometry\":["
                + "{\"lat\":" + lat + ",\"lon\":" + (lon - 0.00001) + "},"
                + "{\"lat\":" + lat + ",\"lon\":" + (lon + 0.00001) + "}],"
                + "\"tags\":{\"highway\":\"footway\",\"tunnel\":\"yes\","
                + "\"name\":\"disk endpoint regression\"}}]}";
            Files.writeString(tileFile, json, StandardCharsets.UTF_8);

            index = new OsmStructureIndex();
            boolean loaded = index.areTilesLoaded(lat, lat, lon, lon);
            List<OsmStructure> found = index.getStructuresForChunk(
                lat - 0.00002, lat + 0.00002,
                lon - 0.00002, lon + 0.00002,
                TerraWorldConfig.DEFAULT);
            boolean endpointTunnelRecovered = found.stream().anyMatch(
                s -> s.osmId == osmId && s.tunnel
                    && s.tunnelShape == TunnelShape.PEDESTRIAN_SUBWAY);
            check("Disk-only OSM tunnel tile is hydrated before endpoint lookup",
                loaded && endpointTunnelRecovered,
                "loaded=" + loaded + " recovered=" + endpointTunnelRecovered
                    + " structures=" + found.size());
        } catch (Exception e) {
            check("Disk-only OSM tunnel tile is hydrated before endpoint lookup",
                false, e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (index != null) index.shutdown();
            if (tileFile != null) {
                try {
                    if (hadPreviousFile) {
                        Files.write(tileFile, previousFile);
                    } else {
                        Files.deleteIfExists(tileFile);
                    }
                } catch (Exception e) {
                    System.err.println("Could not restore OSM regression cache file: "
                        + e.getMessage());
                }
            }
        }
    }

    private static final class GridColumn implements TunnelGeometry.ColumnWriter {
        final Map<Integer, BlockState> col = new HashMap<>();
        final Set<Integer> carvedBore = new HashSet<>();

        GridColumn(int groundTopY, int waterTopY) {
            for (int y = -64; y <= groundTopY; y++) {
                col.put(y, Blocks.STONE.defaultBlockState());
            }
            for (int y = groundTopY + 1; y <= waterTopY; y++) {
                col.put(y, Blocks.WATER.defaultBlockState());
            }
        }

        @Override
        public void set(int y, BlockState state) {
            col.put(y, state);
        }

        @Override
        public BlockState get(int y) {
            return col.getOrDefault(y, Blocks.AIR.defaultBlockState());
        }

        @Override
        public int minY() {
            return -64;
        }

        @Override
        public int maxY() {
            return 2032;
        }

        @Override
        public void markOpenBore(int y) {
            carvedBore.add(y);
        }

        @Override
        public boolean isCarvedBore(int y) {
            return carvedBore.contains(y);
        }
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // -- 1. Key:level parser tests --
        double[] bSimple = OsmLayerRules.parseLevelBounds("-2");
        check("level -2 bounds", bSimple != null && bSimple[0] == -2.0 && bSimple[1] == -2.0,
            Arrays.toString(bSimple));
        check("level -2 purely subterranean", OsmLayerRules.isPurelySubterraneanLevel("-2"), "-2");

        // Bank Station way 256573106 fractional mezzanine level=-0.8!
        double[] bBank = OsmLayerRules.parseLevelBounds("-0.8");
        check("level -0.8 purely subterranean",
            OsmLayerRules.isPurelySubterraneanLevel("-0.8")
                && bBank != null && Math.abs(bBank[0] + 0.8) < 1e-6,
            Arrays.toString(bBank));

        // Semicolon list spanning street to B1: level=-1;0
        double[] bStairs = OsmLayerRules.parseLevelBounds("-1;0");
        check("level -1;0 spans ground to underground",
            OsmLayerRules.spansGroundToUnderground("-1;0")
                && bStairs != null && bStairs[0] == -1.0 && bStairs[1] == 0.0,
            Arrays.toString(bStairs));
        check("level -1;0 NOT purely subterranean",
            !OsmLayerRules.isPurelySubterraneanLevel("-1;0"), "-1;0");

        // Multi-basement semicolon list: level=-3;-2
        check("level -3;-2 purely subterranean",
            OsmLayerRules.isPurelySubterraneanLevel("-3;-2"), "-3;-2");

        // Hyphenated skyscraper elevator shaft: level=-2-32
        double[] bElev = OsmLayerRules.parseLevelBounds("-2-32");
        check("level -2-32 min/max",
            bElev != null && bElev[0] == -2.0 && bElev[1] == 32.0
                && OsmLayerRules.spansGroundToUnderground("-2-32"),
            Arrays.toString(bElev));

        // Negative-to-negative hyphen range: level=-3--1
        double[] bNegRange = OsmLayerRules.parseLevelBounds("-3--1");
        check("level -3--1 purely subterranean",
            OsmLayerRules.isPurelySubterraneanLevel("-3--1")
                && bNegRange != null && bNegRange[0] == -3.0 && bNegRange[1] == -1.0,
            Arrays.toString(bNegRange));

        // Upper indoor floor: indoor=room, level=1
        check("indoor=room level=1 upper indoor",
            OsmLayerRules.isUpperIndoorLevel("room", "1"), "indoor=room, level=1");
        check("non-numeric B1 ignored",
            OsmLayerRules.parseLevelBounds("B1") == null, "B1");

        // Effective tunnel level unification
        check("effectiveTunnelLevel layer=-1, level=-3 -> 1 (layer priority)",
            OsmLayerRules.effectiveTunnelLevel(-1, "-3") == 1,
            "got " + OsmLayerRules.effectiveTunnelLevel(-1, "-3"));
        check("effectiveTunnelLevel layer=0, level=-3 -> 3",
            OsmLayerRules.effectiveTunnelLevel(0, "-3") == 3,
            "got " + OsmLayerRules.effectiveTunnelLevel(0, "-3"));
        check("effectiveTunnelLevel layer=0, level=-0.8 -> 1",
            OsmLayerRules.effectiveTunnelLevel(0, "-0.8") == 1,
            "got " + OsmLayerRules.effectiveTunnelLevel(0, "-0.8"));
        check("effectiveTunnelLevel layer=-5, null -> 5",
            OsmLayerRules.effectiveTunnelLevel(-5, null) == 5,
            "got " + OsmLayerRules.effectiveTunnelLevel(-5, null));

        // -- 2. New World (46) exact forensic regressions --
        // Bank Station way 256573106: building=yes, tunnel=yes, indoor=corridor, level=-0.8, NO layer=*!
        check("Bank way 256573106 underground building",
            OsmLayerRules.isUndergroundBuilding("yes", null, "yes", "corridor", "-0.8", 0),
            "should suppress surface shell");

        // Multi-storey office tower that mentions basement level=-1 -> MUST STAY ABOVE GROUND!
        check("12-storey building with level=-1 stays above ground",
            !OsmLayerRules.isUndergroundBuilding("commercial", null, null, null, "-1", 12),
            "must NOT suppress skyscraper");

        // Bank Station 22 indoor walls: barrier=wall, indoor=yes, level=-1 (no layer)
        check("Bank underground indoor wall suppressed (level=-1)",
            OsmLayerRules.isUndergroundNonBuildingFeature(null, null, null, "yes", "-1", 0),
            "must suppress surface stone_brick_wall");
        check("Bank underground indoor wall suppressed (indoor=yes, layer=-3)",
            OsmLayerRules.isUndergroundNonBuildingFeature(null, null, null, "yes", null, -3),
            "must suppress surface stone_brick_wall");

        // Subway entrance stairs: highway=steps, level=-1;0
        check("Subway stairs level=-1;0 detected",
            OsmLayerRules.isSubwayStairs("steps", null, null, null, null, "-1;0", 0),
            "must classify as subway stairs");
        check("Normal garden steps NOT subway stairs",
            !OsmLayerRules.isSubwayStairs("steps", null, null, null, null, null, 0),
            "garden steps must stay surface");

        // Canal tunnel vs culvert/flooded
        check("Navigable canal tunnel=yes",
            OsmLayerRules.isNavigableCanalTunnel("canal", "yes", null), "canal tunnel=yes");
        check("Navigable canal tunnel=canal",
            OsmLayerRules.isNavigableCanalTunnel("canal", "canal", null), "canal tunnel=canal");
        check("Canal culvert excluded",
            !OsmLayerRules.isNavigableCanalTunnel("canal", "culvert", null), "culvert");
        check("Flooded duct excluded",
            !OsmLayerRules.isNavigableCanalTunnel("canal", "flooded", null), "flooded");

        // -- 3. All 10 TunnelShape classifications --
        check("Shape: SUBWAY_TUBE",
            OsmLayerRules.resolveTunnelShape(
                StructureType.RAILWAY, "subway", true, false,
                "yes", null, null, null, null, null, -2, 300.0) == TunnelShape.SUBWAY_TUBE,
            "SUBWAY_TUBE");
        check("Shape: RAIL_HORSESHOE",
            OsmLayerRules.resolveTunnelShape(
                StructureType.RAILWAY, "rail", true, false,
                "yes", null, null, null, null, null, -1, 500.0) == TunnelShape.RAIL_HORSESHOE,
            "RAIL_HORSESHOE");
        check("Shape: ARCHED_ROAD",
            OsmLayerRules.resolveTunnelShape(
                StructureType.ROAD, "primary", true, false,
                "yes", null, null, null, null, null, -1, 200.0) == TunnelShape.ARCHED_ROAD,
            "ARCHED_ROAD");
        check("Shape: BOX_UNDERPASS",
            OsmLayerRules.resolveTunnelShape(
                StructureType.ROAD, "residential", true, false,
                "yes", null, null, null, null, null, -1, 35.0) == TunnelShape.BOX_UNDERPASS,
            "BOX_UNDERPASS");
        check("Shape: UNDERWATER_TUBE",
            OsmLayerRules.resolveTunnelShape(
                StructureType.ROAD, "primary", true, false,
                "yes", null, null, "underwater", null, null, -1, 400.0) == TunnelShape.UNDERWATER_TUBE,
            "UNDERWATER_TUBE");
        check("Shape: PEDESTRIAN_SUBWAY",
            OsmLayerRules.resolveTunnelShape(
                StructureType.FOOTWAY, "footway", true, false,
                "yes", null, null, null, "corridor", "-1", -1, 40.0) == TunnelShape.PEDESTRIAN_SUBWAY,
            "PEDESTRIAN_SUBWAY");
        check("Shape: SUBWAY_STAIRS",
            OsmLayerRules.resolveTunnelShape(
                StructureType.FOOTWAY, "steps", true, false,
                "yes", null, null, null, "yes", "-1;0", -1, 12.0) == TunnelShape.SUBWAY_STAIRS,
            "SUBWAY_STAIRS");
        check("Shape: CANAL_TUNNEL",
            OsmLayerRules.resolveTunnelShape(
                StructureType.CANAL_TUNNEL, "canal", true, false,
                "yes", null, null, null, null, null, -1, 800.0) == TunnelShape.CANAL_TUNNEL,
            "CANAL_TUNNEL");
        check("Shape: AVALANCHE_GALLERY",
            OsmLayerRules.resolveTunnelShape(
                StructureType.ROAD, "secondary", false, true,
                "avalanche_protector", null, null, null, null, null, 0, 150.0) == TunnelShape.AVALANCHE_GALLERY,
            "AVALANCHE_GALLERY");
        check("Shape: BUILDING_PASSAGE",
            OsmLayerRules.resolveTunnelShape(
                StructureType.FOOTWAY, "service", false, true,
                "building_passage", null, null, null, null, null, 0, 25.0) == TunnelShape.BUILDING_PASSAGE,
            "BUILDING_PASSAGE");

        // -- 4. Mountain Straight-Bore vs Stacked Station Formula --
        // Mountain: portals at Y=120 and Y=124 (chord=122), peak overhead at Y=260!
        int mtnRef = TunnelGeometry.computeReferenceSurfaceY(260, 122);
        check("Mountain straight bore ignores 260m peak",
            mtnRef == 132,
            "expected 132 (chord+10), got " + mtnRef);
        int mtnTopY = mtnRef - TunnelGeometry.BASE_DEPTH;
        check("Mountain straight bore crown tTopY=124",
            mtnTopY == 124,
            "expected 124, got " + mtnTopY);

        // Flat city station (surface=74, chord=74): stacked levels 1..5!
        GridColumn stackCol = new GridColumn(74, 60);
        int prevBottom = 74;
        for (int lvl = 1; lvl <= 5; lvl++) {
            int refY = TunnelGeometry.computeReferenceSurfaceY(74, 74);
            int depth = TunnelGeometry.BASE_DEPTH + (lvl - 1) * TunnelGeometry.LEVEL_STRIDE;
            int tTopY = refY - depth;
            TunnelShape shape = (lvl == 1) ? TunnelShape.PEDESTRIAN_SUBWAY : TunnelShape.SUBWAY_TUBE;
            int h = TunnelGeometry.boreHeightFor(shape);
            int tFloorY = tTopY - h;
            int solidGapAbove = prevBottom - tTopY - 1;
            check("Stack level " + lvl + " non-overlapping solid gap >= 2",
                tTopY < prevBottom && solidGapAbove >= 2,
                "lvl=" + lvl + " tTopY=" + tTopY + " tFloorY=" + tFloorY + " prevBottom=" + prevBottom);
            TunnelGeometry.placeBuriedOrPortalColumn(
                stackCol, shape, lvl > 1, false,
                0.0, 0.0, 2.5, 10, 74, tTopY,
                false, false, Blocks.GRAY_CONCRETE.defaultBlockState(), false);
            prevBottom = tFloorY;
        }
        // Verify all 5 stacked bores STILL have intact air/lighting interiors after carving all 5!
        for (int lvl = 1; lvl <= 5; lvl++) {
            int depth = TunnelGeometry.BASE_DEPTH + (lvl - 1) * TunnelGeometry.LEVEL_STRIDE;
            int tTopY = 74 - depth;
            BlockState midAir = stackCol.get(tTopY - 2);
            check("Stack level " + lvl + " interior air survived all 5 bores",
                midAir.isAir() || midAir.is(Blocks.SEA_LANTERN) || midAir.is(Blocks.GLOWSTONE),
                "lvl=" + lvl + " block at tTopY-2=" + midAir);
        }

        // -- 5. Underwater Tube, Canal Tunnel, Subway Stairs & Avalanche Gallery --
        // Riverbed at Y=55, river water Y=56..63: underwater bore MUST NOT touch water!
        GridColumn riverCol = new GridColumn(55, 63);
        int riverTopY = 55 - TunnelGeometry.BASE_DEPTH;
        TunnelGeometry.placeBuriedOrPortalColumn(
            riverCol, TunnelShape.ARCHED_ROAD, false, false,
            0.0, 0.0, 3.0, 8, 55, riverTopY,
            true, true, Blocks.GRAY_CONCRETE.defaultBlockState(), true);
        boolean waterIntact = true;
        for (int y = 56; y <= 63; y++) {
            if (!riverCol.get(y).is(Blocks.WATER)) waterIntact = false;
        }
        check("Underwater tube leaves 100% of river water intact", waterIntact,
            "riverTopY=" + riverTopY);
        check("Underwater tube has reinforced deepslate_bricks outer shell",
            riverCol.get(riverTopY + 1).is(Blocks.DEEPSLATE_BRICKS)
                || riverCol.get(riverTopY).is(Blocks.DEEPSLATE_BRICKS)
                || riverCol.get(riverTopY).is(Blocks.SEA_LANTERN),
            "crown=" + riverCol.get(riverTopY + 1) + " / " + riverCol.get(riverTopY));

        // Canal tunnel: center (signedDist=0) has 2-block WATER channel + air headroom,
        // right side (signedDist=+2.4 on innerHW=3.2) has raised stone_bricks towpath!
        GridColumn canalCenter = new GridColumn(80, 60);
        GridColumn canalTowpath = new GridColumn(80, 60);
        int canalTopY = 80 - TunnelGeometry.BASE_DEPTH;
        int canalFloorY = canalTopY - TunnelGeometry.boreHeightFor(TunnelShape.CANAL_TUNNEL);
        TunnelGeometry.placeBuriedOrPortalColumn(
            canalCenter, TunnelShape.CANAL_TUNNEL, false, false,
            0.0, 0.0, 3.2, 4, 80, canalTopY,
            false, false, Blocks.WATER.defaultBlockState(), false);
        TunnelGeometry.placeBuriedOrPortalColumn(
            canalTowpath, TunnelShape.CANAL_TUNNEL, false, false,
            2.4, 2.4, 3.2, 4, 80, canalTopY,
            false, false, Blocks.WATER.defaultBlockState(), false);
        check("Canal tunnel center has 2-block navigable water channel + air",
            canalCenter.get(canalFloorY + 1).is(Blocks.WATER)
                && canalCenter.get(canalFloorY + 2).is(Blocks.WATER)
                && canalCenter.get(canalFloorY + 3).isAir(),
            "y+1=" + canalCenter.get(canalFloorY + 1)
                + " y+2=" + canalCenter.get(canalFloorY + 2)
                + " y+3=" + canalCenter.get(canalFloorY + 3));
        check("Canal tunnel side has raised stone brick towpath",
            canalTowpath.get(canalFloorY + 2).is(Blocks.STONE_BRICKS)
                && canalTowpath.get(canalFloorY + 3).isAir(),
            "towpath y+2=" + canalTowpath.get(canalFloorY + 2));

        // Subway stairs: walkable directional/solid tread + 4-block air headroom (user spec: 4 blocks, not 3)
        GridColumn stairCol = new GridColumn(70, 50);
        TunnelGeometry.placeSubwayStairsColumn(stairCol, 0.0, 1.5, 4, 70, 62, false);
        check("Subway stairs buried shaft has solid tread + 4-block air headroom (y63..y66) + ceiling at y67",
            !stairCol.get(62).isAir()
                && stairCol.get(63).isAir()
                && stairCol.get(64).isAir()
                && stairCol.get(65).isAir()
                && stairCol.get(66).isAir()
                && !stairCol.get(67).isAir(),
            "y62=" + stairCol.get(62) + " y63..66=" + stairCol.get(63) + "," + stairCol.get(66)
                + " y67=" + stairCol.get(67));

        // Avalanche gallery: upslope (+signedDist when upslopeOnPositiveSide=true) solid wall,
        // valley side (-signedDist between pillars axialBlock=2) open window!
        GridColumn galleryUpslope = new GridColumn(110, 60);
        GridColumn galleryValleyWindow = new GridColumn(110, 60);
        TunnelGeometry.placeAvalancheGalleryOverlay(
            galleryUpslope, 3.5, 3.5, 3.0, 2, 110, true, false);
        TunnelGeometry.placeAvalancheGalleryOverlay(
            galleryValleyWindow, 3.5, -3.5, 3.0, 2, 110, true, false);
        check("Avalanche gallery upslope wall solid, valley colonnade window open, roof solid",
            !galleryUpslope.get(112).isAir()
                && galleryValleyWindow.get(112).isAir()
                && !galleryValleyWindow.get(115).isAir(),
            "upslope=" + galleryUpslope.get(112)
                + " valley=" + galleryValleyWindow.get(112)
                + " roof=" + galleryValleyWindow.get(115));

        // -- 6. New World (47) Edge-Case Regressions (E1, E2, E3) --

        // (E1) Blackwall north riverbank chunk-seam step:
        // South chunk (cz=-337998) has Thames riverbed Y=42 at lz=8 and Y=55 at lz=14, bank Y=69 at lz=15.
        // North chunk (cz=-337997) is 100% dry bank Y=69 inside its own [0..15]x[0..15] grid!
        // With H=20 cross-chunk halo, |surfSouth(lz=15) - surfNorth(lz=0)| MUST be <= 1 (no +7 cliff jump!).
        int H = 20;
        int span = 16 + 2 * H;
        // Global Z coordinate: 0..15 = south chunk, 16..31 = north chunk
        java.util.function.IntUnaryOperator globalRawDatum = gz -> {
            if (gz <= 8) return 42;
            if (gz <= 14) return 55;
            return 69;
        };
        boolean[][] valid16 = new boolean[16][16];
        int[][] rawSouth = new int[16][16], surfSouth = new int[16][16];
        int[][] rawNorth = new int[16][16], surfNorth = new int[16][16];
        int[][] haloSouth = new int[span][span], haloNorth = new int[span][span];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                valid16[x][z] = true;
                rawSouth[x][z] = globalRawDatum.applyAsInt(z);
                rawNorth[x][z] = globalRawDatum.applyAsInt(16 + z);
            }
        }
        for (int gx = -H; gx < 16 + H; gx++) {
            for (int gz = -H; gz < 16 + H; gz++) {
                haloSouth[gx + H][gz + H] = globalRawDatum.applyAsInt(gz);
                haloNorth[gx + H][gz + H] = globalRawDatum.applyAsInt(16 + gz);
            }
        }
        OsmStructureGenerator.applyHaloLipschitzEnvelope(H, haloSouth, rawSouth, valid16, surfSouth);
        OsmStructureGenerator.applyHaloLipschitzEnvelope(H, haloNorth, rawNorth, valid16, surfNorth);
        int seamDelta = Math.abs(surfNorth[8][0] - surfSouth[8][15]);
        check("E1 Blackwall chunk-seam 1-Lipschitz continuity across 16x16 border",
            seamDelta <= 1 && surfSouth[8][15] == 49 && surfNorth[8][0] == 50,
            "south[15]=" + surfSouth[8][15] + " north[0]=" + surfNorth[8][0] + " delta=" + seamDelta);

        // Verify smooth 1-Lipschitz step across ALL 32 blocks spanning both chunks
        boolean allSeamStepsSmooth = true;
        int prevDatum = surfSouth[8][0];
        for (int z = 1; z < 32; z++) {
            int curDatum = (z < 16) ? surfSouth[8][z] : surfNorth[8][z - 16];
            if (Math.abs(curDatum - prevDatum) > 1) allSeamStepsSmooth = false;
            prevDatum = curDatum;
        }
        check("E1 32-block cross-chunk riverbank ramp has max step <= 1 everywhere",
            allSeamStepsSmooth, "endDatum=" + prevDatum);

        // (E2a) Ulmbergtunnel crossing-chord clearance:
        // Shallower layer=-1 footway has floor=474 (crown=478); deeper layer=-2 road had unadjusted crown=476.
        // clampCrossLayerCrownY clamps deeper crown to 472 at gap=0m, ramping 1:1 back to 476 by gap=4m!
        int ulmClamped0 = OsmStructureGenerator.clampCrossLayerCrownY(476, 474, 0.0);
        int ulmClamped2 = OsmStructureGenerator.clampCrossLayerCrownY(476, 474, 2.0);
        int ulmClamped4 = OsmStructureGenerator.clampCrossLayerCrownY(476, 474, 4.0);
        check("E2a Ulmbergtunnel cross-layer 1-Lipschitz crown clamp",
            ulmClamped0 == 472 && ulmClamped2 == 474 && ulmClamped4 == 476,
            "g0=" + ulmClamped0 + " g2=" + ulmClamped2 + " g4=" + ulmClamped4);

        GridColumn ulmCrossingCol = new GridColumn(493, 400);
        // Shallower layer=-1 PEDESTRIAN_SUBWAY placed first (crown=478, floor=474, air=475..477)
        TunnelGeometry.placeBuriedOrPortalColumn(
            ulmCrossingCol, TunnelShape.PEDESTRIAN_SUBWAY, false, false,
            0.0, 0.0, 2.0, 4, 486, 478,
            false, false, Blocks.STONE_BRICKS.defaultBlockState(), false);
        // Deeper layer=-2 ARCHED_ROAD placed second with clamped crown=472 (floor=467, air=468..471)
        TunnelGeometry.placeBuriedOrPortalColumn(
            ulmCrossingCol, TunnelShape.ARCHED_ROAD, false, false,
            0.0, 0.0, 4.0, 4, 492, ulmClamped0,
            false, false, Blocks.BLACK_CONCRETE.defaultBlockState(), true);
        check("E2a Ulmbergtunnel crossing has intact upper bore (475..477), rock divider (473), and 4-block lower bore (468..471)",
            !ulmCrossingCol.get(474).isAir()
                && ulmCrossingCol.get(475).isAir() && ulmCrossingCol.get(477).isAir()
                && !ulmCrossingCol.get(473).isAir() && !ulmCrossingCol.get(472).isAir()
                && ulmCrossingCol.get(468).isAir() && ulmCrossingCol.get(471).isAir()
                && !ulmCrossingCol.get(467).isAir(),
            "y467=" + ulmCrossingCol.get(467) + " y471=" + ulmCrossingCol.get(471)
                + " y473=" + ulmCrossingCol.get(473) + " y475=" + ulmCrossingCol.get(475));

        // (E2b) Same-layer Y-junction / forced-overlap carved-bore protection:
        // Even if two same-layer bores differ by 3 blocks in Y (471..476 and 474..478),
        // the second bore MUST NEVER place a solid floor slab at Y=474 inside already-carved air!
        GridColumn sameLayerMerge = new GridColumn(493, 400);
        TunnelGeometry.placeBuriedOrPortalColumn(
            sameLayerMerge, TunnelShape.ARCHED_ROAD, false, false,
            0.0, 0.0, 4.0, 3, 492, 476,
            false, false, Blocks.BLACK_CONCRETE.defaultBlockState(), true);
        TunnelGeometry.placeBuriedOrPortalColumn(
            sameLayerMerge, TunnelShape.PEDESTRIAN_SUBWAY, false, false,
            0.0, 0.0, 2.0, 3, 486, 478,
            false, false, Blocks.STONE_BRICKS.defaultBlockState(), false);
        check("E2b Same-layer merge never slices open headroom with floating floor slab at Y=474",
            sameLayerMerge.get(472).isAir()
                && sameLayerMerge.get(473).isAir()
                && sameLayerMerge.get(474).isAir()
                && sameLayerMerge.get(475).isAir(),
            "y474=" + sameLayerMerge.get(474));

        // (E3) Hampstead parallel twin-track floating rail regression:
        // Track 1 (dist=0.2, crown=126 -> 121:smooth_stone, 122:gravel, 123:rail, 124..125:air).
        // Track 2 (parallel bore 2.4m away, dist=2.4, 1 block lower crown=125 -> floor=120) overlaps!
        // Track 2 MUST NOT carve 122:gravel or 121:smooth_stone to air underneath 123:rail!
        GridColumn hampsteadTwin = new GridColumn(150, 60);
        TunnelGeometry.placeBuriedOrPortalColumn(
            hampsteadTwin, TunnelShape.RAIL_HORSESHOE, true, false,
            0.2, 0.2, 3.0, 5, 150, 126,
            false, false, Blocks.SMOOTH_STONE.defaultBlockState(), false);
        TunnelGeometry.placeBuriedOrPortalColumn(
            hampsteadTwin, TunnelShape.RAIL_HORSESHOE, true, false,
            2.4, -2.4, 3.0, 5, 150, 125,
            false, false, Blocks.SMOOTH_STONE.defaultBlockState(), false);
        // Also test a 3rd overlapping bore 2 blocks lower (crown=124 -> floor=119)
        TunnelGeometry.placeBuriedOrPortalColumn(
            hampsteadTwin, TunnelShape.RAIL_HORSESHOE, true, false,
            2.2, 2.2, 3.0, 5, 150, 124,
            false, false, Blocks.SMOOTH_STONE.defaultBlockState(), false);
        check("E3 Hampstead twin-track rail at Y=123 has solid ballast at Y=122 and solid sub-base at Y=121 (zero floating rails)",
            hampsteadTwin.get(123).is(Blocks.RAIL)
                && !hampsteadTwin.get(122).isAir()
                && !hampsteadTwin.get(121).isAir()
                && hampsteadTwin.get(124).isAir()
                && hampsteadTwin.get(125).isAir(),
            "y121=" + hampsteadTwin.get(121) + " y122=" + hampsteadTwin.get(122)
                + " y123=" + hampsteadTwin.get(123) + " y124=" + hampsteadTwin.get(124));

        // Natural cave safety: rail tunnel crossing an underground cave uses non-falling sub-base
        GridColumn caveRailCol = new GridColumn(140, 50);
        for (int y = 115; y <= 126; y++) {
            caveRailCol.set(y, Blocks.AIR.defaultBlockState()); // natural cave air (NOT carvedBore!)
        }
        TunnelGeometry.placeBuriedOrPortalColumn(
            caveRailCol, TunnelShape.SUBWAY_TUBE, true, false,
            0.0, 0.0, 2.5, 2, 140, 125,
            false, false, Blocks.SMOOTH_STONE.defaultBlockState(), false);
        check("Subway tube crossing natural cave builds full floor, supported ballast, and rail",
            !caveRailCol.get(120).isAir()
                && !caveRailCol.get(121).isAir()
                && caveRailCol.get(122).is(Blocks.RAIL)
                && caveRailCol.get(123).isAir(),
            "y120=" + caveRailCol.get(120) + " y121=" + caveRailCol.get(121) + " y122=" + caveRailCol.get(122));

        // -- 7. Floor-to-Floor Stairs Overhaul & 4-Block Height Spacing Suite --
        runFloorToFloorStairsSuite();

        // -- 8. Warm disk-cache tiles must not be mistaken for endpoint data already in memory --
        runDiskOnlyEndpointTileRegression();

        // -- 9. Part 2: OSM Block Attribution, JSON Block Mapping & Point-Node Prefabs --
        runPart2OsmAttributionAndMappingSuite();

        System.out.println("========================================");
        System.out.println("TestTunnelAndSubwaySystem: " + passed + " passed, " + failed + " failed");
        System.out.println("========================================");
        if (failed > 0) System.exit(1);
    }

    /**
     * Lightweight deterministic 1m-per-block TerraDensityFunctions (x -> lon, -z -> lat)
     * with zero network I/O for exact multi-chunk voxel stair verification.
     */
    private static final class FlatOrSlopedTdf extends TerraDensityFunctions {
        private final BiFunction<Integer, Integer, Integer> surfFn;

        FlatOrSlopedTdf(BiFunction<Integer, Integer, Integer> surfFn) {
            super(15);
            this.surfFn = surfFn;
        }

        @Override
        public double[] toGeo(int blockX, int blockZ) {
            return new double[]{blockX / 111320.0, (-blockZ) / 111320.0};
        }

        @Override
        public double[] fromGeo(double lat, double lon) {
            return new double[]{lon * 111320.0, -lat * 111320.0};
        }

        @Override
        public double getElevationInterpolated(double lat, double lon) {
            int bx = (int) Math.round(lon * 111320.0);
            int bz = (int) Math.round(-lat * 111320.0);
            return surfFn.apply(bx, bz) - 63.0;
        }

        @Override
        public TerrainColumn classify(int blockX, int blockZ) {
            int sy = surfFn.apply(blockX, blockZ);
            double[] g = toGeo(blockX, blockZ);
            return new TerrainColumn(TerrainType.LAND, sy - 63.0, sy, g[1], g[0]);
        }
    }

    /** Shared voxel world backing multiple 16x16 TestChunk views seamlessly across chunk borders. */
    private static final class TestWorld {
        final Map<Long, BlockState> blocks = new HashMap<>();

        void fillTerrain(int x0, int x1, int z0, int z1, BiFunction<Integer, Integer, Integer> surfFn) {
            BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    int sy = surfFn.apply(x, z);
                    for (int y = 0; y <= sy; y++) {
                        p.set(x, y, z);
                        blocks.put(p.asLong(), Blocks.STONE.defaultBlockState());
                    }
                }
            }
        }

        BlockState get(int x, int y, int z) {
            return blocks.getOrDefault(BlockPos.asLong(x, y, z), Blocks.AIR.defaultBlockState());
        }

        void set(int x, int y, int z, BlockState st) {
            if (st.isAir()) blocks.remove(BlockPos.asLong(x, y, z));
            else blocks.put(BlockPos.asLong(x, y, z), st);
        }
    }

    private static final class TestChunk extends ChunkAccess {
        private final TestWorld world;

        private static LevelChunkSection[] dummySections() {
            LevelChunkSection[] arr = new LevelChunkSection[24];
            for (int i = 0; i < arr.length; i++) {
                arr[i] = new LevelChunkSection(
                    new PalettedContainer<>(
                        net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                        Blocks.AIR.defaultBlockState(),
                        PalettedContainer.Strategy.SECTION_STATES),
                    null);
            }
            return arr;
        }

        TestChunk(int chunkX, int chunkZ, TestWorld world) {
            super(new ChunkPos(chunkX, chunkZ), UpgradeData.EMPTY,
                LevelHeightAccessor.create(-64, 384), null, 0L,
                dummySections(), null);
            this.world = world;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return world.get(pos.getX(), pos.getY(), pos.getZ());
        }

        @Override
        public BlockState setBlockState(BlockPos pos, BlockState state, boolean isMoving) {
            BlockState prev = getBlockState(pos);
            world.set(pos.getX(), pos.getY(), pos.getZ(), state);
            return prev;
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public void setBlockEntity(BlockEntity be) {}
        @Override public void addEntity(Entity e) {}
        @Override public ChunkStatus getStatus() { return ChunkStatus.FULL; }
        @Override public void removeBlockEntity(BlockPos pos) {}
        @Override public CompoundTag getBlockEntityNbtForSaving(BlockPos pos) { return null; }
        @Override public TickContainerAccess< net.minecraft.world.level.block.Block > getBlockTicks() {
            return BlackholeTickAccess.emptyContainer();
        }
        @Override public TickContainerAccess< net.minecraft.world.level.material.Fluid > getFluidTicks() {
            return BlackholeTickAccess.emptyContainer();
        }
        @Override public TicksToSave getTicksForSerialization() { return null; }
    }

    private static OsmNode geoOf(double xMeters, double zMeters) {
        return new OsmNode((-zMeters) / 111320.0, xMeters / 111320.0);
    }

    /** Buried path or stair whose depth comes from {@code level} alone. */
    private static OsmStructure buriedWay(long id, String kind, String level, TunnelShape shape, OsmNode... nodes) {
        OsmStructure s = new OsmStructure(
            StructureType.FOOTWAY, kind, null, nodes,
            false, id, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        s.underground = true;
        s.levelTag = level;
        s.tunnelShape = shape;
        return s;
    }

    private static boolean hasFourAirAbove(TestWorld w, int x, int stepY, int z) {
        return w.get(x, stepY + 1, z).isAir()
            && w.get(x, stepY + 2, z).isAir()
            && w.get(x, stepY + 3, z).isAir()
            && w.get(x, stepY + 4, z).isAir();
    }

    private static void runFloorToFloorStairsSuite() {
        // S1: Constant + directional StairBlock + Escalator palette + 4-block headroom
        check("S1a STAIR_AIR_CLEARANCE is 4 full blocks",
            TunnelGeometry.STAIR_AIR_CLEARANCE == 4,
            "STAIR_AIR_CLEARANCE=" + TunnelGeometry.STAIR_AIR_CLEARANCE);

        GridColumn escCol = new GridColumn(80, 50);
        TunnelGeometry.placeSubwayStairsColumn(
            escCol, 0.0, 1.4, 3, 80, 68, false, Direction.EAST, true, true, false);
        BlockState escTread = escCol.get(68);
        check("S1b Escalator column places directional POLISHED_ANDESITE_STAIRS(FACING=EAST, HALF=BOTTOM) + 4 air blocks + SEA_LANTERN at y+5",
            escTread.is(Blocks.POLISHED_ANDESITE_STAIRS)
                && escTread.getValue(StairBlock.FACING) == Direction.EAST
                && escTread.getValue(StairBlock.HALF) == Half.BOTTOM
                && escCol.get(69).isAir()
                && escCol.get(70).isAir()
                && escCol.get(71).isAir()
                && escCol.get(72).isAir()
                && escCol.get(73).is(Blocks.SEA_LANTERN),
            "tread=" + escTread + " y69..72=" + escCol.get(69) + "," + escCol.get(72)
                + " y73=" + escCol.get(73));

        // S1c: OsmLayerRules multi-level indoor steps & escalator/handrail predicates
        check("S1c Multi-level indoor steps (level=1;2) is NOT suppressed as indoorUpperLevel",
            !OsmLayerRules.isUpperIndoorLevel("steps", "yes", "1;2")
                && OsmLayerRules.isUpperIndoorLevel("corridor", "yes", "1")
                && OsmLayerRules.isEscalator("yes", null)
                && OsmLayerRules.isEscalator("forward", null)
                && !OsmLayerRules.isEscalator("no", null)
                && OsmLayerRules.parseHandrailMode(null, "yes", null, null) == 1
                && OsmLayerRules.parseHandrailMode("no", null, null, null) == -1,
            "OsmLayerRules stair/escalator predicates");

        // S2: Short 5.0m Bank-Station-style subway entrance stairs (level=-1;0) meeting a
        // perpendicular layer=-1 PEDESTRIAN_SUBWAY (floor = 70 - 12 = 58) -> street Y = 70.
        FlatOrSlopedTdf flat70 = new FlatOrSlopedTdf((x, z) -> 70);
        OsmStructureGenerator gen70 = new OsmStructureGenerator(null, flat70, TerraWorldConfig.DEFAULT);
        TestWorld wSubway = new TestWorld();
        wSubway.fillTerrain(-16, 31, -16, 15, (x, z) -> 70);

        // Concourse runs along Z at x=2 (z=-10..10) with shared junction vertices at z=0 and z=4
        OsmStructure concourse = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Concourse -1",
            new OsmNode[]{geoOf(2, -10), geoOf(2, 0), geoOf(2, 4), geoOf(2, 10)},
            false, 9001L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, -1, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        concourse.underground = true;
        concourse.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;
        concourse.levelTag = "-1";

        // Short 5.0m entrance way from concourse (x=2, z=0) East to sidewalk (x=7, z=0)
        OsmStructure shortEntrance = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Short Entrance",
            new OsmNode[]{geoOf(2, 0), geoOf(7, 0)},
            false, 9002L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, -1, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        shortEntrance.underground = true;
        shortEntrance.tunnelShape = TunnelShape.SUBWAY_STAIRS;
        shortEntrance.levelTag = "-1;0";
        shortEntrance.inclineTag = "up";

        List<OsmStructure> subList = Arrays.asList(concourse, shortEntrance);
        gen70.generateStructuresFromList(null, new TestChunk(0, 0, wSubway), subList);
        gen70.generateStructuresFromList(null, new TestChunk(1, 0, wSubway), subList);

        // Scan UPWARD from y=56 at each x=2..17 along z=0 so buried columns find the stairwell
        // step inside the shaft (rather than stopping at untouched surface ground y=70 above the ceiling):
        // x=2..3 is inside PEDESTRIAN_SUBWAY (3-block bore air), x=4..15 are stairwell steps (4-block air!).
        int prevWalkY = 58;
        int maxStepJump = 0;
        int stairCount = 0;
        boolean allStairsHave4Air = true;
        String walkDiag = "";
        for (int x = 2; x <= 17; x++) {
            int stepY = -1;
            for (int y = 56; y <= 70; y++) {
                BlockState bs = wSubway.get(x, y, 0);
                if (!bs.isAir() && wSubway.get(x, y + 1, 0).isAir()
                        && wSubway.get(x, y + 2, 0).isAir()
                        && wSubway.get(x, y + 3, 0).isAir()) {
                    stepY = y;
                    break;
                }
            }
            if (stepY < 0) {
                allStairsHave4Air = false;
                walkDiag = "missing walkable floor at x=" + x;
                break;
            }
            int jump = Math.abs(stepY - prevWalkY);
            if (jump > maxStepJump) maxStepJump = jump;
            BlockState tread = wSubway.get(x, stepY, 0);
            if (tread.getBlock() instanceof StairBlock) {
                stairCount++;
                if (!hasFourAirAbove(wSubway, x, stepY, 0)) {
                    allStairsHave4Air = false;
                    walkDiag = "stair missing 4-air at x=" + x + " y=" + stepY;
                }
                if (tread.getValue(StairBlock.FACING) != Direction.EAST) {
                    walkDiag = "wrong stair facing at x=" + x + ": " + tread;
                }
            }
            prevWalkY = stepY;
        }
        check("S2 Short 5m subway entrance extends smoothly 58->70 with max 1-block rise, EAST StairBlocks, and 4-block air clearance everywhere",
            allStairsHave4Air && prevWalkY == 70 && maxStepJump <= 1 && stairCount >= 10 && walkDiag.isEmpty(),
            "endY=" + prevWalkY + " maxJump=" + maxStepJump + " stairs=" + stairCount + " diag=" + walkDiag);

        // S3: Inter-basement level=-2;-1 stairs stay underground (Y=50 -> Y=58) and NEVER shoot up to street Y=70
        TestWorld wInter = new TestWorld();
        wInter.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
        OsmStructure interBasement = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Lower Transfer",
            new OsmNode[]{geoOf(2, 8), geoOf(12, 8)},
            false, 9003L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, 0, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        interBasement.underground = true;
        interBasement.tunnelShape = TunnelShape.SUBWAY_STAIRS;
        interBasement.levelTag = "-2;-1";
        interBasement.inclineTag = "up";

        gen70.generateStructuresFromList(null, new TestChunk(0, 0, wInter), List.of(interBasement));
        // At x=2 (bottom, level=-2 -> 70-20=50) and x=12 (top, level=-1 -> 70-12=58), street Y=70 stays sealed!
        check("S3 Inter-basement level=-2;-1 stairs connect Y=50 to Y=58 with 4-block headroom while street Y=70 stays intact",
            !wInter.get(2, 50, 8).isAir() && hasFourAirAbove(wInter, 2, 50, 8)
                && !wInter.get(12, 58, 8).isAir() && hasFourAirAbove(wInter, 12, 58, 8)
                && !wInter.get(7, 70, 8).isAir() && !wInter.get(12, 70, 8).isAir(),
            "bot50=" + wInter.get(2, 50, 8) + " top58=" + wInter.get(12, 58, 8)
                + " street70=" + wInter.get(12, 70, 8));

        // S4: Untagged open-air highway=steps (no tunnel/level/layer, conveying=yes) touching a buried tunnel
        TestWorld wProm = new TestWorld();
        wProm.fillTerrain(0, 31, -8, 15, (x, z) -> 70);
        OsmStructure untaggedEsc = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Untagged Escalator Entrance",
            new OsmNode[]{geoOf(2, 4), geoOf(14, 4)},
            false, 9004L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        untaggedEsc.escalator = true; // Bank Station way 161357575 style: conveying=yes, no tunnel/level!
        List<OsmStructure> promList = Arrays.asList(concourse, untaggedEsc);
        gen70.generateStructuresFromList(null, new TestChunk(0, 0, wProm), promList);
        gen70.generateStructuresFromList(null, new TestChunk(1, 0, wProm), promList);
        boolean foundPromEscStair = false;
        for (int x = 4; x <= 14; x++) {
            for (int y = 58; y <= 70; y++) {
                if (wProm.get(x, y, 4).is(Blocks.POLISHED_ANDESITE_STAIRS)
                        && hasFourAirAbove(wProm, x, y, 4)) {
                    foundPromEscStair = true;
                    break;
                }
            }
        }
        check("S4 Untagged highway=steps touching buried tunnel auto-promotes to underground escalator stairwell with 4-block headroom",
            foundPromEscStair,
            "foundPromEscStair=" + foundPromEscStair);

        // S5 & S6: Footbridge stairs (ground Y=70 -> bridge deck Y=78) & Multi-level indoor stairs (level=1;2 -> Y=75..80)
        TestWorld wAbove = new TestWorld();
        wAbove.fillTerrain(0, 31, 0, 15, (x, z) -> 70);
        OsmStructure footBridge = new OsmStructure(
            StructureType.BRIDGE, "footway", "Station Overpass",
            new OsmNode[]{geoOf(14, 2), geoOf(14, 8), geoOf(14, 14)},
            false, 9005L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, 1, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructure bridgeSteps = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Overpass Stairs",
            new OsmNode[]{geoOf(6, 8), geoOf(14, 8)},
            false, 9006L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        gen70.generateStructuresFromList(null, new TestChunk(0, 0, wAbove), Arrays.asList(footBridge, bridgeSteps));
        boolean bridgeStepsClimb = false;
        for (int y = 73; y <= 78; y++) {
            if (wAbove.get(10, y, 8).getBlock() instanceof StairBlock
                    && hasFourAirAbove(wAbove, 10, y, 8)) {
                bridgeStepsClimb = true;
                break;
            }
        }
        check("S5 Footbridge highway=steps climbs ground Y=70 -> bridge deck Y=78 with StairBlocks and 4-block air clearance",
            bridgeStepsClimb,
            "col(10,*,8)=" + wAbove.get(10, 74, 8) + "," + wAbove.get(10, 75, 8));

        // S5b: Multi-level indoor stairs (level=1;2, indoor=yes) inside a 3-storey building
        // punches cleanly through Floor 2 (Y=80) with StairBlock treads + 4-block air clearance!
        TestWorld wIndoor = new TestWorld();
        wIndoor.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
        OsmStructure mallBldg = new OsmStructure(
            StructureType.BUILDING, "commercial", "Station Mall",
            new OsmNode[]{geoOf(1, 1), geoOf(14, 1), geoOf(14, 14), geoOf(1, 14), geoOf(1, 1)},
            true, 9008L, "concrete", 3, 15.0, "flat", null, null, 0, false,
            0, 1, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructure indoorEsc = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Mall Escalator 1->2",
            new OsmNode[]{geoOf(4, 8), geoOf(10, 8)},
            false, 9009L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        indoorEsc.levelTag = "1;2";
        indoorEsc.inclineTag = "up";
        indoorEsc.escalator = true;
        indoorEsc.indoorUpperLevel = OsmLayerRules.isUpperIndoorLevel("steps", "yes", "1;2");
        gen70.generateStructuresFromList(null, new TestChunk(0, 0, wIndoor), Arrays.asList(mallBldg, indoorEsc));
        boolean foundUpperEsc = false;
        for (int x = 5; x <= 9; x++) {
            for (int y = 76; y <= 80; y++) {
                if (wIndoor.get(x, y, 8).is(Blocks.POLISHED_ANDESITE_STAIRS)
                        && hasFourAirAbove(wIndoor, x, y, 8)) {
                    foundUpperEsc = true;
                    break;
                }
            }
        }
        check("S5b Indoor escalator (indoor=yes, level=1;2) climbs Floor 1 (Y=75) -> Floor 2 (Y=80) with 4-block air clearance punched through upper floor",
            foundUpperEsc,
            "foundUpperEsc=" + foundUpperEsc);

        // S6: Outdoor sloped hillside highway=steps places directional StairBlocks + 4-block air clearance
        FlatOrSlopedTdf hillTdf = new FlatOrSlopedTdf((x, z) -> 70 + Math.max(0, Math.min(10, x - 2)));
        OsmStructureGenerator genHill = new OsmStructureGenerator(null, hillTdf, TerraWorldConfig.DEFAULT);
        TestWorld wHill = new TestWorld();
        wHill.fillTerrain(0, 15, 0, 15, (x, z) -> 70 + Math.max(0, Math.min(10, x - 2)));
        // Place overhanging leaves/stone block at y+4 to verify 4-block overhead air clearing
        wHill.set(6, 70 + 4 + 4, 8, Blocks.OAK_LEAVES.defaultBlockState());
        OsmStructure hillSteps = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Hillside Steps",
            new OsmNode[]{geoOf(2, 8), geoOf(12, 8)},
            false, 9007L, "stone", 0, 0, null, null, "stone", 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        genHill.generateStructuresFromList(null, new TestChunk(0, 0, wHill), List.of(hillSteps));
        BlockState hillStep6 = wHill.get(6, 74, 8);
        check("S6 Outdoor hillside highway=steps places EAST StairBlock treads and clears 4 full air blocks overhead",
            hillStep6.getBlock() instanceof StairBlock
                && hillStep6.getValue(StairBlock.FACING) == Direction.EAST
                && hasFourAirAbove(wHill, 6, 74, 8),
            "hillStep6=" + hillStep6 + " airAbove=" + hasFourAirAbove(wHill, 6, 74, 8));

        // S7: Multi-storey building (levels=4, FLOOR_HEIGHT=5) twin-lane dog-leg switchback interior stairs
        BlockState floorBlk = Blocks.OAK_PLANKS.defaultBlockState();
        BlockState backBlk = Blocks.STONE_BRICKS.defaultBlockState();
        BlockState stEast = TunnelGeometry.makeStairState(Blocks.OAK_STAIRS, Direction.EAST);
        BlockState stWest = TunnelGeometry.makeStairState(Blocks.OAK_STAIRS, Direction.WEST);
        boolean switchbackOk = true;
        String sbDiag = "";
        for (int k = 0; k < 5; k++) {
            // Flight 0 (Lane A): steps at y = 1..5, 4 air blocks above each
            int y0 = 1 + k;
            if (OsmStructureGenerator.interiorStairwellBlock(y0, 4, true, k, floorBlk, backBlk, stEast, stWest) != stEast) {
                switchbackOk = false; sbDiag = "Flight 0 step missing at k=" + k;
            }
            for (int a = 1; a <= 4; a++) {
                if (!OsmStructureGenerator.interiorStairwellBlock(y0 + a, 4, true, k, floorBlk, backBlk, stEast, stWest).isAir()) {
                    switchbackOk = false; sbDiag = "Flight 0 missing 4-air at k=" + k + " a=" + a;
                }
            }
            // Flight 1 (Lane B): steps at y = 5 + (5 - k) = 6..10, 4 air blocks above each, solid ground floor at y=0
            int y1 = 5 + (5 - k);
            if (OsmStructureGenerator.interiorStairwellBlock(0, 4, false, k, floorBlk, backBlk, stEast, stWest) != floorBlk) {
                switchbackOk = false; sbDiag = "Lane B ground floor hole at k=" + k;
            }
            if (OsmStructureGenerator.interiorStairwellBlock(y1, 4, false, k, floorBlk, backBlk, stEast, stWest) != stWest) {
                switchbackOk = false; sbDiag = "Flight 1 step missing at k=" + k;
            }
            for (int a = 1; a <= 4; a++) {
                if (!OsmStructureGenerator.interiorStairwellBlock(y1 + a, 4, false, k, floorBlk, backBlk, stEast, stWest).isAir()) {
                    switchbackOk = false; sbDiag = "Flight 1 missing 4-air at k=" + k + " a=" + a;
                }
            }
            // Flight 2 (Lane A): steps at y = 11..15, 4 air blocks above each (y=16..19 < roof at 20!)
            int y2 = 11 + k;
            if (OsmStructureGenerator.interiorStairwellBlock(y2, 4, true, k, floorBlk, backBlk, stEast, stWest) != stEast) {
                switchbackOk = false; sbDiag = "Flight 2 step missing at k=" + k;
            }
            for (int a = 1; a <= 4; a++) {
                if (!OsmStructureGenerator.interiorStairwellBlock(y2 + a, 4, true, k, floorBlk, backBlk, stEast, stWest).isAir()) {
                    switchbackOk = false; sbDiag = "Flight 2 missing 4-air at k=" + k + " a=" + a;
                }
            }
        }
        // Also verify 3-storey building top floor (y=10) in Lane A has solid Floor 2 slab (no open shaft hole!)
        BlockState topFloorLaneA3 = OsmStructureGenerator.interiorStairwellBlock(
            10, 3, true, 4, floorBlk, backBlk, stEast, stWest);
        check("S7 Building interior dog-leg switchback connects all 4 floors (y=0->5->10->15) with 5 StairBlocks/flight, 4-block air clearance, and zero floor holes",
            switchbackOk && topFloorLaneA3 == floorBlk,
            sbDiag + " topFloorLaneA3=" + topFloorLaneA3);

        // S7b: A part can extend above its declared stair levels (e.g. height=20m, levels=3).
        // The stairwell must still receive the same upper floor slabs as adjacent interior columns;
        // the stair plan only stops adding flights, it must not erase mapped building geometry.
        BlockState stairPartUpperFloor = OsmStructureGenerator.interiorStairwellBlock(
            15, 3, true, 0, floorBlk, backBlk, stEast, stWest);
        check("S7b Building-part stairwell preserves the upper floor slab above the last generated stair flight",
            stairPartUpperFloor == floorBlk,
            "upper stairwell block at y=15=" + stairPartUpperFloor);

        TestWorld wStairPartTop = new TestWorld();
        wStairPartTop.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
        OsmStructure tallStairPart = new OsmStructure(
            StructureType.BUILDING_PART, "commercial", "Stairwell Building Part",
            new OsmNode[]{geoOf(1, 1), geoOf(14, 1), geoOf(14, 14), geoOf(1, 14), geoOf(1, 1)},
            true, 9402L, "brick", 3, 20.0, "flat", null, null, 0, false,
            0, 0, 0, null, null, true, 9401L, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructureGenerator genStairPartTop = new OsmStructureGenerator(
            null, new FlatOrSlopedTdf((x, z) -> 70), TerraWorldConfig.DEFAULT);
        genStairPartTop.generateStructuresFromList(null,
            new TestChunk(0, 0, wStairPartTop), List.of(tallStairPart));
        int stairColumnsAbove = 0;
        int stairColumnsFilled = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                boolean hasStair = false;
                for (int y = 71; y <= 80; y++) {
                    if (wStairPartTop.get(x, y, z).getBlock() instanceof StairBlock) {
                        hasStair = true;
                        break;
                    }
                }
                if (hasStair) {
                    stairColumnsAbove++;
                    if (!wStairPartTop.get(x, 85, z).isAir()) stairColumnsFilled++;
                }
            }
        }
        check("S7c Generated multi-storey building:part keeps upper floor geometry above its interior stairs",
            stairColumnsAbove > 0 && stairColumnsFilled == stairColumnsAbove,
            "stairColumns=" + stairColumnsAbove + " upperFloorColumns=" + stairColumnsFilled);

        // S8: New World (49) short 3m underground-to-underground stair (level=-2.5;-1, 12b drop)
        //     uses out-and-back U-turn stairwell + parallel return gallery so a 2-block-tall player
        //     walks continuously from street (Y=70) -> level=-1 (Y=58) -> level=-2.5 (Y=46)
        TestWorld wStation = new TestWorld();
        wStation.fillTerrain(-32, 47, -16, 31, (x, z) -> 70);
        OsmStructure concourse1 = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Concourse -1",
            new OsmNode[]{geoOf(4, 2), geoOf(4, 18)},
            false, 9101L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -1, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        concourse1.underground = true;
        concourse1.levelTag = "-1";
        concourse1.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;

        OsmStructure streetEnt = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Bank Entrance",
            new OsmNode[]{geoOf(4, 2), geoOf(18, 2)},
            false, 9102L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -1, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        streetEnt.underground = true;
        streetEnt.levelTag = "-1;0";
        streetEnt.inclineTag = "up";
        streetEnt.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructure mezzanine25 = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Mezzanine -2.5",
            new OsmNode[]{geoOf(1, 12), geoOf(1, 24)},
            false, 9103L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        mezzanine25.underground = true;
        mezzanine25.levelTag = "-2.5";
        mezzanine25.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;

        // Only 3 meters horizontally between x=1 (level=-2.5, Y=46) and x=4 (level=-1, Y=58): 12b drop!
        OsmStructure shortTransfer = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Short 3m Transfer",
            new OsmNode[]{geoOf(1, 14), geoOf(4, 14)},
            false, 9104L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        shortTransfer.underground = true;
        shortTransfer.levelTag = "-2.5;-1";
        shortTransfer.inclineTag = "up";
        shortTransfer.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructure streetSidewalk = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Poultry Sidewalk",
            new OsmNode[]{geoOf(18, 2), geoOf(26, 2)},
            false, 9105L, "asphalt", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);

        List<OsmStructure> stationAll = Arrays.asList(
            concourse1, streetEnt, mezzanine25, shortTransfer, streetSidewalk);
        FlatOrSlopedTdf flatTdf70 = new FlatOrSlopedTdf((x, z) -> 70);
        OsmStructureGenerator genStation = new OsmStructureGenerator(null, flatTdf70, TerraWorldConfig.DEFAULT);
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                genStation.generateStructuresFromList(null, new TestChunk(cx, cz, wStation), stationAll);
            }
        }
        // Check fractional level=-2.5 floor at Y = 70 - 24 = 46
        boolean mezFloorAt46 = !isPassableForPlayer(wStation.get(1, 46, 20))
            && isPassableForPlayer(wStation.get(1, 47, 20))
            && isPassableForPlayer(wStation.get(1, 48, 20));
        // Run 3D player walkability BFS from street surface (20, 70, 2) down to mezzanine (1, 46, 20)!
        boolean walkedStreetToMez25 = canPlayerWalk3D(
            wStation, 20, 70, 2,
            p -> p[0] == 1 && p[1] == 46 && p[2] == 20,
            -28, 30, 40, 73, -8, 28);
        check("S8 Short 3m underground stair (level=-2.5;-1, 12b drop) builds U-turn stairwell + return gallery; 3D player walks street (Y=70) -> level=-1 (Y=58) -> level=-2.5 (Y=46)",
            mezFloorAt46 && walkedStreetToMez25,
            "mezFloorAt46=" + mezFloorAt46 + " walkedStreetToMez25=" + walkedStreetToMez25);

        // S9: Bank Station zero-flat SUBWAY_STAIRS edge cases:
        //     (a) parseLevelBounds("-2;-1-5") -> [-2.0, -1.5] while "-2-32" -> [-2.0, 32.0] and "-3--1" -> [-3.0, -1.0]
        //     (b) deep station track with layer=-5 and level=-6 follows its layer (crown depth 40b, not 48b)
        //     (c) untagged escalator between two corridors of one depth (layer=-2) is a level passage: it follows their tags
        //     (d) 0.1-delta stair (level="-1.5;-1.4") produces >= 1 directional step
        double[] lbTypo = OsmLayerRules.parseLevelBounds("-2;-1-5");
        double[] lbRangePos = OsmLayerRules.parseLevelBounds("-2-32");
        double[] lbRangeNeg = OsmLayerRules.parseLevelBounds("-3--1");
        boolean parseTypoOk = lbTypo != null && Math.abs(lbTypo[0] - (-2.0)) < 1e-6 && Math.abs(lbTypo[1] - (-1.5)) < 1e-6
            && lbRangePos != null && Math.abs(lbRangePos[0] - (-2.0)) < 1e-6 && Math.abs(lbRangePos[1] - 32.0) < 1e-6
            && lbRangeNeg != null && Math.abs(lbRangeNeg[0] - (-3.0)) < 1e-6 && Math.abs(lbRangeNeg[1] - (-1.0)) < 1e-6;

        TestWorld wDeep = new TestWorld();
        wDeep.fillTerrain(0, 31, 0, 15, (x, z) -> 70);
        OsmStructure northernPlat9 = new OsmStructure(
            StructureType.RAILWAY, "subway", "Northern Line Platform 9",
            new OsmNode[]{geoOf(2, 8), geoOf(28, 8)},
            false, 9201L, "concrete", 0, 0, null, null, null, 1, true,
            0, 0, 0, null, null, false, 0, -5, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        northernPlat9.underground = true;
        northernPlat9.levelTag = "-6";
        northernPlat9.tunnelShape = TunnelShape.SUBWAY_TUBE;

        OsmStructure eqTunA = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Corridor A",
            new OsmNode[]{geoOf(2, 3), geoOf(6, 3)},
            false, 9202L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -2, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        eqTunA.underground = true;
        eqTunA.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;

        OsmStructure eqTunB = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Corridor B",
            new OsmNode[]{geoOf(18, 3), geoOf(24, 3)},
            false, 9203L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -2, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        eqTunB.underground = true;
        eqTunB.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;

        OsmStructure eqEsc = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Untagged Equal-Corridor Escalator",
            new OsmNode[]{geoOf(6, 3), geoOf(18, 3)},
            false, 9204L, "metal", 0, 0, null, null, "metal", 1, true,
            0, 0, 0, null, null, false, 0, -2, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        eqEsc.underground = true;
        eqEsc.escalator = true;
        eqEsc.inclineTag = "up";
        eqEsc.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructure microStair = new OsmStructure(
            StructureType.FOOTWAY, "steps", "0.1-Level Stair",
            new OsmNode[]{geoOf(6, 13), geoOf(10, 13)},
            false, 9205L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        microStair.underground = true;
        microStair.levelTag = "-1.5;-1.4";
        microStair.inclineTag = "up";
        microStair.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructureGenerator genDeep = new OsmStructureGenerator(null, flatTdf70, TerraWorldConfig.DEFAULT);
        List<OsmStructure> deepList = Arrays.asList(northernPlat9, eqTunA, eqTunB, eqEsc, microStair);
        genDeep.generateStructuresFromList(null, new TestChunk(0, 0, wDeep), deepList);
        genDeep.generateStructuresFromList(null, new TestChunk(1, 0, wDeep), deepList);

        // Northern Line Platform 9 (layer=-5, level=-6): layer comes first -> crown=40b (Y=30), botY=25, gravel=26, rail=27
        boolean deepRailAt27 = wDeep.get(12, 27, 8).is(Blocks.RAIL);
        int eqEscStairCount = 0;
        for (int x = 6; x <= 18; x++) {
            for (int y = 48; y <= 62; y++) {
                if (wDeep.get(x, y, 3).is(Blocks.POLISHED_ANDESITE_STAIRS)) eqEscStairCount++;
            }
        }
        int microStairCount = 0;
        for (int x = 6; x <= 10; x++) {
            for (int y = 50; y <= 60; y++) {
                if (wDeep.get(x, y, 13).is(Blocks.SMOOTH_QUARTZ_STAIRS)) microStairCount++;
            }
        }
        check("S9 Bank Station edge cases: '-2;-1-5' typo parsed, layer=-5 beats level=-6 (rail at Y=27), equal-corridor escalator is level, 0.1-delta stair climbs",
            parseTypoOk && deepRailAt27 && eqEscStairCount == 0 && microStairCount >= 1,
            "parseTypoOk=" + parseTypoOk + " deepRailAt27=" + deepRailAt27
                + " eqEscStairCount=" + eqEscStairCount + " microStairCount=" + microStairCount);

        // S10: Escalator & rail bore protection — shallower crossing stairs NEVER overwrite deeper
        //      escalator's 4-block headroom or subway rails with STONE_BRICKS step backing!
        TestWorld wCross = new TestWorld();
        wCross.fillTerrain(-32, 31, -16, 31, (x, z) -> 70);
        OsmStructure botHall3 = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Hall -3",
            new OsmNode[]{geoOf(4, 2), geoOf(4, 14)},
            false, 9301L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -3, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        botHall3.underground = true;
        botHall3.levelTag = "-3";
        botHall3.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;

        OsmStructure topHall1 = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Hall -1",
            new OsmNode[]{geoOf(18, 2), geoOf(18, 14)},
            false, 9302L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -1, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        topHall1.underground = true;
        topHall1.levelTag = "-1";
        topHall1.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;

        // 14m escalator climbing 16 blocks (level=-3 -> -1, matching Bank Station 569024989!)
        OsmStructure mainEsc = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Main 14m Escalator",
            new OsmNode[]{geoOf(4, 8), geoOf(18, 8)},
            false, 9303L, "metal", 0, 0, null, null, "metal", 1, true,
            0, 0, 0, null, null, false, 0, -2, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        mainEsc.underground = true;
        mainEsc.levelTag = "-3;-1";
        mainEsc.inclineTag = "up";
        mainEsc.escalator = true;
        mainEsc.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        // Crossing shallower stair right across x=11, z=3..13 at level=-2;-1 (which previously dropped
        // STONE_BRICKS step backing right into mainEsc's open headroom!)
        OsmStructure crossStair = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Crossing Stair",
            new OsmNode[]{geoOf(11, 3), geoOf(11, 13)},
            false, 9304L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -2, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        crossStair.underground = true;
        crossStair.levelTag = "-2;-1";
        crossStair.inclineTag = "up";
        crossStair.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructure crossStair2 = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Crossing Stair Over Flight",
            new OsmNode[]{geoOf(-6, 0), geoOf(-6, 15)},
            false, 9305L, "stone", 0, 0, null, null, "paving_stones", 1, false,
            0, 0, 0, null, null, false, 0, -2, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        crossStair2.underground = true;
        crossStair2.levelTag = "-2;-1";
        crossStair2.inclineTag = "up";
        crossStair2.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructureGenerator genCross = new OsmStructureGenerator(null, flatTdf70, TerraWorldConfig.DEFAULT);
        List<OsmStructure> crossList = Arrays.asList(botHall3, topHall1, mainEsc, crossStair, crossStair2);
        for (int cx = -2; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                genCross.generateStructuresFromList(null, new TestChunk(cx, cz, wCross), crossList);
            }
        }
        boolean walked14mEsc = canPlayerWalk3D(
            wCross, 4, 42, 4,
            p -> p[0] == 18 && p[1] == 58 && p[2] == 4,
            -28, 24, 40, 62, -8, 20);
        check("S10 14m escalator (level=-3;-1, 16b drop) crossed overhead by shallower SUBWAY_STAIRS stays 100% 3D-walkable from Y=42 to Y=58 without STONE_BRICKS ceiling seals",
            walked14mEsc,
            "walked14mEsc=" + walked14mEsc);

        // S11: Angled 45-degree 4-storey building generates axis-aligned interior stairwell with
        //      full 3D player walkability from ground floor (Y=70) to top floor (Y=85)
        TestWorld wAngled = new TestWorld();
        wAngled.fillTerrain(0, 31, 0, 31, (x, z) -> 70);
        // Rotated diamond/rectangle centered at (16, 16): vertices (16, 4), (28, 16), (16, 28), (4, 16)
        OsmStructure angledBldg = new OsmStructure(
            StructureType.BUILDING, "commercial", "Angled Queen Victoria Bldg",
            new OsmNode[]{geoOf(16, 4), geoOf(28, 16), geoOf(16, 28), geoOf(4, 16), geoOf(16, 4)},
            true, 9401L, "brick", 4, 20.0f, null, null, null, 0, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructureGenerator genAngled = new OsmStructureGenerator(null, flatTdf70, TerraWorldConfig.DEFAULT);
        for (int cx = 0; cx <= 1; cx++) {
            for (int cz = 0; cz <= 1; cz++) {
                genAngled.generateStructuresFromList(null, new TestChunk(cx, cz, wAngled), List.of(angledBldg));
            }
        }
        boolean reachedFloor1 = canPlayerWalk3D(wAngled, 16, 70, 10, p -> p[1] == 75, 4, 28, 69, 90, 4, 28);
        boolean reachedFloor2 = canPlayerWalk3D(wAngled, 16, 70, 10, p -> p[1] == 80, 4, 28, 69, 90, 4, 28);
        boolean reachedFloor3 = canPlayerWalk3D(wAngled, 16, 70, 10, p -> p[1] == 85, 4, 28, 69, 90, 4, 28);
        check("S11 Rotated 45-degree 4-storey building places intact axis-aligned interior stairwell; 3D player walks Y=70 -> Y=75 -> Y=80 -> Y=85",
            reachedFloor1 && reachedFloor2 && reachedFloor3,
            "f1=" + reachedFloor1 + " f2=" + reachedFloor2 + " f3=" + reachedFloor3);

        // S12: TerraChunkGenerator.deduplicateStructures collapses duplicate osmId and osmId==0 geo footprints
        OsmStructure dup1 = angledBldg;
        OsmStructure dup2 = new OsmStructure(
            StructureType.BUILDING, "commercial", "Angled Copy",
            new OsmNode[]{geoOf(16, 4), geoOf(28, 16), geoOf(16, 28), geoOf(4, 16), geoOf(16, 4)},
            true, 9401L, "brick", 4, 20.0f, null, null, null, 0, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructure msftA = new OsmStructure(
            StructureType.BUILDING, "yes", null,
            new OsmNode[]{geoOf(1, 1), geoOf(5, 1), geoOf(5, 5), geoOf(1, 5), geoOf(1, 1)},
            true, 0L, null, 2, 0, null, null, null, 0, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructure msftB = new OsmStructure(
            StructureType.BUILDING, "yes", null,
            new OsmNode[]{geoOf(1, 1), geoOf(5, 1), geoOf(5, 5), geoOf(1, 5), geoOf(1, 1)},
            true, 0L, null, 2, 0, null, null, null, 0, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        List<OsmStructure> deduped = net.buildtheearth.terraplusplus.generator.TerraChunkGenerator
            .deduplicateStructures(Arrays.asList(dup1, dup2, msftA, msftB, concourse1));
        check("S12 TerraChunkGenerator.deduplicateStructures collapses duplicate osmId & duplicate Microsoft/VIDA (osmId=0) footprints while preserving order",
            deduped.size() == 3 && deduped.get(0) == dup1 && deduped.get(1) == msftA && deduped.get(2) == concourse1,
            "deduped.size=" + deduped.size());

        // S13 (NW50 Fix 2): Flooded underground cave aquifer (Y=36..42) under dry street (Y=76)
        // MUST NEVER trick findNaturalTunnelDatumY into plunging subway rails to Y=-5 or spawning
        // underground IRON_BARS floodgates!
        FlatOrSlopedTdf flat76 = new FlatOrSlopedTdf((x, z) -> 76);
        TestWorld wAquifer = new TestWorld();
        wAquifer.fillTerrain(0, 31, 0, 15, (x, z) -> 76);
        for (int x = 10; x <= 20; x++) {
            for (int z = 4; z <= 12; z++) {
                for (int y = 36; y <= 42; y++) {
                    wAquifer.set(x, y, z, Blocks.WATER.defaultBlockState());
                }
            }
        }
        OsmStructure bankNorthernLine = new OsmStructure(
            StructureType.RAILWAY, "subway", "Northern Line Over Aquifer",
            new OsmNode[]{geoOf(2, 8), geoOf(29, 8)},
            false, 9501L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, -6, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        bankNorthernLine.tunnelShape = TunnelShape.SUBWAY_TUBE;
        bankNorthernLine.levelTag = "-6";

        OsmStructure bankConcourse1 = new OsmStructure(
            StructureType.FOOTWAY, "footway", "Concourse Over Aquifer",
            new OsmNode[]{geoOf(2, 8), geoOf(29, 8)},
            false, 9502L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, -1, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        bankConcourse1.underground = true;
        bankConcourse1.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;
        bankConcourse1.levelTag = "-1";

        OsmStructureGenerator genAquifer = new OsmStructureGenerator(null, flat76, TerraWorldConfig.DEFAULT);
        genAquifer.generateStructuresFromList(null, new TestChunk(0, 0, wAquifer), Arrays.asList(bankNorthernLine, bankConcourse1));
        genAquifer.generateStructuresFromList(null, new TestChunk(1, 0, wAquifer), Arrays.asList(bankNorthernLine, bankConcourse1));

        boolean allRailsFlatAt25 = true;
        boolean zeroUndergroundIronBars = true;
        for (int x = 4; x <= 26; x++) {
            if (!wAquifer.get(x, 25, 8).is(Blocks.RAIL)) allRailsFlatAt25 = false;
            for (int y = 0; y <= 70; y++) {
                if (wAquifer.get(x, y, 8).is(Blocks.IRON_BARS)) zeroUndergroundIronBars = false;
            }
        }
        check("S13 Underground cave aquifer (Y=36..42) under dry Y=76 street keeps level=-6 rail 100% flat at Y=25 with zero underground IRON_BARS",
            allRailsFlatAt25 && zeroUndergroundIronBars,
            "allRailsFlatAt25=" + allRailsFlatAt25 + " zeroUndergroundIronBars=" + zeroUndergroundIronBars);

        // S14 (NW50 Fix 3 & 4): 45-degree diagonal, 32-block deep escalator (level=-5;-1) under
        // sloped street DEM across 16x16 chunk boundaries — zero StairBlocks facing into smooth_quartz
        // side walls, zero +2 slope cliffs, and full 3D player walkability across chunks!
        FlatOrSlopedTdf diagSlopeTdf = new FlatOrSlopedTdf((x, z) -> 72 + Math.max(0, Math.min(6, (x + z) / 6)));
        TestWorld wDiagDeep = new TestWorld();
        wDiagDeep.fillTerrain(-48, 31, -48, 31, (x, z) -> 72 + Math.max(0, Math.min(6, (x + z) / 6)));

        OsmStructure deepPlat5 = new OsmStructure(
            StructureType.FOOTWAY, "corridor", "Deep Platform -5",
            new OsmNode[]{geoOf(-2, 4), geoOf(4, -2), geoOf(8, -6)},
            false, 9601L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, -5, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        deepPlat5.underground = true;
        deepPlat5.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;
        deepPlat5.levelTag = "-5";

        OsmStructure upperHall1 = new OsmStructure(
            StructureType.FOOTWAY, "corridor", "Upper Hall -1",
            new OsmNode[]{geoOf(10, 16), geoOf(14, 12), geoOf(18, 8)},
            false, 9602L, null, 0, 0, null, null, null, 1, false,
            0, 0, 0, null, null, false, 0, -1, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        upperHall1.underground = true;
        upperHall1.tunnelShape = TunnelShape.PEDESTRIAN_SUBWAY;
        upperHall1.levelTag = "-1";

        // 14m diagonal escalator from (4, -2) at level=-5 to (14, 12) at level=-1 (~17.2m 45-deg, 32+ block rise!)
        OsmStructure diagDeepEsc = new OsmStructure(
            StructureType.FOOTWAY, "steps", "Diagonal Northern Escalator",
            new OsmNode[]{geoOf(4, -2), geoOf(14, 12)},
            false, 9603L, "metal", 0, 0, null, null, "metal", 1, true,
            0, 0, 0, null, null, false, 0, -5, true, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        diagDeepEsc.underground = true;
        diagDeepEsc.escalator = true;
        diagDeepEsc.levelTag = "-5;-1";
        diagDeepEsc.inclineTag = "up";
        diagDeepEsc.tunnelShape = TunnelShape.SUBWAY_STAIRS;

        OsmStructureGenerator genDiagDeep = new OsmStructureGenerator(null, diagSlopeTdf, TerraWorldConfig.DEFAULT);
        List<OsmStructure> diagAll = Arrays.asList(deepPlat5, upperHall1, diagDeepEsc);
        // Generate central chunk (0,0) first with full list, then generate outer extension chunks (-3..-1)
        // WITHOUT upperHall1 in their local list to prove cross-chunk SubwayStairPlan invariance!
        genDiagDeep.generateStructuresFromList(null, new TestChunk(0, 0, wDiagDeep), diagAll);
        for (int cx = -3; cx <= 1; cx++) {
            for (int cz = -3; cz <= 1; cz++) {
                if (cx == 0 && cz == 0) continue;
                List<OsmStructure> chunkSubset = (cx < 0 && cz < 0)
                    ? Arrays.asList(deepPlat5, diagDeepEsc)
                    : diagAll;
                genDiagDeep.generateStructuresFromList(null, new TestChunk(cx, cz, wDiagDeep), chunkSubset);
            }
        }
        int wallFacingStairs = 0;
        for (int x = -44; x <= 24; x++) {
            for (int z = -44; z <= 24; z++) {
                for (int y = 24; y <= 68; y++) {
                    BlockState bs = wDiagDeep.get(x, y, z);
                    if (bs.getBlock() instanceof StairBlock) {
                        Direction f = bs.getValue(StairBlock.FACING);
                        BlockState front1 = wDiagDeep.get(x + f.getStepX(), y + 1, z + f.getStepZ());
                        BlockState front2 = wDiagDeep.get(x + f.getStepX(), y + 2, z + f.getStepZ());
                        if (front1.is(Blocks.SMOOTH_QUARTZ) || front2.is(Blocks.SMOOTH_QUARTZ)) {
                            wallFacingStairs++;
                        }
                    }
                }
            }
        }
        // Find actual floor Y at (4, -2) in deepPlat5 and (14, 12) in upperHall1
        int deepStartY = -1, upperGoalY = -1;
        for (int y = 24; y <= 36; y++) {
            if (canStandAt(wDiagDeep, 4, y, -2)) { deepStartY = y; break; }
        }
        for (int y = 58; y <= 68; y++) {
            if (canStandAt(wDiagDeep, 14, y, 12)) { upperGoalY = y; break; }
        }
        final int targetUpperY = upperGoalY;
        boolean walkedDiag32 = deepStartY > 0 && upperGoalY > 0 && canPlayerWalk3D(
            wDiagDeep, 4, deepStartY, -2,
            p -> p[0] == 14 && p[1] == targetUpperY && p[2] == 12,
            -46, 26, 24, 70, -46, 26);
        check("S14 Diagonal 45-deg deep escalator (level=-5;-1, >32b rise) under sloped street across chunks has 0 wall-facing stairs and full 3D walkability",
            wallFacingStairs == 0 && walkedDiag32,
            "wallFacingStairs=" + wallFacingStairs + " deepStartY=" + deepStartY
                + " upperGoalY=" + upperGoalY + " walkedDiag32=" + walkedDiag32);

        // S15 (NW50 Fix 5a): Pitched gabled roof (roof:shape=gabled, roof:height=5, height=20 -> wallHeight=15)
        // clears overhanging tree leaves BEFORE roof placement and preserves full pitched roof peak (Y=86..90)!
        TestWorld wRoof = new TestWorld();
        wRoof.fillTerrain(0, 31, 0, 31, (x, z) -> 70);
        for (int x = 7; x <= 19; x++) {
            for (int z = 7; z <= 17; z++) {
                wRoof.set(x, 86, z, Blocks.OAK_LEAVES.defaultBlockState());
                wRoof.set(x, 91, z, Blocks.OAK_LEAVES.defaultBlockState());
            }
        }
        OsmStructure gabledHouse = new OsmStructure(
            StructureType.BUILDING, "residential", "Gabled Hampstead House",
            new OsmNode[]{geoOf(6, 6), geoOf(20, 6), geoOf(20, 18), geoOf(6, 18), geoOf(6, 6)},
            true, 9701L, "brick", 3, 20.0f, "gabled", "slate", null, 0, false,
            0, 5.0f, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructureGenerator genRoof = new OsmStructureGenerator(null, flatTdf70, TerraWorldConfig.DEFAULT);
        for (int cx = 0; cx <= 1; cx++) {
            for (int cz = 0; cz <= 1; cz++) {
                genRoof.generateStructuresFromList(null, new TestChunk(cx, cz, wRoof), List.of(gabledHouse));
            }
        }
        int pitchedRoofBlocksAboveWall = 0;
        boolean anyLeavesLeftAbove = false;
        for (int x = 7; x <= 19; x++) {
            for (int z = 7; z <= 17; z++) {
                for (int y = 86; y <= 92; y++) {
                    BlockState bs = wRoof.get(x, y, z);
                    if (bs.is(Blocks.OAK_LEAVES)) anyLeavesLeftAbove = true;
                    else if (!bs.isAir()) pitchedRoofBlocksAboveWall++;
                }
            }
        }
        check("S15 Gabled building roof clears overhanging foliage and preserves intact pitched roof above wallHeight (never wiped to AIR)",
            !anyLeavesLeftAbove && pitchedRoofBlocksAboveWall >= 80,
            "anyLeavesLeftAbove=" + anyLeavesLeftAbove + " pitchedRoofBlocksAboveWall=" + pitchedRoofBlocksAboveWall);

        // S16 (NW50 Fix 5b & 5c): Multi-chunk commercial building on a steep 7-block hillside (Y=70..77)
        // facing an East street (x=27): uniform flat floors across all 4 chunks, solid downhill foundation,
        // openable DARK_OAK_DOOR oriented WEST (inward from East street, never IRON_DOOR or hardcoded NORTH),
        // and full 3D player walkability from street -> ground floor -> Floor 1 -> Floor 2!
        FlatOrSlopedTdf steepHillTdf = new FlatOrSlopedTdf((x, z) -> 70 + Math.max(0, Math.min(7, (24 - z) / 3)));
        TestWorld wHillBldg = new TestWorld();
        wHillBldg.fillTerrain(0, 31, 0, 31, (x, z) -> 70 + Math.max(0, Math.min(7, (24 - z) / 3)));
        OsmStructure eastStreet = new OsmStructure(
            StructureType.ROAD, "residential", "High Street",
            new OsmNode[]{geoOf(27, 2), geoOf(27, 26)},
            false, 9801L, "asphalt", 0, 0, null, null, "asphalt", 2, false,
            0, 0, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructure hillCommBldg = new OsmStructure(
            StructureType.BUILDING, "commercial", "Hillside Shop",
            new OsmNode[]{geoOf(8, 6), geoOf(24, 6), geoOf(24, 22), geoOf(8, 22), geoOf(8, 6)},
            true, 9802L, null, 3, 19.0f, "hipped", null, null, 0, false,
            0, 4.0f, 0, null, null, false, 0, 0, false, false,
            OsmStructureIndex.BridgeStructure.BEAM);
        OsmStructureGenerator genHillBldg = new OsmStructureGenerator(null, steepHillTdf, TerraWorldConfig.DEFAULT);
        for (int cx = 0; cx <= 1; cx++) {
            for (int cz = 0; cz <= 1; cz++) {
                genHillBldg.generateStructuresFromList(null, new TestChunk(cx, cz, wHillBldg),
                    Arrays.asList(eastStreet, hillCommBldg));
            }
        }
        Set<Integer> groundFloorYs = new HashSet<>();
        int westDoors = 0, ironDoors = 0;
        int doorX = -1, doorZ = -1, doorBaseY = -1;
        for (int x = 8; x <= 24; x++) {
            for (int z = 6; z <= 22; z++) {
                for (int y = 68; y <= 82; y++) {
                    BlockState bs = wHillBldg.get(x, y, z);
                    if (bs.is(Blocks.IRON_DOOR)) ironDoors++;
                    if (bs.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                            && bs.getValue(net.minecraft.world.level.block.DoorBlock.HALF)
                                == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER) {
                        if (bs.getValue(net.minecraft.world.level.block.DoorBlock.FACING) == Direction.WEST) {
                            westDoors++;
                            doorX = x; doorZ = z; doorBaseY = y - 1;
                        }
                    }
                }
            }
        }
        // Check interior floor slab uniformity across both North (z=9, chunk 0, uphill terrain Y=75)
        // and South (z=19, chunk 1, downhill terrain Y=71)!
        for (int zCheck : new int[]{9, 19}) {
            for (int y = 69; y <= 78; y++) {
                BlockState fl = wHillBldg.get(12, y, zCheck);
                if (!fl.isAir() && !fl.is(Blocks.STONE)
                        && wHillBldg.get(12, y + 1, zCheck).isAir()
                        && wHillBldg.get(12, y + 2, zCheck).isAir()) {
                    groundFloorYs.add(y);
                    break;
                }
            }
        }
        // Check downhill corner (z=21, where terrain is Y=71 while door midpoint z=14 terrain is Y=73) has solid foundation
        boolean solidFoundation = doorBaseY > 0 && !wHillBldg.get(16, doorBaseY - 1, 21).isAir()
            && !wHillBldg.get(16, 71, 21).isAir();
        final int f1Y = doorBaseY + 5;
        final int f2Y = doorBaseY + 10;
        // Walk from outside the East front door (doorX + 1, outdoor ground Y, doorZ) through the openable door up to Floor 2!
        int outsideY = -1;
        if (doorX > 0) {
            for (int y = doorBaseY - 1; y <= doorBaseY + 1; y++) {
                if (canStandAt(wHillBldg, doorX + 1, y, doorZ)) { outsideY = y; break; }
            }
        }
        boolean walkedStreetToTopFloor = outsideY > 0 && canPlayerWalk3D(
            wHillBldg, doorX + 1, outsideY, doorZ,
            p -> p[1] == f2Y && p[0] >= 10 && p[0] <= 22,
            6, 28, 68, 92, 4, 24)
            && canPlayerWalk3D(
                wHillBldg, doorX + 1, outsideY, doorZ,
                p -> p[1] == f1Y && p[0] >= 10 && p[0] <= 22,
                6, 28, 68, 92, 4, 24);
        check("S16 Multi-chunk hillside commercial building has 1 uniform floor Y across 7-block slope, solid foundation, WEST-oriented openable DARK_OAK_DOOR (0 IRON_DOOR), and 3D walkability from street to Floor 2",
            groundFloorYs.size() == 1 && ironDoors == 0 && westDoors >= 1
                && solidFoundation && walkedStreetToTopFloor,
            "groundFloorYs=" + groundFloorYs + " ironDoors=" + ironDoors + " westDoors=" + westDoors
                + " solidFoundation=" + solidFoundation + " outsideY=" + outsideY
                + " doorBaseY=" + doorBaseY + " walkedStreetToTopFloor=" + walkedStreetToTopFloor);
    }

    private static boolean isPassableForPlayer(BlockState s) {
        if (s.isAir() || s.is(Blocks.RAIL)) return true;
        // Players can open any wooden DoorBlock by hand, whereas IRON_DOOR is impassable without redstone!
        return (s.getBlock() instanceof net.minecraft.world.level.block.DoorBlock)
            && !s.is(Blocks.IRON_DOOR);
    }

    private static boolean canStandAt(TestWorld w, int x, int y, int z) {
        return !isPassableForPlayer(w.get(x, y, z))
            && isPassableForPlayer(w.get(x, y + 1, z))
            && isPassableForPlayer(w.get(x, y + 2, z));
    }

    private static boolean canPlayerWalk3D(
            TestWorld w,
            int startX, int startFloorY, int startZ,
            java.util.function.Predicate<int[]> isGoal,
            int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        if (!canStandAt(w, startX, startFloorY, startZ)) return false;
        java.util.ArrayDeque<int[]> q = new java.util.ArrayDeque<>();
        Set<Long> visited = new HashSet<>();
        int[] init = new int[]{startX, startFloorY, startZ};
        q.add(init);
        visited.add((((long) startX & 0xFFFFFL) << 40) | (((long) startFloorY & 0xFFFFFL) << 20) | ((long) startZ & 0xFFFFFL));
        int[][] dirs = new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        while (!q.isEmpty()) {
            int[] cur = q.poll();
            if (isGoal.test(cur)) return true;
            int x = cur[0], y = cur[1], z = cur[2];
            for (int[] d : dirs) {
                int nx = x + d[0], nz = z + d[1];
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = y + dy;
                    if (ny < minY || ny > maxY) continue;
                    if (!canStandAt(w, nx, ny, nz)) continue;
                    // Stepping up (+1) requires head clearance above current cell at y+3;
                    // stepping down (-1) requires head clearance above next cell at y+2!
                    if (dy == 1 && !isPassableForPlayer(w.get(x, y + 3, z))) continue;
                    if (dy == -1 && !isPassableForPlayer(w.get(nx, y + 2, nz))) continue;
                    long k = (((long) nx & 0xFFFFFL) << 40) | (((long) ny & 0xFFFFFL) << 20) | ((long) nz & 0xFFFFFL);
                    if (visited.add(k)) {
                        q.add(new int[]{nx, ny, nz});
                    }
                }
            }
        }
        return false;
    }

    private static double latOfZ(double z) {
        return (-z) / 111320.0;
    }

    private static double lonOfX(double x) {
        return x / 111320.0;
    }

    private static void runPart2OsmAttributionAndMappingSuite() {
        try {
            java.nio.file.Path tempWorld = java.nio.file.Files.createTempDirectory("terra_osm_attr_test_");
            OsmBlockAttributionIndex.clearMemoryForTests();
            OsmBlockAttributionIndex.setWorldRoot(tempWorld);
            OsmBlockMappingRegistry.reload();

            // ── S17: Overpass JSON parsing of vertex nodeIds, rawTags, entrance=* nodes & NODE_FEATURE stacks ──
            String overpassJson = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 700100,
                      "nodes": [880001, 880002, 880003, 880004, 880001],
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "building": "apartments",
                        "name": "Northgate House",
                        "building:levels": "2",
                        "building:material": "sandstone",
                        "roof:material": "copper"
                      }
                    },
                    {
                      "type": "node",
                      "id": 700150,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": {
                        "entrance": "main",
                        "door": "hinged"
                      }
                    },
                    {
                      "type": "way",
                      "id": 700200,
                      "nodes": [880010, 880011],
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "highway": "pedestrian",
                        "name": "Market Cobbles",
                        "surface": "cobblestone",
                        "width": "3"
                      }
                    },
                    {
                      "type": "node",
                      "id": 700300,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": {
                        "highway": "traffic_signals"
                      }
                    },
                    {
                      "type": "node",
                      "id": 700301,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": {
                        "amenity": "bench"
                      }
                    }
                  ]
                }
                """.formatted(
                    latOfZ(3.0), lonOfX(3.0),
                    latOfZ(3.0), lonOfX(11.0),
                    latOfZ(11.0), lonOfX(11.0),
                    latOfZ(11.0), lonOfX(3.0),
                    latOfZ(3.0), lonOfX(3.0),
                    // Mapped entrance=main node on NORTH wall (x=7.5, z=3.0), opposite the south road!
                    latOfZ(3.0), lonOfX(7.5),
                    // South pedestrian road (z=14.5, x=1..14)
                    latOfZ(14.5), lonOfX(1.0),
                    latOfZ(14.5), lonOfX(14.0),
                    // Traffic signal node at (x=14.5, z=5.5) -> exact integer block (14, 5)
                    latOfZ(5.5), lonOfX(14.5),
                    // Bench node at (x=14.5, z=8.5) -> exact integer block (14, 8)
                    latOfZ(8.5), lonOfX(14.5)
                );

            OsmStructureIndex idx = new OsmStructureIndex();
            OsmStructureIndex.StructureTile tile = idx.parseOsmJson(overpassJson);
            List<OsmStructure> parsed = Arrays.asList(tile.structures);

            OsmStructure bldg = null, road = null, sigNode = null, benchNode = null;
            for (OsmStructure s : parsed) {
                if (s.osmId == 700100L) bldg = s;
                else if (s.osmId == 700200L) road = s;
                else if (s.osmId == 700300L) sigNode = s;
                else if (s.osmId == 700301L) benchNode = s;
            }
            check("S17a Overpass JSON preserves osmElementType, vertex nodeIds, rawTags, attached entranceNodes, and NODE_FEATURE classification",
                bldg != null && "way".equals(bldg.osmElementType)
                    && bldg.nodes.length == 5 && bldg.nodes[0].nodeId == 880001L && bldg.nodes[2].nodeId == 880003L
                    && "sandstone".equals(bldg.rawTags.get("building:material"))
                    && bldg.entranceNodes.length == 1 && bldg.entranceNodes[0].nodeId == 700150L
                    && sigNode != null && sigNode.type == StructureType.NODE_FEATURE
                    && "node".equals(sigNode.osmElementType) && "traffic_signals".equals(sigNode.subType)
                    && benchNode != null && benchNode.type == StructureType.NODE_FEATURE,
                "bldg=" + bldg + " sigNode=" + sigNode + " benchNode=" + benchNode);

            FlatOrSlopedTdf flatTdf = new FlatOrSlopedTdf((bx, bz) -> 70);
            OsmStructureGenerator gen = new OsmStructureGenerator(null, flatTdf, TerraWorldConfig.DEFAULT);

            TestWorld world = new TestWorld();
            world.fillTerrain(-16, 31, -16, 31, (bx, bz) -> 70);
            TestChunk chunk0 = new TestChunk(0, 0, world);
            gen.generateStructuresFromList(null, chunk0, parsed);

            // Check mapped entrance=main door on NORTH wall (z=3, x in 6..8, y=71) & NO door on south wall (z=10)!
            boolean northEntranceDoor = false;
            boolean southWallDoor = false;
            for (int x = 5; x <= 9; x++) {
                if (world.get(x, 71, 3).getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
                    northEntranceDoor = true;
                }
                if (world.get(x, 71, 10).getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
                    southWallDoor = true;
                }
            }
            // Check JSON default tag mapping: building:material=sandstone -> SMOOTH_SANDSTONE walls,
            // surface=cobblestone -> COBBLESTONE road surface, traffic_signals -> IRON_BARS x3 + REDSTONE_LAMP,
            // bench -> 1x1 OAK_STAIRS!
            BlockState wallSample = world.get(5, 71, 3);
            BlockState roadSample = world.get(7, 70, 14);
            BlockState sigBase = world.get(14, 71, 5);
            BlockState sigMid = world.get(14, 72, 5);
            BlockState sigTop = world.get(14, 73, 5);
            BlockState benchBlk = world.get(14, 71, 8);
            boolean benchCrisp1x1 = world.get(13, 71, 8).isAir() && world.get(15, 71, 8).isAir()
                && world.get(14, 71, 7).isAir() && world.get(14, 71, 9).isAir();

            check("S17b Mapped entrance=main node places DoorBlock on North wall (overriding south road), default JSON maps sandstone walls + cobblestone road + crisp 1x1 traffic signal & bench prefabs",
                northEntranceDoor && !southWallDoor
                    && wallSample.is(Blocks.SMOOTH_SANDSTONE)
                    && roadSample.is(Blocks.COBBLESTONE)
                    && sigBase.is(Blocks.POLISHED_BLACKSTONE_WALL)
                    && sigMid.is(Blocks.IRON_BARS)
                    && sigTop.is(Blocks.REDSTONE_LAMP)
                    && benchBlk.is(Blocks.SPRUCE_STAIRS) && benchCrisp1x1,
                "northDoor=" + northEntranceDoor + " southDoor=" + southWallDoor
                    + " wall=" + wallSample + " road=" + roadSample
                    + " sig=" + sigBase + "/" + sigMid + "/" + sigTop + " bench=" + benchBlk + " crisp1x1=" + benchCrisp1x1);

            // ── S19: Binary region attribution persistence, reload from disk & vertex nodeId resolution ──
            OsmBlockAttributionIndex.flushAll();
            java.nio.file.Path regionFile = tempWorld
                .resolve("data").resolve("terra_osm_attribution").resolve("regions").resolve("r.0.0.bin");
            boolean regionWritten = java.nio.file.Files.exists(regionFile)
                && java.nio.file.Files.size(regionFile) > 32L;

            // Wipe in-memory cache completely and re-mount tempWorld so lookups read strictly from r.0.0.bin!
            OsmBlockAttributionIndex.clearMemoryForTests();
            OsmBlockAttributionIndex.setWorldRoot(tempWorld);

            BlockPos wallPos = new BlockPos(5, 72, 3);
            OsmBlockAttributionIndex.LookupResult wallAttr =
                OsmBlockAttributionIndex.lookup(wallPos, world.get(5, 72, 3));
            BlockPos cornerPos = new BlockPos(3, 72, 3);
            OsmBlockAttributionIndex.LookupResult cornerAttr =
                OsmBlockAttributionIndex.lookup(cornerPos, world.get(3, 72, 3));
            BlockPos roadPos = new BlockPos(7, 70, 14);
            OsmBlockAttributionIndex.LookupResult roadAttr =
                OsmBlockAttributionIndex.lookup(roadPos, world.get(7, 70, 14));
            BlockPos sigPos = new BlockPos(14, 73, 5);
            OsmBlockAttributionIndex.LookupResult sigAttr =
                OsmBlockAttributionIndex.lookup(sigPos, world.get(14, 73, 5));
            OsmBlockAttributionIndex.LookupResult naturalTerrainAttr =
                OsmBlockAttributionIndex.lookup(new BlockPos(1, 65, 1), world.get(1, 65, 1));

            check("S19 Binary attribution region r.0.0.bin persists & reloads way/node IDs, OSM URLs, raw tags, and exact vertex nodeId (880001) while returning null for natural terrain",
                regionWritten
                    && wallAttr != null && wallAttr.feature().osmId() == 700100L
                    && "https://www.openstreetmap.org/way/700100".equals(wallAttr.feature().osmUrl())
                    && "Northgate House".equals(wallAttr.feature().name())
                    && "copper".equals(wallAttr.feature().tags().get("roof:material"))
                    && !wallAttr.modifiedByPlayer()
                    && cornerAttr != null && cornerAttr.feature().osmId() == 700100L
                    && cornerAttr.vertexNodeId() == 880001L
                    && roadAttr != null && roadAttr.feature().osmId() == 700200L
                    && sigAttr != null && sigAttr.feature().osmId() == 700300L
                    && "https://www.openstreetmap.org/node/700300".equals(sigAttr.feature().osmUrl())
                    && sigAttr.vertexNodeId() == 700300L
                    && naturalTerrainAttr == null,
                "regionWritten=" + regionWritten + " wallAttr=" + wallAttr + " cornerAttr=" + cornerAttr
                    + " roadAttr=" + roadAttr + " sigAttr=" + sigAttr + " natural=" + naturalTerrainAttr);

            // ── S20: Player-modification detection & surgical per-osmId feature removal ──
            // Player replaces (5, 72, 3) on building 700100 with DIAMOND_BLOCK!
            world.set(5, 72, 3, Blocks.DIAMOND_BLOCK.defaultBlockState());
            OsmBlockAttributionIndex.LookupResult editedLookup =
                OsmBlockAttributionIndex.lookup(wallPos, world.get(5, 72, 3));

            int removedCount = OsmBlockAttributionIndex.removeFeatureBlocksInChunk(chunk0, 700100L);
            boolean playerBlockPreserved = world.get(5, 72, 3).is(Blocks.DIAMOND_BLOCK);
            boolean untouchedBuildingCleared = world.get(3, 72, 3).isAir() && world.get(6, 72, 3).isAir();
            boolean adjacentRoadAndSignalIntact = world.get(7, 70, 14).is(Blocks.COBBLESTONE)
                && world.get(14, 73, 5).is(Blocks.REDSTONE_LAMP);

            check("S20 Player-modified block is detected (modifiedByPlayer=true) and preserved during surgical removal of way/700100 while untouched building blocks clear and adjacent road/signals stay intact",
                editedLookup != null && editedLookup.modifiedByPlayer()
                    && removedCount > 50
                    && playerBlockPreserved
                    && untouchedBuildingCleared
                    && adjacentRoadAndSignalIntact,
                "editedLookup=" + editedLookup + " removedCount=" + removedCount
                    + " playerPreserved=" + playerBlockPreserved
                    + " cleared=" + untouchedBuildingCleared
                    + " roadAndSigIntact=" + adjacentRoadAndSignalIntact);

            // ── S18: Custom user JSON tag & node prefab overrides with BlockState properties + live reload ──
            String customMappingJson = """
                {
                  "tagBlockOverrides": [
                    {
                      "role": "building_wall",
                      "match": { "building": "castle", "historic": "keep" },
                      "block": "minecraft:mossy_stone_bricks"
                    },
                    {
                      "role": "road_surface",
                      "match": { "highway": "service", "surface": "basalt_sett" },
                      "block": "minecraft:polished_basalt[axis=x]"
                    }
                  ],
                  "nodePrefabs": [
                    {
                      "subType": "flagpole",
                      "match": { "man_made": "flagpole" },
                      "blocks": [
                        "minecraft:oak_fence",
                        "minecraft:oak_fence",
                        "minecraft:blue_wool"
                      ]
                    }
                  ]
                }
                """;
            OsmBlockMappingRegistry.loadFromJsonString(customMappingJson);

            String customOverpass = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 710001,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "building": "castle",
                        "historic": "keep",
                        "building:levels": "2"
                      }
                    },
                    {
                      "type": "way",
                      "id": 710002,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "highway": "service",
                        "surface": "basalt_sett",
                        "width": "3"
                      }
                    },
                    {
                      "type": "node",
                      "id": 710003,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": {
                        "man_made": "flagpole"
                      }
                    }
                  ]
                }
                """.formatted(
                    latOfZ(2.0), lonOfX(2.0),
                    latOfZ(2.0), lonOfX(9.0),
                    latOfZ(9.0), lonOfX(9.0),
                    latOfZ(9.0), lonOfX(2.0),
                    latOfZ(2.0), lonOfX(2.0),
                    latOfZ(13.5), lonOfX(1.0),
                    latOfZ(13.5), lonOfX(14.0),
                    latOfZ(4.5), lonOfX(13.5)
                );

            List<OsmStructure> customParsed = Arrays.asList(idx.parseOsmJson(customOverpass).structures);
            TestWorld wCustom = new TestWorld();
            wCustom.fillTerrain(0, 15, 0, 15, (bx, bz) -> 70);
            TestChunk cCustom = new TestChunk(0, 0, wCustom);
            gen.generateStructuresFromList(null, cCustom, customParsed);

            BlockState customWall = wCustom.get(5, 72, 2);
            BlockState customRoad = wCustom.get(7, 70, 13);
            BlockState flagPole1 = wCustom.get(13, 71, 4);
            BlockState flagTop = wCustom.get(13, 73, 4);

            int reloadedRules = OsmBlockMappingRegistry.reload();
            java.nio.file.Path cfgPath = OsmBlockMappingRegistry.getActiveConfigPath();

            check("S18 Custom JSON tagBlockOverrides (with [axis=x] state property) and custom nodePrefabs (flagpole) render exact BlockStates, and reload() restores config file cleanly",
                customWall.is(Blocks.MOSSY_STONE_BRICKS)
                    && customRoad.is(Blocks.POLISHED_BASALT)
                    && customRoad.getValue(net.minecraft.world.level.block.RotatedPillarBlock.AXIS) == Direction.Axis.X
                    && flagPole1.is(Blocks.OAK_FENCE) && flagTop.is(Blocks.BLUE_WOOL)
                    && reloadedRules >= 15
                    && cfgPath != null && java.nio.file.Files.exists(cfgPath),
                "customWall=" + customWall + " customRoad=" + customRoad
                    + " flag=" + flagPole1 + "/" + flagTop + " reloadedRules=" + reloadedRules + " cfg=" + cfgPath);

            // Verify S17b Northgate House (8m facade) placed strictly ONE crisp single door (2 blocks: lower+upper), NOT 3 doors!
            int s17DoorBlocks = 0;
            for (int x = 3; x <= 11; x++) {
                for (int y = 71; y <= 72; y++) {
                    // Note: S20 removed Northgate House from chunk0; test crisp single vs double + SF cliff in S23 below!
                    if (world.get(x, y, 3).getBlock() instanceof net.minecraft.world.level.block.DoorBlock) s17DoorBlocks++;
                }
            }

            // ── S21: 4-way intersection centerline traffic_signals curb-slide + bench path orientation + post-tree bin survival ──
            String s21Json = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 720001,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "highway": "secondary", "lanes": "2" }
                    },
                    {
                      "type": "way",
                      "id": 720002,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "highway": "tertiary", "lanes": "2" }
                    },
                    {
                      "type": "node",
                      "id": 720003,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "highway": "traffic_signals" }
                    },
                    {
                      "type": "node",
                      "id": 720004,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "amenity": "bench" }
                    },
                    {
                      "type": "node",
                      "id": 720005,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "amenity": "waste_basket" }
                    },
                    {
                      "type": "way",
                      "id": 720006,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "barrier": "hedge" }
                    }
                  ]
                }
                """.formatted(
                    // E-W road along z=8.5
                    latOfZ(8.5), lonOfX(0.5),
                    latOfZ(8.5), lonOfX(15.5),
                    // N-S crossing road along x=8.5
                    latOfZ(0.5), lonOfX(8.5),
                    latOfZ(15.5), lonOfX(8.5),
                    // Traffic signal right on the 4-way intersection center vertex (8.5, 8.5)!
                    latOfZ(8.5), lonOfX(8.5),
                    // Bench at (2.5, 4.5): 4m north of E-W road (z=8.5) vs 6m west of N-S road (x=8.5) -> nearest road is SOUTH!
                    latOfZ(4.5), lonOfX(2.5),
                    // Waste basket at (13.5, 2.5) overlapping hedge way -> must survive hedge placement!
                    latOfZ(2.5), lonOfX(13.5),
                    latOfZ(2.5), lonOfX(12.0),
                    latOfZ(2.5), lonOfX(15.0)
                );
            List<OsmStructure> s21Parsed = Arrays.asList(idx.parseOsmJson(s21Json).structures);
            TestWorld w21 = new TestWorld();
            w21.fillTerrain(0, 15, 0, 15, (bx, bz) -> 70);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, w21), s21Parsed);

            int curbSignalLamps = 0;
            boolean signalNotInCenter = !w21.get(8, 73, 8).is(Blocks.REDSTONE_LAMP);
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    if (w21.get(x, 73, z).is(Blocks.REDSTONE_LAMP)
                            && w21.get(x, 71, z).is(Blocks.POLISHED_BLACKSTONE_WALL)) {
                        curbSignalLamps++;
                    }
                }
            }
            BlockState s21Bench = w21.get(2, 71, 4);
            boolean benchFacesSouthRoad = s21Bench.is(Blocks.SPRUCE_STAIRS)
                && s21Bench.getValue(StairBlock.FACING) == Direction.NORTH; // backrest NORTH => seat faces SOUTH road!
            boolean binSurvivedHedge = w21.get(13, 71, 2).is(Blocks.CAULDRON);

            check("S21 Centerline 4-way intersection traffic_signals slides onto street corner curb (1x1), bench rotates to face nearest road, and waste_basket survives overlapping hedge",
                curbSignalLamps == 1 && signalNotInCenter && benchFacesSouthRoad && binSurvivedHedge,
                "curbSignalLamps=" + curbSignalLamps + " notCenter=" + signalNotInCenter
                    + " bench=" + s21Bench + " binSurvived=" + binSurvivedHedge);

            // ── S22: King's Cross covered train_station vaulted shed + glass roof + arched track portal + indoor buffer_stop/switch/platform ──
            String s22Json = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 722001,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "building": "train_station",
                        "name": "King's Cross Shed",
                        "building:levels": "4",
                        "roof:material": "glass"
                      }
                    },
                    {
                      "type": "way",
                      "id": 722002,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "railway": "rail" }
                    },
                    {
                      "type": "way",
                      "id": 722003,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "railway": "platform", "width": "2" }
                    },
                    {
                      "type": "node",
                      "id": 722004,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "railway": "buffer_stop" }
                    },
                    {
                      "type": "node",
                      "id": 722005,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "railway": "switch" }
                    },
                    {
                      "type": "node",
                      "id": 722006,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "amenity": "bench" }
                    }
                  ]
                }
                """.formatted(
                    // Station building x=2..14, z=2..14 (4 levels -> wallHeight=20 -> roof at Y=90)
                    latOfZ(2.0), lonOfX(2.0),
                    latOfZ(2.0), lonOfX(14.0),
                    latOfZ(14.0), lonOfX(14.0),
                    latOfZ(14.0), lonOfX(2.0),
                    latOfZ(2.0), lonOfX(2.0),
                    // Surface railway entering through West wall (x=0.5 -> x=11.5 along z=7.5)
                    latOfZ(7.5), lonOfX(0.5),
                    latOfZ(7.5), lonOfX(11.5),
                    // Platform inside station beside track along z=10.5 (x=4..11)
                    latOfZ(10.5), lonOfX(4.0),
                    latOfZ(10.5), lonOfX(11.0),
                    // Buffer stop inside covered station at (11.5, 7.5)
                    latOfZ(7.5), lonOfX(11.5),
                    // Rail switch inside covered station on centerline (6.5, 7.5) -> nudges to shoulder while keeping rail!
                    latOfZ(7.5), lonOfX(6.5),
                    // Bench on indoor platform (8.5, 10.5) -> sits ON TOP of platform at Y=72!
                    latOfZ(10.5), lonOfX(8.5)
                );
            List<OsmStructure> s22Parsed = Arrays.asList(idx.parseOsmJson(s22Json).structures);
            TestWorld w22 = new TestWorld();
            w22.fillTerrain(0, 15, 0, 15, (bx, bz) -> 70);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, w22), s22Parsed);

            boolean glassRoof = w22.get(8, 90, 7).is(Blocks.GLASS);
            boolean vaultedOpenHall = w22.get(8, 75, 7).isAir()
                && w22.get(8, 80, 7).isAir()
                && w22.get(8, 85, 7).isAir();
            boolean westWallPortalOpen = w22.get(2, 71, 7).is(Blocks.RAIL)
                && w22.get(2, 72, 7).isAir()
                && w22.get(2, 73, 7).isAir()
                && !w22.get(2, 78, 7).isAir(); // masonry arch header above portal!
            boolean switchKeptRailIntact = w22.get(6, 71, 7).is(Blocks.RAIL);
            boolean switchLeverOnShoulder = w22.get(6, 71, 8).is(Blocks.LEVER) || w22.get(6, 71, 6).is(Blocks.LEVER);
            boolean indoorBufferPlaced = w22.get(11, 71, 7).is(Blocks.CHISELED_STONE_BRICKS)
                && w22.get(11, 72, 7).is(Blocks.RED_CONCRETE);
            boolean indoorPlatformAndBench = !w22.get(8, 71, 10).isAir()
                && w22.get(8, 72, 10).is(Blocks.SPRUCE_STAIRS);

            check("S22 Covered train_station builds open vaulted glass-roofed hall (no floor slabs blocking tracks), arched track portal, unbroken rail + shoulder switch lever, buffer_stop, and indoor platform + bench",
                glassRoof && vaultedOpenHall && westWallPortalOpen
                    && switchKeptRailIntact && switchLeverOnShoulder
                    && indoorBufferPlaced && indoorPlatformAndBench,
                "glassRoof=" + glassRoof + " vaulted=" + vaultedOpenHall + " portal=" + westWallPortalOpen
                    + " railIntact=" + switchKeptRailIntact + " shoulderLever=" + switchLeverOnShoulder
                    + " buffer=" + indoorBufferPlaced + " platBench=" + indoorPlatformAndBench);

            // ── S23: Paired [LEFT, RIGHT] double doors on wide facade + SF steep cliff uphill door step carving ──
            String s23Json = """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 723001,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "building": "apartments",
                        "building:levels": "3"
                      }
                    },
                    {
                      "type": "node",
                      "id": 723002,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "entrance": "main" }
                    },
                    {
                      "type": "way",
                      "id": 723003,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "highway": "residential",
                        "name": "Lombard Street",
                        "surface": "bricks",
                        "width": "4"
                      }
                    }
                  ]
                }
                """.formatted(
                    // 16m wide facade (x=0..15, z=2..10), entrance=main on uphill SOUTH wall (x=7.5, z=10.0)
                    latOfZ(2.0), lonOfX(0.5),
                    latOfZ(2.0), lonOfX(15.5),
                    latOfZ(10.0), lonOfX(15.5),
                    latOfZ(10.0), lonOfX(0.5),
                    latOfZ(2.0), lonOfX(0.5),
                    latOfZ(10.0), lonOfX(7.5),
                    // Uphill Lombard St brick road at z=12.5
                    latOfZ(12.5), lonOfX(0.5),
                    latOfZ(12.5), lonOfX(15.5)
                );
            List<OsmStructure> s23Parsed = Arrays.asList(idx.parseOsmJson(s23Json).structures);
            // Steep Russian Hill terrain: z=2 is Y=70, z=12 is Y=81 (11b cliff -> flatGroundY clamps below uphill street!)
            FlatOrSlopedTdf sfCliffTdf = new FlatOrSlopedTdf((bx, bz) -> 70 + Math.max(0, bz - 1));
            OsmStructureGenerator sfGen = new OsmStructureGenerator(null, sfCliffTdf, TerraWorldConfig.DEFAULT);
            TestWorld w23 = new TestWorld();
            w23.fillTerrain(-2, 18, -2, 18, (bx, bz) -> 70 + Math.max(0, bz - 1));
            sfGen.generateStructuresFromList(null, new TestChunk(0, 0, w23), s23Parsed);

            int lowerDoorCount = 0;
            boolean hasLeftHinge = false, hasRightHinge = false;
            boolean allDoorsUnblockedOutside = true;
            for (int x = 0; x < 16; x++) {
                for (int y = 70; y <= 85; y++) {
                    BlockState st = w23.get(x, y, 9);
                    BlockState st10 = w23.get(x, y, 10);
                    BlockState dSt = st.getBlock() instanceof net.minecraft.world.level.block.DoorBlock ? st
                        : (st10.getBlock() instanceof net.minecraft.world.level.block.DoorBlock ? st10 : null);
                    int dz = (dSt == st) ? 9 : 10;
                    if (dSt != null && dSt.getValue(net.minecraft.world.level.block.DoorBlock.HALF)
                            == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER) {
                        lowerDoorCount++;
                        var h = dSt.getValue(net.minecraft.world.level.block.DoorBlock.HINGE);
                        if (h == net.minecraft.world.level.block.state.properties.DoorHingeSide.LEFT) hasLeftHinge = true;
                        if (h == net.minecraft.world.level.block.state.properties.DoorHingeSide.RIGHT) hasRightHinge = true;
                        if (!w23.get(x, y, dz + 1).isAir() || !w23.get(x, y + 1, dz + 1).isAir()) {
                            allDoorsUnblockedOutside = false;
                        }
                    }
                }
            }
            boolean lombardRedBricks = false;
            for (int y = 78; y <= 84; y++) {
                if (w23.get(8, y, 12).is(Blocks.BRICKS)) lombardRedBricks = true;
            }
            check("S23 Wide facade places paired 2-block [LEFT, RIGHT] double door (never 3 left-hinged doors), carves walkable porch into steep uphill SF cliff, and renders Lombard St surface=bricks as red BRICKS",
                lowerDoorCount == 2 && hasLeftHinge && hasRightHinge && allDoorsUnblockedOutside && lombardRedBricks,
                "lowerDoors=" + lowerDoorCount + " left=" + hasLeftHinge + " right=" + hasRightHinge
                    + " unblockedOutside=" + allDoorsUnblockedOutside + " lombardBricks=" + lombardRedBricks);

            // ── S24: Painted vs unpainted respectBuildingColour + v1->v2 config auto-migration ──
            BlockState unpaintedBrick = OsmBlockMappingRegistry.resolveTagOverride(
                OsmBlockMappingRegistry.ROLE_BUILDING_WALL,
                java.util.Map.of("building:material", "brick"));
            BlockState paintedWhiteBrick = OsmBlockMappingRegistry.resolveTagOverride(
                OsmBlockMappingRegistry.ROLE_BUILDING_WALL,
                java.util.Map.of("building:material", "brick", "building:colour", "white"));
            BlockState glassSkyscraper = OsmBlockMappingRegistry.resolveTagOverride(
                OsmBlockMappingRegistry.ROLE_BUILDING_WALL,
                java.util.Map.of("building:material", "glass", "building:colour", "blue"));

            check("S24 Unpainted building:material=brick maps to BRICKS, painted brick (building:colour=white) yields to facade colour, and building:material=glass maps to LIGHT_BLUE_STAINED_GLASS",
                unpaintedBrick != null && unpaintedBrick.is(Blocks.BRICKS)
                    && paintedWhiteBrick == null
                    && glassSkyscraper != null && glassSkyscraper.is(Blocks.LIGHT_BLUE_STAINED_GLASS),
                "unpainted=" + unpaintedBrick + " painted=" + paintedWhiteBrick + " glass=" + glassSkyscraper);

            // ── S25: DEFLATE v2 region compression size + v1 legacy region read backwards compatibility ──
            OsmBlockAttributionIndex.clearMemoryForTests();
            java.nio.file.Path tempWorldV2 = java.nio.file.Files.createTempDirectory("terra_osm_attr_v2_");
            OsmBlockAttributionIndex.setWorldRoot(tempWorldV2);
            sfGen.generateStructuresFromList(null, new TestChunk(0, 0, w23), s23Parsed);
            OsmBlockAttributionIndex.flushAll();
            java.nio.file.Path v2Bin = tempWorldV2
                .resolve("data").resolve("terra_osm_attribution").resolve("regions").resolve("r.0.0.bin");
            long v2Bytes = java.nio.file.Files.size(v2Bin);

            // Write a synthetic legacy VERSION=1 raw uncompressed region r.1.1.bin (chunk [32, 32])
            java.nio.file.Path v1Bin = tempWorldV2
                .resolve("data").resolve("terra_osm_attribution").resolve("regions").resolve("r.1.1.bin");
            int sampleStateId = OsmBlockAttributionIndex.stateIdOf(Blocks.BRICKS.defaultBlockState());
            try (java.io.DataOutputStream dos = new java.io.DataOutputStream(
                    java.nio.file.Files.newOutputStream(v1Bin))) {
                dos.writeInt(0x54504F41); // MAGIC
                dos.writeInt(1);          // VERSION_V1_RAW = 1
                dos.writeInt(1);          // 1 chunk
                dos.writeInt(0);          // local chunk (0, 0) => world chunk (32, 32) => block (512, 70, 512)
                dos.writeShort(1);        // 1 palette entry
                dos.writeLong(402111597L);
                dos.writeUTF("way");
                dos.writeUTF("ROAD");
                dos.writeUTF("residential");
                dos.writeUTF("Legacy V1 Lombard St");
                dos.writeLong(100L);
                dos.writeLong(101L);
                dos.writeShort(1);
                dos.writeUTF("surface");
                dos.writeUTF("bricks");
                dos.writeInt(1);          // 1 block entry
                dos.writeInt(OsmBlockAttributionIndex.packLocalPos(512, 70, 512));
                dos.writeShort(0);
                dos.writeInt(sampleStateId);
                dos.writeLong(0L);
            }
            OsmBlockAttributionIndex.clearMemoryForTests();
            OsmBlockAttributionIndex.setWorldRoot(tempWorldV2);
            OsmBlockAttributionIndex.LookupResult v1Read = OsmBlockAttributionIndex.lookup(
                new BlockPos(512, 70, 512), Blocks.BRICKS.defaultBlockState());

            check("S25 DEFLATE v2 attribution region shrinks ~40 KB chunk to < 5.5 KB (>8x compression) and legacy v1 uncompressed regions still load 100% intact",
                v2Bytes > 16L && v2Bytes < 5500L
                    && v1Read != null && v1Read.feature().osmId() == 402111597L
                    && "Legacy V1 Lombard St".equals(v1Read.feature().name())
                    && !v1Read.modifiedByPlayer(),
                "v2Bytes=" + v2Bytes + " v1Read=" + v1Read);

            OsmBlockAttributionIndex.clearMemoryForTests();

            // ── S26: VERSION=3 Per-Block Elevation Blueprint + Provisional Swap Cleanup + Non-OSM URL Guard ──
            java.nio.file.Path tempWorldV3 = java.nio.file.Files.createTempDirectory("terra_osm_attr_v3_");
            OsmBlockAttributionIndex.setWorldRoot(tempWorldV3);
            short[] gY = new short[256];
            short[] wY = new short[256];
            int[] eCm = new int[256];
            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    int idx16 = OsmBlockAttributionIndex.columnIndex(lx, lz);
                    gY[idx16] = (short) (72 + lx);
                    wY[idx16] = (lx < 4) ? (short) 64 : OsmBlockAttributionIndex.NO_WATER_Y;
                    eCm[idx16] = 1435 + lx * 100; // 14.35 m + lx
                }
            }
            OsmBlockAttributionIndex.recordChunkElevation(new net.minecraft.world.level.ChunkPos(0, 0), gY, wY, eCm);
            // Record one provisional Overture block (negative id) and one real OSM block via generator capture
            OsmStructure overturePreview = new OsmStructure(
                StructureType.BUILDING, "residential", "Preview House",
                new OsmNode[]{geoOf(2, 2), geoOf(6, 2), geoOf(6, 6), geoOf(2, 6), geoOf(2, 2)},
                true, -888001L, "brick", 2, 8.0, "gabled", null, null, 0, false);
            overturePreview.osmElementType = "overture";
            OsmStructure realOsmBench = new OsmStructure(
                StructureType.NODE_FEATURE, "bench", null,
                new OsmNode[]{geoOf(12, 12)},
                false, 999001L, null, 0, 0, null, null, null, 0, false);
            realOsmBench.osmElementType = "node";
            realOsmBench.rawTags = java.util.Map.of("amenity", "bench");
            TestWorld wOv = new TestWorld();
            wOv.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wOv),
                java.util.List.of(overturePreview, realOsmBench));
            OsmBlockAttributionIndex.flushAll();
            OsmBlockAttributionIndex.clearMemoryForTests();
            OsmBlockAttributionIndex.setWorldRoot(tempWorldV3);

            OsmBlockAttributionIndex.ColumnElevation col5 = OsmBlockAttributionIndex.lookupElevation(5, 3);
            OsmBlockAttributionIndex.ColumnElevation col1 = OsmBlockAttributionIndex.lookupElevation(1, 3);
            BlockPos ovWallPos = null;
            for (int x = 2; x <= 6 && ovWallPos == null; x++) {
                for (int z = 2; z <= 6 && ovWallPos == null; z++) {
                    if (!wOv.get(x, 71, z).isAir()) {
                        OsmBlockAttributionIndex.LookupResult cand =
                            OsmBlockAttributionIndex.lookup(new BlockPos(x, 71, z), wOv.get(x, 71, z));
                        if (cand != null && cand.feature().osmId() == -888001L) {
                            ovWallPos = new BlockPos(x, 71, z);
                        }
                    }
                }
            }
            OsmBlockAttributionIndex.LookupResult ovLookBefore = ovWallPos != null
                ? OsmBlockAttributionIndex.lookup(ovWallPos, wOv.get(ovWallPos.getX(), 71, ovWallPos.getZ()))
                : null;
            boolean ovUrlNull = ovLookBefore != null && ovLookBefore.feature().osmUrl() == null;
            OsmBlockAttributionIndex.clearProvisionalBlocksInChunk(null, 0, 0);
            OsmBlockAttributionIndex.LookupResult ovLookAfter = ovWallPos != null
                ? OsmBlockAttributionIndex.lookup(ovWallPos, wOv.get(ovWallPos.getX(), 71, ovWallPos.getZ()))
                : null;
            OsmBlockAttributionIndex.LookupResult osmLookAfter = OsmBlockAttributionIndex.lookup(
                new BlockPos(12, 71, 12), wOv.get(12, 71, 12));
            OsmBlockAttributionIndex.ColumnElevation col5AfterSwap = OsmBlockAttributionIndex.lookupElevation(5, 3);

            check("S26 V3 elevation ledger persists 16x16 DEM elevation (cm), groundY, and waterY across disk reload, suppresses fake URLs on Overture/VIDA/MSFT, and clears provisional preview blocks while keeping real OSM & terrain grid",
                col5 != null && col5.groundY() == 77 && !col5.hasWater()
                    && Math.abs(col5.elevationMeters() - 19.35) < 0.001
                    && col5.deltaAboveGround(82) == 5
                    && col1 != null && col1.hasWater() && col1.waterY() == 64
                    && ovUrlNull && ovLookAfter == null
                    && osmLookAfter != null && osmLookAfter.feature().osmUrl() != null
                    && col5AfterSwap != null && col5AfterSwap.groundY() == 77,
                "col5=" + col5 + " ovBefore=" + ovLookBefore + " ovUrlNull=" + ovUrlNull
                    + " ovAfter=" + ovLookAfter + " osmAfter=" + osmLookAfter);
            OsmBlockAttributionIndex.clearMemoryForTests();

            // ── S27: King's Cross relation/7216547 (type=site) rejection + transportation monument protection + outer ring osmId ──
            double[] kcA = flatTdf.toGeo(1, 1);
            double[] kcB = flatTdf.toGeo(14, 14);
            double[] kcMid = flatTdf.toGeo(7, 7);
            String kcJson = String.format(java.util.Locale.ROOT, """
                {
                  "elements": [
                    {
                      "type": "relation",
                      "id": 7216547,
                      "members": [
                        {
                          "type": "way", "ref": 10, "role": "outer",
                          "geometry": [
                            {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                            {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                            {"lat": %.9f, "lon": %.9f}
                          ]
                        }
                      ],
                      "tags": { "type": "site", "building": "transportation", "name": "King's Cross Site" }
                    },
                    {
                      "type": "way",
                      "id": 260720558,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "building": "train_station", "name": "London King's Cross", "height": "22" }
                    },
                    {
                      "type": "node",
                      "id": 88001,
                      "lat": %.9f,
                      "lon": %.9f,
                      "tags": { "historic": "memorial", "memorial": "plaque", "name": "War Memorial Plaque" }
                    }
                  ]
                }
                """,
                kcA[1], kcA[0], kcA[1], kcB[0], kcB[1], kcB[0], kcB[1], kcA[0], kcA[1], kcA[0],
                kcA[1], kcA[0], kcA[1], kcB[0], kcB[1], kcB[0], kcB[1], kcA[0], kcA[1], kcA[0],
                kcMid[1], kcMid[0]);
            OsmStructureIndex kcIdx = new OsmStructureIndex();
            OsmStructureIndex.StructureTile kcTile = kcIdx.parseOsmJson(kcJson);
            boolean hasSiteRel = false;
            OsmStructure kcStation = null;
            for (OsmStructure st : kcTile.structures) {
                if (st.osmId == 7216547L) hasSiteRel = true;
                if (st.osmId == 260720558L) kcStation = st;
            }
            check("S27 Non-physical relation (type=site, e.g. King's Cross 7216547) is rejected and indoor memorial plaque never mutates train_station into monument",
                !hasSiteRel && kcStation != null && "train_station".equals(kcStation.subType),
                "hasSiteRel=" + hasSiteRel + " kcStationSub=" + (kcStation != null ? kcStation.subType : "null"));

            // ── S28: Berlin Alte Nationalgalerie S3DB parent->part inheritance + roof:shape=skillion sloped roof ──
            double[] ng1 = flatTdf.toGeo(2, 2);
            double[] ng2 = flatTdf.toGeo(13, 13);
            double[] ngp1 = flatTdf.toGeo(3, 3);
            double[] ngp2 = flatTdf.toGeo(12, 12);
            String ngJson = String.format(java.util.Locale.ROOT, """
                {
                  "elements": [
                    {
                      "type": "way",
                      "id": 313670733,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "building": "civic",
                        "building:material": "sandstone",
                        "building:colour": "#e2c6a9",
                        "name": "Alte Nationalgalerie"
                      }
                    },
                    {
                      "type": "way",
                      "id": 260815366,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": {
                        "building:part": "yes",
                        "height": "10",
                        "roof:shape": "skillion",
                        "roof:height": "4",
                        "roof:direction": "90"
                      }
                    }
                  ]
                }
                """,
                ng1[1], ng1[0], ng1[1], ng2[0], ng2[1], ng2[0], ng2[1], ng1[0], ng1[1], ng1[0],
                ngp1[1], ngp1[0], ngp1[1], ngp2[0], ngp2[1], ngp2[0], ngp2[1], ngp1[0], ngp1[1], ngp1[0]);
            OsmStructureIndex.StructureTile ngTile = kcIdx.parseOsmJson(ngJson);
            OsmStructure ngPart = null;
            for (OsmStructure st : ngTile.structures) {
                if (st.osmId == 260815366L) ngPart = st;
            }
            TestWorld wSkillion = new TestWorld();
            wSkillion.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wSkillion), java.util.Arrays.asList(ngTile.structures));
            int westTopY = -1, eastTopY = -1;
            for (int y = 90; y >= 72; y--) {
                if (westTopY < 0 && !wSkillion.get(4, y, 7).isAir()) westTopY = y;
                if (eastTopY < 0 && !wSkillion.get(11, y, 7).isAir()) eastTopY = y;
            }
            check("S28 S3DB building:part inherits parent sandstone/#e2c6a9/civic/parentOsmId and roof:shape=skillion (dir=90 E) slopes monotonically West->East",
                ngPart != null && "sandstone".equals(ngPart.material)
                    && "#e2c6a9".equals(ngPart.colour)
                    && "civic".equals(ngPart.subType)
                    && ngPart.parentOsmId == 313670733L
                    && westTopY > eastTopY,
                "ngPartMat=" + (ngPart != null ? ngPart.material : "null")
                    + " westTopY=" + westTopY + " eastTopY=" + eastTopY);

            // ── S29 & S30: Multi-source provenance tags + VIDA pocket gap-fill fix ──
            net.buildtheearth.terraplusplus.generator.osm.SourceCooperativeIndex.VidaBuilding vidaSample =
                new net.buildtheearth.terraplusplus.generator.osm.SourceCooperativeIndex.VidaBuilding(
                    new OsmNode[]{geoOf(2, 2), geoOf(6, 2), geoOf(6, 6), geoOf(2, 6), geoOf(2, 2)}, 16.0);
            OsmStructure vidaStruct = vidaSample.toOsmStructure();

            // Test needsVidaGapFill via reflection on AsyncStructureManager with 30 clustered OSM buildings + giant FOREST
            java.lang.reflect.Method needsVidaMethod = null;
            for (java.lang.reflect.Method m : net.buildtheearth.terraplusplus.generator.osm.AsyncStructureManager.class.getDeclaredMethods()) {
                if ("needsVidaGapFill".equals(m.getName())) {
                    m.setAccessible(true);
                    needsVidaMethod = m;
                    break;
                }
            }
            boolean vidaStillRunsOnPartialTown = false;
            if (needsVidaMethod != null) {
                Class<?> retryTaskCls = null;
                for (Class<?> c : net.buildtheearth.terraplusplus.generator.osm.AsyncStructureManager.class.getDeclaredClasses()) {
                    if ("RetryTask".equals(c.getSimpleName())) { retryTaskCls = c; break; }
                }
                if (retryTaskCls != null) {
                    java.lang.reflect.Constructor<?> ctor = retryTaskCls.getDeclaredConstructors()[0];
                    ctor.setAccessible(true);
                    Object taskObj = ctor.newInstance(1L, 17.40, 78.40, 0, 0);
                    java.util.List<OsmStructure> partialTown = new java.util.ArrayList<>();
                    // 30 buildings all in one corner [17.400 .. 17.401, 78.400 .. 78.401]
                    for (int bi = 0; bi < 30; bi++) {
                        double la = 17.4001 + (bi % 6) * 0.00015;
                        double lo = 78.4001 + (bi / 6) * 0.00015;
                        partialTown.add(new OsmStructure(
                            StructureType.BUILDING, "house", null,
                            new OsmNode[]{
                                new OsmNode(la, lo), new OsmNode(la + 0.00008, lo),
                                new OsmNode(la + 0.00008, lo + 0.00008), new OsmNode(la, lo + 0.00008),
                                new OsmNode(la, lo)
                            },
                            true, 5000L + bi, null, 2, 0, null, null, null, 0, false));
                    }
                    // Giant forest covering the whole 0.01 deg tile
                    partialTown.add(new OsmStructure(
                        StructureType.FOREST, "forest", null,
                        new OsmNode[]{
                            new OsmNode(17.40, 78.40), new OsmNode(17.41, 78.40),
                            new OsmNode(17.41, 78.41), new OsmNode(17.40, 78.41),
                            new OsmNode(17.40, 78.40)
                        },
                        true, 6000L, null, 0, 0, null, null, null, 0, false));
                    java.lang.reflect.Field osmResF = retryTaskCls.getDeclaredField("osmResult");
                    osmResF.setAccessible(true);
                    osmResF.set(taskObj, new OsmStructureIndex.StructureTile(
                        partialTown.toArray(new OsmStructure[0]), true));
                    net.buildtheearth.terraplusplus.generator.osm.AsyncStructureManager dummyMgr =
                        new net.buildtheearth.terraplusplus.generator.osm.AsyncStructureManager(
                            null, kcIdx, null, gen, flatTdf, TerraWorldConfig.DEFAULT, null);
                    vidaStillRunsOnPartialTown = (Boolean) needsVidaMethod.invoke(dummyMgr, taskObj);
                }
            }
            check("S29/S30 VIDA provenance uses 'vida' elementType and 30 clustered OSM buildings + giant forest polygon NO LONGER suppress VIDA across unmapped pockets",
                "vida".equals(vidaStruct.osmElementType) && vidaStillRunsOnPartialTown,
                "vidaElem=" + vidaStruct.osmElementType + " vidaRuns=" + vidaStillRunsOnPartialTown);

            // ── S31: Carto Description-Based Areas (0 zoning ground blocks, 0 parking polka-dots, 0 trees on pitch, ice_rink) ──
            String cartoAreasJson = String.format(java.util.Locale.ROOT, """
                {
                  "elements": [
                    {
                      "type": "way", "id": 910001,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "landuse": "residential", "name": "Suburb Zone" }
                    },
                    {
                      "type": "way", "id": 910002,
                      "geometry": [
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f},
                        {"lat": %.9f, "lon": %.9f}
                      ],
                      "tags": { "leisure": "nature_reserve", "name": "Wild Reserve" }
                    }
                  ]
                }
                """,
                ng1[1], ng1[0], ng1[1], ng2[0], ng2[1], ng2[0], ng2[1], ng1[0], ng1[1], ng1[0],
                ng1[1], ng1[0], ng1[1], ng2[0], ng2[1], ng2[0], ng2[1], ng1[0], ng1[1], ng1[0]);
            OsmStructureIndex.StructureTile zoningTile = kcIdx.parseOsmJson(cartoAreasJson);

            TestWorld wParking = new TestWorld();
            wParking.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            OsmStructure parkingArea = new OsmStructure(
                StructureType.PARKING, "parking", null,
                new OsmNode[]{geoOf(1, 1), geoOf(14, 1), geoOf(14, 14), geoOf(1, 14), geoOf(1, 1)},
                true, 910003L, null, 0, 0, null, null, null, 0, false);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wParking), java.util.List.of(parkingArea));
            int whiteDots = 0, grayConcrete = 0;
            for (int x = 2; x <= 13; x++) {
                for (int z = 2; z <= 13; z++) {
                    BlockState bs = wParking.get(x, 70, z);
                    if (bs.is(Blocks.WHITE_CONCRETE)) whiteDots++;
                    if (bs.is(Blocks.SMOOTH_STONE)) grayConcrete++;
                }
            }

            TestWorld wPitch = new TestWorld();
            wPitch.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            OsmStructure soccerPitch = new OsmStructure(
                StructureType.PARK, "pitch", "Soccer Field",
                new OsmNode[]{geoOf(1, 1), geoOf(14, 1), geoOf(14, 14), geoOf(1, 14), geoOf(1, 1)},
                true, 910004L, null, 0, 0, null, null, null, 0, false);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wPitch), java.util.List.of(soccerPitch));
            int pitchObstacles = 0;
            for (int x = 2; x <= 13; x++) {
                for (int z = 2; z <= 13; z++) {
                    if (!wPitch.get(x, 71, z).isAir()) pitchObstacles++;
                }
            }

            check("S31 Carto Description Areas: landuse=residential & nature_reserve emit 0 ground polygons, parking has 0 white polka-dots, and sports pitch has 0 trees/flowers",
                zoningTile.structures.length == 0
                    && whiteDots == 0 && grayConcrete > 100
                    && pitchObstacles == 0,
                "zoningLen=" + zoningTile.structures.length + " whiteDots=" + whiteDots
                    + " gray=" + grayConcrete + " pitchObs=" + pitchObstacles);

            // ── S32 & S33: Type-3 Landmarks (Statue, Obelisk, Fountain) + Type-3 Untyped Bridge Inference + Carto v3 Prefabs ──
            TestWorld wLandmarks = new TestWorld();
            wLandmarks.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            OsmStructure bronzeStatue = new OsmStructure(
                StructureType.TOWER, "statue", "Bronze Hero",
                new OsmNode[]{geoOf(4, 4)},
                false, 920001L, "bronze", 0, 6.0, null, null, null, 0, false);
            OsmStructure fountainArea = new OsmStructure(
                StructureType.TOWER, "fountain", "Plaza Fountain",
                new OsmNode[]{geoOf(9, 9), geoOf(14, 9), geoOf(14, 14), geoOf(9, 14), geoOf(9, 9)},
                true, 920002L, null, 0, 0, null, null, null, 0, false);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wLandmarks),
                java.util.List.of(bronzeStatue, fountainArea));
            boolean foundCopperFigure = false, foundFountainWater = false;
            for (int y = 71; y <= 78; y++) {
                if (wLandmarks.get(4, y, 4).is(Blocks.OXIDIZED_COPPER)) foundCopperFigure = true;
            }
            for (int x = 10; x <= 13; x++) {
                for (int z = 10; z <= 13; z++) {
                    if (wLandmarks.get(x, 71, z).is(Blocks.WATER)) foundFountainWater = true;
                }
            }

            OsmBlockMappingRegistry.NodePrefabRule busStopRule =
                OsmBlockMappingRegistry.resolveNodePrefab(java.util.Map.of("highway", "bus_stop"));
            OsmBlockMappingRegistry.NodePrefabRule postBoxRule =
                OsmBlockMappingRegistry.resolveNodePrefab(java.util.Map.of("amenity", "post_box"));
            OsmBlockMappingRegistry.NodePrefabRule picnicRule =
                OsmBlockMappingRegistry.resolveNodePrefab(java.util.Map.of("leisure", "picnic_table"));

            check("S32/S33/S34 Type-3 bronze statue builds stepped pedestal + oxidized-copper figure, ornamental fountain fills basin with water, and v3 Carto street furniture rules resolve cleanly",
                foundCopperFigure && foundFountainWater
                    && busStopRule != null && postBoxRule != null && picnicRule != null,
                "copper=" + foundCopperFigure + " fountain=" + foundFountainWater
                    + " busStop=" + (busStopRule != null));

            // ── S35–S42: New World (53) Forensic & 3D LiDAR/LoD2 Ground-Truth Regressions ──
            // S35: Palette overhaul (Prague brown->BROWN_CONCRETE not RED_CONCRETE, Berlin #e2c6a9->SMOOTH_SANDSTONE,
            //      Berliner Dom #b4c9b3->OXIDIZED_COPPER & #ffeb34->YELLOW_TERRACOTTA not ORANGE_CONCRETE, firebrick->BRICK)
            boolean s35Colors = OsmStructureGenerator.colourToBlock("brown", false).is(Blocks.BROWN_CONCRETE)
                && OsmStructureGenerator.colourToBlock("#8b4513", false).is(Blocks.BROWN_CONCRETE)
                && OsmStructureGenerator.colourToBlock("#e2c6a9", false).is(Blocks.SMOOTH_SANDSTONE)
                && OsmStructureGenerator.colourToBlock("sand", false).is(Blocks.SMOOTH_SANDSTONE)
                && OsmStructureGenerator.colourToBlock("bisque", false).is(Blocks.SMOOTH_SANDSTONE)
                && OsmStructureGenerator.colourToBlock("#b4c9b3", true).is(Blocks.OXIDIZED_COPPER)
                && OsmStructureGenerator.colourToBlock("copper", true).is(Blocks.OXIDIZED_COPPER)
                && OsmStructureGenerator.colourToBlock("#ffeb34", true).is(Blocks.YELLOW_TERRACOTTA)
                && OsmStructureGenerator.colourToBlock("firebrick", true).is(Blocks.BRICKS)
                && OsmStructureGenerator.colourToBlock("darkgray", true).is(Blocks.DEEPSLATE_TILES);
            check("S35 Architectural Palette: brown->BROWN_CONCRETE, #e2c6a9/sand->SMOOTH_SANDSTONE, #b4c9b3/copper->OXIDIZED_COPPER, #ffeb34->YELLOW_TERRACOTTA",
                s35Colors, "s35Colors=" + s35Colors);

            // S36: Imperial & unit dimension parsing (NYC "25'9\"" -> 7.85m not 259m, "35 ft" -> 10.67m, "10-12" -> 12m, levels=2 + height=28 -> 8.53m)
            double h25ft9 = OsmStructureIndex.parseDimensionMeters("25'9\"");
            double h35ft = OsmStructureIndex.parseDimensionMeters("35 ft");
            double hRange = OsmStructureIndex.parseDimensionMeters("10-12");
            double hComma = OsmStructureIndex.parseDimensionMeters("12,5 m");
            double hUnlabeledRes = OsmStructureIndex.normalizeBuildingHeightMeters(28.0, 2, 0.0, "apartments", null, "28");
            double hManhattanTower = OsmStructureIndex.normalizeBuildingHeightMeters(35.0, 0, 0.0, "yes", null, "35");
            check("S36 Dimension & LiDAR Height Guard: 25'9\"=7.85m (never 259m), 35 ft=10.67m, 10-12=12m, levels=2 height=28->8.53m while 35m tower stays 35m",
                Math.abs(h25ft9 - 7.8486) < 0.02
                    && Math.abs(h35ft - 10.668) < 0.02
                    && Math.abs(hRange - 12.0) < 0.01
                    && Math.abs(hComma - 12.5) < 0.01
                    && Math.abs(hUnlabeledRes - 8.5344) < 0.05
                    && Math.abs(hManhattanTower - 35.0) < 0.01,
                "h25ft9=" + h25ft9 + " h35ft=" + h35ft + " hRange=" + hRange + " hRes=" + hUnlabeledRes);

            // S37: Out-of-order stacked S3DB building:parts (Pershing Square / Berliner Dom):
            //      95m tower has LOWER osmId than 30m podium, plus pure dome part (height=75, min_height=50, roof:height=25)
            TestWorld wS3db = new TestWorld();
            wS3db.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            OsmStructure tallTowerPart = new OsmStructure(
                StructureType.BUILDING_PART, "yes", "Tower Shaft",
                new OsmNode[]{geoOf(4, 4), geoOf(11, 4), geoOf(11, 11), geoOf(4, 11), geoOf(4, 4)},
                true, 100L, "brick", 0, 48.0, "flat", "concrete", null, 0, false,
                0.0, 0.0, 0.0, "#e2c6a9", null, true, 0L, 0, false, false,
                OsmStructureIndex.BridgeStructure.BEAM);
            OsmStructure lowPodiumPart = new OsmStructure(
                StructureType.BUILDING_PART, "yes", "Base Podium",
                new OsmNode[]{geoOf(2, 2), geoOf(13, 2), geoOf(13, 13), geoOf(2, 13), geoOf(2, 2)},
                true, 999999L, "brick", 0, 16.0, "flat", "concrete", null, 0, false,
                0.0, 0.0, 0.0, "#e2c6a9", null, true, 0L, 0, false, false,
                OsmStructureIndex.BridgeStructure.BEAM);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wS3db),
                java.util.List.of(tallTowerPart, lowPodiumPart));
            int topTowerY = 70;
            for (int y = 71; y <= 140; y++) {
                if (!wS3db.get(7, y, 7).isAir()) topTowerY = y;
            }
            check("S37 S3DB Stacked Parts (3D LiDAR fix): lower-ID 48m tower is never truncated by higher-ID 16m podium",
                topTowerY >= 70 + 48, "topTowerY=" + topTowerY);

            // S38: Zero mid-air sky-doors on min_height > 0 parts (Prague Clock Tower Y=297 & NYC setbacks)
            TestWorld wSkyDoor = new TestWorld();
            wSkyDoor.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            OsmStructure floatingLanternPart = new OsmStructure(
                StructureType.BUILDING_PART, "yes", "Clock Tower Upper Part",
                new OsmNode[]{geoOf(3, 3), geoOf(12, 3), geoOf(12, 12), geoOf(3, 12), geoOf(3, 3)},
                true, 481986569L, "stone", 0, 60.0, "flat", null, null, 0, false,
                44.0, 0.0, 0.0, "brown", null, true, 0L, 0, false, false,
                OsmStructureIndex.BridgeStructure.BEAM);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wSkyDoor),
                java.util.List.of(floatingLanternPart));
            int skyDoors = 0;
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    for (int y = 80; y <= 140; y++) {
                        if (wSkyDoor.get(x, y, z).getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
                            skyDoors++;
                        }
                    }
                }
            }
            check("S38 Zero Mid-Air Sky-Doors: min_height=44 building:part places 0 exterior doors in mid-air",
                skyDoors == 0, "skyDoors=" + skyDoors);

            // S39: Lustgarten Fountain inside Park + Jan Hus Area Metal Monument + Node amenity=fountain
            TestWorld wLustgarten = new TestWorld();
            wLustgarten.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            // Fountain has LOWER osmId (276658430) than enclosing Park (999999999)
            OsmStructure lustFountain = new OsmStructure(
                StructureType.TOWER, "fountain", "Fontanenbrunnen",
                new OsmNode[]{geoOf(4, 4), geoOf(11, 4), geoOf(11, 11), geoOf(4, 11), geoOf(4, 4)},
                true, 276658430L, null, 0, 0, null, null, null, 0, false);
            OsmStructure lustPark = new OsmStructure(
                StructureType.PARK, "park", "Lustgarten",
                new OsmNode[]{geoOf(0, 0), geoOf(15, 0), geoOf(15, 15), geoOf(0, 15), geoOf(0, 0)},
                true, 999999999L, null, 0, 0, null, null, null, 0, false);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wLustgarten),
                java.util.List.of(lustFountain, lustPark));
            int lustWater = 0;
            for (int x = 5; x <= 10; x++) {
                for (int z = 5; z <= 10; z++) {
                    if (wLustgarten.get(x, 71, z).is(Blocks.WATER) || wLustgarten.get(x, 73, z).is(Blocks.WATER)) {
                        lustWater++;
                    }
                }
            }
            OsmBlockMappingRegistry.reload();
            OsmBlockMappingRegistry.NodePrefabRule fountainCauldronRule =
                OsmBlockMappingRegistry.resolveNodePrefab(java.util.Map.of("amenity", "fountain"));
            OsmBlockMappingRegistry.NodePrefabRule drinkingWaterRule =
                OsmBlockMappingRegistry.resolveNodePrefab(java.util.Map.of("amenity", "drinking_water"));

            TestWorld wJanHus = new TestWorld();
            wJanHus.fillTerrain(0, 15, 0, 15, (x, z) -> 70);
            OsmStructure janHus = new OsmStructure(
                StructureType.TOWER, "statue", "Jan Hus Memorial",
                new OsmNode[]{geoOf(3, 4), geoOf(12, 4), geoOf(12, 11), geoOf(3, 11), geoOf(3, 4)},
                true, 176442801L, "metal", 0, 6.0, null, null, null, 0, false);
            gen.generateStructuresFromList(null, new TestChunk(0, 0, wJanHus), java.util.List.of(janHus));
            int janHusPlinth = 0, janHusMetal = 0;
            for (int x = 3; x <= 12; x++) {
                for (int z = 4; z <= 11; z++) {
                    if (wJanHus.get(x, 71, z).is(Blocks.POLISHED_ANDESITE)) janHusPlinth++;
                    for (int y = 73; y <= 78; y++) {
                        if (wJanHus.get(x, y, z).is(Blocks.POLISHED_DEEPSLATE)) janHusMetal++;
                    }
                }
            }
            check("S39 Park Ordering, Node Fountains & Area Monuments: enclosing park never wipes fountain water, node fountain is not cauldron, and Jan Hus builds polygon plinth + dark-metal statue",
                lustWater >= 12 && fountainCauldronRule == null && drinkingWaterRule != null
                    && janHusPlinth >= 30 && janHusMetal >= 4,
                "lustWater=" + lustWater + " fRule=" + fountainCauldronRule
                    + " plinth=" + janHusPlinth + " metal=" + janHusMetal);

            // S40: Reversed multipolygon outer ring segments + node amenity=fountain JSON parsing
            OsmNode pA = geoOf(2, 2), pB = geoOf(13, 2), pC = geoOf(13, 13), pD = geoOf(2, 13), pMid = geoOf(7, 7);
            String revRelJson = String.format(java.util.Locale.ROOT, """
                {
                  "elements": [
                    {
                      "type": "relation", "id": 880001,
                      "members": [
                        { "type": "way", "role": "outer", "geometry": [
                            {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f}
                        ]},
                        { "type": "way", "role": "outer", "geometry": [
                            {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f}, {"lat": %.9f, "lon": %.9f}
                        ]}
                      ],
                      "tags": { "type": "multipolygon", "building": "museum", "height": "22.7" }
                    },
                    {
                      "type": "node", "id": 880002,
                      "lat": %.9f, "lon": %.9f,
                      "tags": { "amenity": "fountain" }
                    }
                  ]
                }
                """,
                pA.lat, pA.lon, pB.lat, pB.lon, pC.lat, pC.lon,
                pA.lat, pA.lon, pD.lat, pD.lon, pC.lat, pC.lon,
                pMid.lat, pMid.lon);
            OsmStructureIndex.StructureTile revTile = kcIdx.parseOsmJson(revRelJson);
            boolean joinedMuseumContainsCenter = false, parsedNodeFountainAsTower = false;
            for (OsmStructure st : revTile.structures) {
                if (st.osmId == 880001L && st.containsPoint(pMid.lat, pMid.lon)) {
                    joinedMuseumContainsCenter = true;
                }
                if (st.osmId == 880002L && st.type == StructureType.TOWER && "fountain".equals(st.subType)) {
                    parsedNodeFountainAsTower = true;
                }
            }
            check("S40 Multipolygon Ring Joining & Node Fountain Parse: reversed outer way segments join into closed museum hull and node amenity=fountain parses as 3D TOWER",
                joinedMuseumContainsCenter && parsedNodeFountainAsTower,
                "museumCenter=" + joinedMuseumContainsCenter + " nodeFountain=" + parsedNodeFountainAsTower);

            // S41: Coral reef tropical/warm-subtropical climate gate (0 coral in NYC/London/SF; active in Miami/Great Barrier Reef)
            boolean noNycCoral = !net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.isCoralReefClimate(40.7527, 12.5);
            boolean noLondonCoral = !net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.isCoralReefClimate(51.5319, 11.0);
            boolean noSfColdCoral = !net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.isCoralReefClimate(28.0, 17.5);
            boolean yesTropicsCoral = net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.isCoralReefClimate(24.55, 25.2)
                && net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.isCoralReefClimate(-18.28, 25.8);
            check("S41 Coral Reef Climate Gate: NYC, London, and cool waters (<20C or |lat|>30) block coral while warm tropics allow it",
                noNycCoral && noLondonCoral && noSfColdCoral && yesTropicsCoral,
                "nyc=" + noNycCoral + " lon=" + noLondonCoral + " tropics=" + yesTropicsCoral);

            // S42: OsmBlockAttributionIndex atomic disk persistence via flushSomeDirtyRegions
            java.nio.file.Path tmpAttrDir = java.nio.file.Files.createTempDirectory("terra_attr_test");
            java.lang.reflect.Field regDirField = OsmBlockAttributionIndex.class.getDeclaredField("regionsDir");
            regDirField.setAccessible(true);
            Object prevDir = regDirField.get(null);
            try {
                regDirField.set(null, tmpAttrDir);
                short[] gY2 = new short[256];
                short[] wY2 = new short[256];
                int[] eCm2 = new int[256];
                java.util.Arrays.fill(gY2, (short) 75);
                java.util.Arrays.fill(wY2, OsmBlockAttributionIndex.NO_WATER_Y);
                java.util.Arrays.fill(eCm2, 1250);
                OsmBlockAttributionIndex.recordChunkElevation(new net.minecraft.world.level.ChunkPos(64, -96), gY2, wY2, eCm2);
                int flushed = OsmBlockAttributionIndex.flushSomeDirtyRegions(4);
                java.nio.file.Path expectedBin = tmpAttrDir.resolve("r.2.-3.bin");
                boolean binExists = java.nio.file.Files.exists(expectedBin) && java.nio.file.Files.size(expectedBin) > 32;
                check("S42 OsmBlockAttributionIndex Persistence: flushSomeDirtyRegions atomically writes non-empty r.x.z.bin to disk",
                    flushed >= 1 && binExists,
                    "flushed=" + flushed + " exists=" + binExists);
            } finally {
                regDirField.set(null, prevDir);
            }

            // S43: Live Async StructureTickHandler / sortStructuresForPlacement & MetLife Podium Suppression
            java.util.List<OsmStructure> asyncMix = new java.util.ArrayList<>();
            asyncMix.add(new OsmStructure(
                StructureType.NODE_FEATURE, "bench", null,
                new OsmNode[]{geoOf(3, 3)}, false, 10L, null, 0, 0, null, null, null, 0, false,
                0.0, 0.0, 0.0, null, null, false, 0L, 0, false, false, OsmStructureIndex.BridgeStructure.BEAM));
            asyncMix.add(new OsmStructure(
                StructureType.PARK, "park", "Lustgarten",
                new OsmNode[]{geoOf(0, 0), geoOf(15, 0), geoOf(15, 15), geoOf(0, 15), geoOf(0, 0)},
                true, 20L, null, 0, 0, null, null, null, 0, false,
                0.0, 0.0, 0.0, null, null, true, 0L, 0, false, false, OsmStructureIndex.BridgeStructure.BEAM));
            asyncMix.add(new OsmStructure(
                StructureType.TOWER, "fountain", "Fontanenbrunnen",
                new OsmNode[]{geoOf(5, 5), geoOf(10, 5), geoOf(10, 10), geoOf(5, 10), geoOf(5, 5)},
                true, 30L, null, 0, 0, null, null, null, 0, false,
                0.0, 0.0, 0.0, null, null, true, 0L, 0, false, false, OsmStructureIndex.BridgeStructure.BEAM));
            asyncMix.add(new OsmStructure(
                StructureType.BUILDING_PART, "yes", "MetLife Shaft",
                new OsmNode[]{geoOf(4, 4), geoOf(11, 4), geoOf(11, 11), geoOf(4, 11), geoOf(4, 4)},
                true, 40L, "concrete", 58, 246.0, "flat", null, null, 0, false,
                30.0, 0.0, 0.0, null, null, true, 0L, 0, false, false, OsmStructureIndex.BridgeStructure.BEAM));
            asyncMix.add(new OsmStructure(
                StructureType.BUILDING_PART, "yes", "MetLife Podium",
                new OsmNode[]{geoOf(1, 1), geoOf(14, 1), geoOf(14, 14), geoOf(1, 14), geoOf(1, 1)},
                true, 50L, "concrete", 8, 30.0, "flat", null, null, 0, false,
                0.0, 0.0, 0.0, null, null, true, 0L, 0, false, false, OsmStructureIndex.BridgeStructure.BEAM));
            asyncMix.add(new OsmStructure(
                StructureType.BUILDING, "commercial", "MetLife Hull",
                new OsmNode[]{geoOf(1, 1), geoOf(14, 1), geoOf(14, 14), geoOf(1, 14), geoOf(1, 1)},
                true, 60L, "concrete", 58, 246.0, "flat", null, null, 0, false,
                0.0, 0.0, 0.0, null, null, true, 0L, 0, false, false, OsmStructureIndex.BridgeStructure.BEAM));
            gen.sortStructuresForPlacement(asyncMix);
            boolean correctAsyncOrder = asyncMix.size() == 6
                && asyncMix.get(0).osmId == 60L       // BUILDING hull first
                && asyncMix.get(1).osmId == 50L       // min_height=0, 30m podium part second
                && asyncMix.get(2).osmId == 40L       // min_height=30, 246m shaft part third
                && asyncMix.get(3).osmId == 20L       // PARK ground cover fourth
                && asyncMix.get(4).osmId == 30L       // TOWER fountain fifth (after park!)
                && asyncMix.get(5).osmId == 10L;      // NODE_FEATURE bench last
            check("S43 Live Async Placement Sort: BUILDING -> podium BUILDING_PART -> tower BUILDING_PART -> PARK -> fountain TOWER -> NODE_FEATURE",
                correctAsyncOrder,
                "order=" + asyncMix.stream().map(x -> x.osmId).toList());
            // S44: a 22 m escalator with 19 blocks to climb (16 by its tags, 3 more where the street slopes) stays
            // straight. A loop would leave its place on the map and cut through the passages around it.
            TestWorld wEsc = new TestWorld();
            wEsc.fillTerrain(-48, 47, 0, 15, (x, z) -> 70);
            OsmStructure escLow = buriedWay(9601L, "footway", "-3.375", TunnelShape.PEDESTRIAN_SUBWAY, geoOf(-8, 8), geoOf(4, 8));
            OsmStructure escTop = buriedWay(9602L, "footway", "-1", TunnelShape.PEDESTRIAN_SUBWAY, geoOf(26, 8), geoOf(38, 8));
            OsmStructure esc22 = buriedWay(9603L, "steps", "-3.375;-1", TunnelShape.SUBWAY_STAIRS, geoOf(4, 8), geoOf(26, 8));
            esc22.escalator = true;
            OsmStructureGenerator genEsc = new OsmStructureGenerator(null, new FlatOrSlopedTdf((x, z) -> 70), TerraWorldConfig.DEFAULT);
            for (int cx = -3; cx <= 2; cx++) {
                genEsc.generateStructuresFromList(null, new TestChunk(cx, 0, wEsc), Arrays.asList(escLow, escTop, esc22));
            }
            boolean inItsPlace = true;
            for (int x = -40; x <= 1; x++) {
                for (int y = 46; y <= 66; y++) if (wEsc.get(x, y, 8).isAir()) inItsPlace = false;
            }
            boolean escWalk = canPlayerWalk3D(wEsc, -4, 39, 8, p -> p[0] == 34 && p[1] == 58 && p[2] == 8, -10, 40, 36, 64, 2, 14);
            check("S44 22 m escalator with a 19-block climb stays straight between its two passages and can be walked",
                inItsPlace && escWalk, "inItsPlace=" + inItsPlace + " walk=" + escWalk);

            // S45: stairs half a floor apart. The upper floor and three free blocks above the lower one stay, in either order.
            boolean halfFloor = true;
            for (int first = 0; first < 2; first++) {
                GridColumn col = new GridColumn(90, 90);
                for (int n = 0; n < 2; n++) {
                    TunnelGeometry.placeSubwayStairsColumn(col, 0.0, 1.3, 0, 90, (first + n) % 2 == 0 ? 50 : 54, false);
                }
                halfFloor &= !col.get(50).isAir() && !col.get(54).isAir();
                for (int y : new int[]{51, 52, 53, 55, 56, 57, 58}) halfFloor &= col.get(y).isAir();
            }
            check("S45 Stairs half a floor apart: headroom never removes the floor of the passage above", halfFloor, "");
        } catch (Exception e) {
            e.printStackTrace();
            check("Part 2 suite ran without unexpected exception", false, e.toString());
        }
    }
}
