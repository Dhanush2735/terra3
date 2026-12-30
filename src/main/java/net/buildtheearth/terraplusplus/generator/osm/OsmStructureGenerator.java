// ============================================================
// FILE: OsmStructureGenerator.java
// FIX: generateStructuresFromList returns boolean.
//      Chunk validity check before each placement loop.
//      Returns false on early abort so caller can retry.
//      roadSurf changed to public static.
//      getRoadBlockFor added as public static method.
//      Both used by TerraChunkGenerator for instant
//      road placement via level.setBlock.
// ============================================================
package net.buildtheearth.terraplusplus.generator.osm;

import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.TerraDensityFunctions;
import net.buildtheearth.terraplusplus.generator.historical.GeneratedBlockOwnershipIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.TunnelShape;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class OsmStructureGenerator {

    private static final Logger LOGGER =
        LogManager.getLogger("Terra++Struct/Gen");

    private final OsmStructureIndex index;
    private final TerraDensityFunctions tdf;
    private final TerraWorldConfig config;
    private final AtomicInteger dbgCount =
        new AtomicInteger(0);

    /** Solid blocks written with no ownership capture armed (should stay 0). */
    private static final java.util.concurrent.atomic.AtomicLong UNRECORDED =
        new java.util.concurrent.atomic.AtomicLong();

    public static long unrecordedBlocks() { return UNRECORDED.get(); }

    // Structure generation happens on one chunk at a time. The capture is
    // enabled only by the historical refresh path; normal terrain generation
    // deliberately has no ownership side effects.
    private final ThreadLocal<List<GeneratedBlockOwnershipIndex.OwnedBlock>> ownershipCapture =
        new ThreadLocal<>();
    private final ThreadLocal<OsmStructureIndex.OsmStructure> activeStructure =
        new ThreadLocal<>();
    private final ThreadLocal<List<OsmBlockAttributionIndex.PendingWrite>> attributionCapture =
        new ThreadLocal<>();

    public void beginOwnershipCapture() {
        ownershipCapture.set(new ArrayList<>());
    }

    public List<GeneratedBlockOwnershipIndex.OwnedBlock> endOwnershipCapture() {
        List<GeneratedBlockOwnershipIndex.OwnedBlock> result = ownershipCapture.get();
        ownershipCapture.remove();
        return result == null ? List.of() : result;
    }

    /**
     * Record a block that was placed OUTSIDE this generator - the vegetation
     * planters - into the same ownership capture, so plants become clearable
     * by a later jump. No-op when no capture is open (plain gameplay).
     */
    public void recordOwned(long packedPos, int stateId) {
        List<GeneratedBlockOwnershipIndex.OwnedBlock> cap = ownershipCapture.get();
        if (cap != null)
            cap.add(new GeneratedBlockOwnershipIndex.OwnedBlock(packedPos, stateId));
    }

    /** True while a capture is open on this thread. */
    public boolean isCapturingOwnership() {
        return ownershipCapture.get() != null;
    }

    public void beginAttributionCapture() {
        attributionCapture.set(new ArrayList<>(512));
    }

    public void commitAttributionCapture(
            net.minecraft.world.level.LevelAccessor level,
            net.minecraft.world.level.ChunkPos chunkPos,
            boolean replaceExistingChunk) {
        List<OsmBlockAttributionIndex.PendingWrite> writes = attributionCapture.get();
        attributionCapture.remove();
        activeStructure.remove();
        if (writes != null && !writes.isEmpty() && chunkPos != null) {
            net.minecraft.server.level.ServerLevel sl =
                (level instanceof net.minecraft.server.level.ServerLevel s) ? s : null;
            OsmBlockAttributionIndex.commitChunkWrites(sl, chunkPos, writes, replaceExistingChunk);
        }
    }

    private long nearestVertexNodeId(OsmStructureIndex.OsmStructure s, int bx, int bz) {
        if (s == null || s.nodes == null || s.nodes.length == 0) return 0L;
        if ("node".equals(s.osmElementType)) {
            return s.nodes[0].nodeId != 0L ? s.nodes[0].nodeId : s.osmId;
        }
        if (tdf == null) return 0L;
        double[] geo = tdf.toGeo(bx, bz);
        if (geo == null || !Double.isFinite(geo[0]) || !Double.isFinite(geo[1])) return 0L;
        double lat = geo[1], lon = geo[0];
        double cos = Math.cos(Math.toRadians(lat));
        long bestId = 0L;
        double bestD2 = 1.69; // <= 1.3m from an OSM vertex node
        for (OsmStructureIndex.OsmNode n : s.nodes) {
            if (n.nodeId == 0L) continue;
            double dLat = (lat - n.lat) * 111320.0;
            double dLon = (lon - n.lon) * 111320.0 * cos;
            double d2 = dLat * dLat + dLon * dLon;
            if (d2 <= bestD2) {
                bestD2 = d2;
                bestId = n.nodeId;
            }
        }
        return bestId;
    }

    private void setOwned(ChunkAccess chunk, BlockPos pos, BlockState state, boolean moved) {
        chunk.setBlockState(pos, state, moved);
        int stateId = Block.getId(state);
        List<GeneratedBlockOwnershipIndex.OwnedBlock> captured = ownershipCapture.get();
        if (captured != null) {
            captured.add(new GeneratedBlockOwnershipIndex.OwnedBlock(pos.asLong(), stateId));
        } else if (!state.isAir()) {
            // A solid block placed with no ownership capture armed is exactly
            // the condition that produced the chunks with buildings and no
            // list. It used to be completely silent.
            long n = UNRECORDED.incrementAndGet();
            if (n <= 5 || n % 2000 == 0)
                LOGGER.warn("UNRECORDED_BLOCK at [{},{}] y={} - no ownership "
                    + "capture armed ({} this session). A later jump cannot "
                    + "clear this block.", pos.getX() >> 4, pos.getZ() >> 4,
                    pos.getY(), n);
        }
        List<OsmBlockAttributionIndex.PendingWrite> attr = attributionCapture.get();
        if (attr != null) {
            OsmStructureIndex.OsmStructure cur = activeStructure.get();
            boolean air = state.isAir();
            if (cur != null || air) {
                long vNode = (cur != null && !air)
                    ? nearestVertexNodeId(cur, pos.getX(), pos.getZ()) : 0L;
                attr.add(new OsmBlockAttributionIndex.PendingWrite(
                    OsmBlockAttributionIndex.packLocalPos(pos.getX(), pos.getY(), pos.getZ()),
                    OsmBlockAttributionIndex.stateIdOf(state),
                    air,
                    cur,
                    vNode));
            }
        }
    }

    private static final int FLOOR_HEIGHT = 5;
    // DIAGNOSTIC: ids of level=0 footways already logged (see placeRoadNearest).
    private static final java.util.Set<Long> LEVEL0_DIAG_LOGGED =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final double WALL_THICKNESS_M = 1.2;
    private static final double CORNER_PILLAR_M = 0.8;
    private static final double WINDOW_SPACING_M = 3.5;
    private static final int BRIDGE_HEIGHT = 8;
    private static final int TUNNEL_DEPTH = TunnelGeometry.BASE_DEPTH;
    private static final int TUNNEL_HEIGHT = TunnelGeometry.BORE_HEIGHT_TALL;
    private static final int TUNNEL_HALF_WIDTH = 3;
    private static final int TUNNEL_LEVEL_STRIDE = TunnelGeometry.LEVEL_STRIDE;
    private static final int MIN_LEVELS_FOR_STAIRS = 2;

    /** How far a support column may be dropped under an elevated building:part. */
    private static final int MAX_PART_SUPPORT_DROP = 80;

    /**
     * Test switches, so one rule can be measured on its own against the same map data
     * ({@code -Dtpp.podium=0}, {@code -Dtpp.stairguard=0}). Both rules are on by default.
     */
    private static final boolean PODIUM_FILL_ON =
        !"0".equals(System.getProperty("tpp.podium"));
    private static final boolean STAIR_GUARD_ON =
        !"0".equals(System.getProperty("tpp.stairguard"));

    /** Shorter than this, an untagged passage is a street underpass at layer 0 and gets no mouth. */
    private static final double AT_GRADE_PASSAGE_PORTAL_MIN_LEN = 90.0;

    private static final double
        TREE_TRANSPORT_CLEARANCE_M = 2.0;
    private static final double
        TREE_CORRIDOR_BUFFER_M = 4.0;
    private static final double
        PARALLEL_ANGLE_TOLERANCE_DEG = 20.0;

    // ── BLOCK STATES ──────────────────────────────────────────
    private static final BlockState
        BRICK = Blocks.BRICKS.defaultBlockState(),
        STONE_BRICK =
            Blocks.STONE_BRICKS.defaultBlockState(),
        COBBLESTONE =
            Blocks.COBBLESTONE.defaultBlockState(),
        SMOOTH_STONE =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        POLISHED_ANDESITE =
            Blocks.POLISHED_ANDESITE.defaultBlockState(),
        POLISHED_DIORITE =
            Blocks.POLISHED_DIORITE.defaultBlockState(),
        WHITE_CONCRETE =
            Blocks.WHITE_CONCRETE.defaultBlockState(),
        LIGHT_GRAY_CONCRETE =
            Blocks.LIGHT_GRAY_CONCRETE
                .defaultBlockState(),
        GRAY_CONCRETE =
            Blocks.GRAY_CONCRETE.defaultBlockState(),
        BROWN_CONCRETE =
            Blocks.BROWN_CONCRETE.defaultBlockState(),
        CYAN_CONCRETE =
            Blocks.CYAN_CONCRETE.defaultBlockState(),
        YELLOW_CONCRETE =
            Blocks.YELLOW_CONCRETE.defaultBlockState(),
        RED_CONCRETE =
            Blocks.RED_CONCRETE.defaultBlockState(),
        ORANGE_CONCRETE =
            Blocks.ORANGE_CONCRETE.defaultBlockState(),
        LIME_CONCRETE =
            Blocks.LIME_CONCRETE.defaultBlockState(),
        BLACK_CONCRETE =
            Blocks.BLACK_CONCRETE.defaultBlockState(),
        WHITE_TERRACOTTA =
            Blocks.WHITE_TERRACOTTA.defaultBlockState(),
        LIGHT_GRAY_TERRACOTTA =
            Blocks.LIGHT_GRAY_TERRACOTTA
                .defaultBlockState(),
        BROWN_TERRACOTTA =
            Blocks.BROWN_TERRACOTTA.defaultBlockState(),
        RED_TERRACOTTA =
            Blocks.RED_TERRACOTTA.defaultBlockState(),
        ORANGE_TERRACOTTA =
            Blocks.ORANGE_TERRACOTTA.defaultBlockState(),
        YELLOW_TERRACOTTA =
            Blocks.YELLOW_TERRACOTTA.defaultBlockState(),
        CYAN_TERRACOTTA =
            Blocks.CYAN_TERRACOTTA.defaultBlockState(),
        OAK_PLANKS =
            Blocks.OAK_PLANKS.defaultBlockState(),
        SPRUCE_PLANKS =
            Blocks.SPRUCE_PLANKS.defaultBlockState(),
        BIRCH_PLANKS =
            Blocks.BIRCH_PLANKS.defaultBlockState(),
        DARK_OAK_PLANKS =
            Blocks.DARK_OAK_PLANKS.defaultBlockState(),
        OAK_LOG =
            Blocks.OAK_LOG.defaultBlockState(),
        STRIPPED_OAK_LOG =
            Blocks.STRIPPED_OAK_LOG.defaultBlockState(),
        GLASS_PANE =
            Blocks.GLASS_PANE.defaultBlockState(),
        LIGHT_BLUE_GLASS =
            Blocks.LIGHT_BLUE_STAINED_GLASS
                .defaultBlockState(),
        QUARTZ =
            Blocks.QUARTZ_BLOCK.defaultBlockState(),
        SMOOTH_QUARTZ =
            Blocks.SMOOTH_QUARTZ.defaultBlockState(),
        QUARTZ_PILLAR =
            Blocks.QUARTZ_PILLAR.defaultBlockState(),
        SANDSTONE =
            Blocks.SANDSTONE.defaultBlockState(),
        RED_SANDSTONE =
            Blocks.RED_SANDSTONE.defaultBlockState();

    private static final BlockState
        FLOOR_OAK =
            Blocks.OAK_PLANKS.defaultBlockState(),
        FLOOR_SPRUCE =
            Blocks.SPRUCE_PLANKS.defaultBlockState(),
        FLOOR_STONE =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        FLOOR_POLISHED =
            Blocks.POLISHED_ANDESITE.defaultBlockState(),
        ROOF_BRICK =
            Blocks.BRICKS.defaultBlockState(),
        ROOF_DARK_OAK =
            Blocks.DARK_OAK_PLANKS.defaultBlockState(),
        ROOF_STONE_BRICK =
            Blocks.STONE_BRICKS.defaultBlockState(),
        ROOF_SPRUCE =
            Blocks.SPRUCE_PLANKS.defaultBlockState(),
        ROOF_COBBLE =
            Blocks.COBBLESTONE.defaultBlockState(),
        ROOF_SMOOTH_STONE =
            Blocks.SMOOTH_STONE.defaultBlockState();

    // ── ROAD BLOCK STATES ─────────────────────────────────────
    private static final BlockState
        ROAD_ASPHALT =
            Blocks.BLACK_CONCRETE.defaultBlockState(),
        ROAD_CONCRETE =
            Blocks.GRAY_CONCRETE.defaultBlockState(),
        ROAD_GRAVEL =
            Blocks.GRAVEL.defaultBlockState(),
        ROAD_SMOOTH =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        ROAD_DIRT =
            Blocks.DIRT_PATH.defaultBlockState(),
        ROAD_SAND =
            Blocks.SAND.defaultBlockState(),
        SIDEWALK =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        ROAD_MARKING_WHITE =
            Blocks.WHITE_CONCRETE.defaultBlockState(),
        ROAD_MARKING_YELLOW =
            Blocks.YELLOW_CONCRETE.defaultBlockState();

    // ── BRIDGE BLOCK STATES ───────────────────────────────────
    private static final BlockState

        BRIDGE_PILLAR =
            Blocks.STONE_BRICKS.defaultBlockState(),
        BRIDGE_ARCH =
            Blocks.POLISHED_ANDESITE.defaultBlockState(),
        BRIDGE_RAILING =
            Blocks.COBBLESTONE_WALL.defaultBlockState(),
        BRIDGE_TOWER =
            Blocks.QUARTZ_PILLAR.defaultBlockState(),
        BRIDGE_CABLE =
            Blocks.IRON_BARS.defaultBlockState(),
        BRIDGE_ROPE =
            Blocks.CHAIN.defaultBlockState(),
        BRIDGE_WOOD =
            Blocks.OAK_PLANKS.defaultBlockState(),
        BRIDGE_TRUSS =
            Blocks.IRON_BARS.defaultBlockState(),
        BRIDGE_STONE =
            Blocks.STONE_BRICKS.defaultBlockState(),
        BRIDGE_WATER =
            Blocks.WATER.defaultBlockState(),
        BRIDGE_PONTOON =
            Blocks.OAK_SLAB.defaultBlockState();

    // ── TUNNEL BLOCK STATES ───────────────────────────────────
    private static final BlockState
        TUNNEL_WALL =
            Blocks.STONE_BRICKS.defaultBlockState(),
        TUNNEL_CEILING =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        TUNNEL_FLOOR =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        TUNNEL_SUPPORT =
            Blocks.POLISHED_ANDESITE.defaultBlockState(),
        TUNNEL_LIGHT =
            Blocks.SEA_LANTERN.defaultBlockState();

    // ── MISC BLOCK STATES ─────────────────────────────────────
    private static final BlockState
        AIR = Blocks.AIR.defaultBlockState(),
        GRASS_BLOCK =
            Blocks.GRASS_BLOCK.defaultBlockState(),
        FARMLAND_BLOCK =
            Blocks.FARMLAND.defaultBlockState(),
        WHEAT_BLOCK = Blocks.WHEAT.defaultBlockState(),
        SHORT_GRASS = Blocks.GRASS.defaultBlockState(),
        FLOWER_DANDELION =
            Blocks.DANDELION.defaultBlockState(),
        FLOWER_POPPY =
            Blocks.POPPY.defaultBlockState(),
        FLOWER_CORNFLOWER =
            Blocks.CORNFLOWER.defaultBlockState(),
        FLOWER_ALLIUM =
            Blocks.ALLIUM.defaultBlockState(),
        FLOWER_AZURE =
            Blocks.AZURE_BLUET.defaultBlockState(),
        OAK_LEAVES =
            Blocks.OAK_LEAVES.defaultBlockState(),
        BIRCH_LEAVES =
            Blocks.BIRCH_LEAVES.defaultBlockState(),
        SPRUCE_LEAVES =
            Blocks.SPRUCE_LEAVES.defaultBlockState(),
        RAIL = Blocks.RAIL.defaultBlockState(),
        IRON_BARS =
            Blocks.IRON_BARS.defaultBlockState(),
        SEA_LANTERN =
            Blocks.SEA_LANTERN.defaultBlockState(),
        GLOWSTONE =
            Blocks.GLOWSTONE.defaultBlockState(),
        STONE_WALL =
            Blocks.STONE_BRICK_WALL.defaultBlockState(),
        OAK_FENCE =
            Blocks.OAK_FENCE.defaultBlockState(),
        PARKING_BLOCK =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        LANTERN = Blocks.LANTERN.defaultBlockState(),
        // ── extended-coverage feature blocks ──
        STONE_BLOCK =
            Blocks.STONE.defaultBlockState(),
        SAND_BLOCK =
            Blocks.SAND.defaultBlockState(),
        WATER_BLOCK =
            Blocks.WATER.defaultBlockState(),
        POOL_RIM =
            Blocks.SMOOTH_QUARTZ.defaultBlockState(),
        PIER_DECK =
            Blocks.OAK_PLANKS.defaultBlockState(),
        RUNWAY_SURFACE =
            Blocks.GRAY_CONCRETE.defaultBlockState(),
        APRON_SURFACE =
            Blocks.LIGHT_GRAY_CONCRETE
                .defaultBlockState(),
        PLATFORM_SURFACE =
            Blocks.SMOOTH_STONE.defaultBlockState(),
        TOWER_WALL =
            Blocks.STONE_BRICKS.defaultBlockState(),
        TANK_WALL =
            Blocks.LIGHT_GRAY_CONCRETE
                .defaultBlockState(),
        MAST_FRAME =
            Blocks.IRON_BARS.defaultBlockState();

    private static final BlockState
        OAK_DOOR_L =
            Blocks.OAK_DOOR.defaultBlockState()
            .setValue(
                net.minecraft.world.level.block
                    .DoorBlock.HALF,
                net.minecraft.world.level.block.state
                    .properties.DoubleBlockHalf.LOWER),
        OAK_DOOR_U =
            Blocks.OAK_DOOR.defaultBlockState()
            .setValue(
                net.minecraft.world.level.block
                    .DoorBlock.HALF,
                net.minecraft.world.level.block.state
                    .properties.DoubleBlockHalf.UPPER),
        // Commercial/station/civic doors use DARK_OAK_DOOR instead of IRON_DOOR
        // so players can open them by hand without redstone buttons/plates.
        IRON_DOOR_L =
            Blocks.DARK_OAK_DOOR.defaultBlockState()
            .setValue(
                net.minecraft.world.level.block
                    .DoorBlock.HALF,
                net.minecraft.world.level.block.state
                    .properties.DoubleBlockHalf.LOWER),
        IRON_DOOR_U =
            Blocks.DARK_OAK_DOOR.defaultBlockState()
            .setValue(
                net.minecraft.world.level.block
                    .DoorBlock.HALF,
                net.minecraft.world.level.block.state
                    .properties.DoubleBlockHalf.UPPER),
        SPRUCE_DOOR_L =
            Blocks.SPRUCE_DOOR.defaultBlockState()
            .setValue(
                net.minecraft.world.level.block
                    .DoorBlock.HALF,
                net.minecraft.world.level.block.state
                    .properties.DoubleBlockHalf.LOWER),
        SPRUCE_DOOR_U =
            Blocks.SPRUCE_DOOR.defaultBlockState()
            .setValue(
                net.minecraft.world.level.block
                    .DoorBlock.HALF,
                net.minecraft.world.level.block.state
                    .properties.DoubleBlockHalf.UPPER);

    private record BuildingStyle(
            BlockState wall,
            BlockState wallAccent,
            BlockState cornerPillar,
            BlockState floor,
            BlockState ceiling,
            BlockState roof,
            BlockState windowBlock,
            BlockState doorLower,
            BlockState doorUpper,
            BlockState foundation,
            BlockState interiorLight,
            BlockState stepBlock,
            RoofType roofType){}

    private enum RoofType{
        FLAT,GABLED,HIPPED,PYRAMIDAL,DOME,ONION,MANSARD,SKILLION,
        GAMBREL,SALTBOX,SAWTOOTH,CONE,APSE,BELL,SIDE_HIPPED}

    public OsmStructureGenerator(
            OsmStructureIndex index,
            TerraDensityFunctions tdf,
            TerraWorldConfig config){
        this.index=index;
        this.tdf=tdf;
        this.config=config;
    }

    // ================================================================
    // PUBLIC STATIC ROAD BLOCK METHODS
    // Used by TerraChunkGenerator for instant road placement
    // ================================================================

    // Public static — returns correct BlockState for road
    // based on subType and surface tag.
    // Called directly from TerraChunkGenerator.
    public static BlockState roadSurf(
            String s,String sf){
        // ── ERA-AWARE MATERIALS ───────────────────────────────
        // Wires HistoricalStructureManager.getRoadMaterialKey into
        // actual block selection. Previously that method was dead
        // code (audit: "never called anywhere"), so a Roman road in
        // 200 BC rendered in black concrete because OSM tags the
        // modern road as asphalt. In historical mode the era now
        // CAPS the material: modern tags are ignored before the
        // era that introduced them; period-appropriate tags
        // (dirt, sett, gravel) still show through.
        if(net.buildtheearth.terraplusplus.generator
                .historical.TerraTimeManager
                .isTimeEnabled()){
            int year=net.buildtheearth.terraplusplus
                .generator.historical.TerraTimeManager
                .getCurrentYear();
            if(year<1950){
                BlockState era=eraRoadBlock(year);
                BlockState tagged=roadSurfModern(s,sf);
                // Let already-primitive tagged surfaces win
                // (a dirt track stays dirt in 1700), but cap
                // anything more advanced than the era allows.
                return roadRank(tagged)<=roadRank(era)
                    ?tagged:era;
            }
        }
        return roadSurfModern(s,sf);
    }

    /** Painted road markings appeared ~1918; suppress them earlier. */
    private static boolean markingsExistNow(){
        return !net.buildtheearth.terraplusplus.generator
                .historical.TerraTimeManager.isTimeEnabled()
            || net.buildtheearth.terraplusplus.generator
                .historical.TerraTimeManager.getCurrentYear()>=1920;
    }

    /** Era → material, mirroring
     *  HistoricalStructureManager.getRoadMaterialKey. */
    private static BlockState eraRoadBlock(int year){
        if(year<-500) return ROAD_DIRT;         // dirt_path
        if(year<500)  return COBBLESTONE;       // Roman roads
        if(year<1500) return ROAD_GRAVEL;       // medieval
        if(year<1800) return ROAD_SMOOTH;       // early paving
        if(year<1900) return COBBLESTONE;       // Victorian sett
        return ROAD_CONCRETE;                   // 1900-1950
    }

    /** Crude technology rank so a period-appropriate tag can
     *  undercut the era cap but never exceed it. */
    private static int roadRank(BlockState b){
        if(b==ROAD_DIRT||b==ROAD_SAND) return 0;
        if(b==ROAD_GRAVEL)             return 1;
        if(b==COBBLESTONE)             return 2;
        if(b==ROAD_SMOOTH)             return 3;
        if(b==ROAD_CONCRETE)           return 4;
        return 5;                      // asphalt/other
    }

    private static BlockState roadSurfModern(
            String s,String sf){
        if(sf!=null)return switch(sf.toLowerCase()){
            case "asphalt"->ROAD_ASPHALT;
            case "concrete"->ROAD_CONCRETE;
            case "bricks","brick","brick_weave"->Blocks.BRICKS.defaultBlockState();
            case "cobblestone","unhewn_cobblestone"->COBBLESTONE;
            case "paving_stones","sett"->ROAD_SMOOTH;
            case "gravel","fine_gravel","compacted"->ROAD_GRAVEL;
            case "dirt","earth","ground","unpaved"->ROAD_DIRT;
            case "sand"->ROAD_SAND;
            default->ROAD_CONCRETE;
        };
        return switch(s!=null?s:""){
            case "motorway","trunk",
                 "motorway_link","trunk_link",
                 "primary","primary_link"
                ->ROAD_ASPHALT;
            case "secondary","tertiary",
                 "residential","living_street"
                ->ROAD_CONCRETE;
            case "service"->ROAD_SMOOTH;
            case "track","unclassified"->ROAD_GRAVEL;
            default->ROAD_CONCRETE;
        };
    }

    // Public static — returns correct BlockState for any
    // road-type structure including footway, cycleway,
    // railway.
    // Called directly from TerraChunkGenerator for
    // instant road placement via level.setBlock.
    public static BlockState getRoadBlockFor(
            OsmStructureIndex.OsmStructure s){
        if (s.rawTags != null && !s.rawTags.isEmpty()) {
            String role = (s.type == OsmStructureIndex.StructureType.FOOTWAY
                    || s.type == OsmStructureIndex.StructureType.CYCLEWAY)
                ? OsmBlockMappingRegistry.ROLE_FOOTWAY_SURFACE
                : OsmBlockMappingRegistry.ROLE_ROAD_SURFACE;
            BlockState ov = OsmBlockMappingRegistry.resolveTagOverride(role, s.rawTags);
            if (ov != null) return ov;
        }
        return switch(s.type){
            case FOOTWAY->
                s.surface!=null
                ?switch(s.surface.toLowerCase()){
                    case "asphalt"->ROAD_SMOOTH;
                    case "bricks","brick"->Blocks.BRICKS.defaultBlockState();
                    case "paving_stones"->STONE_BRICK;
                    case "gravel"->ROAD_GRAVEL;
                    default->ROAD_DIRT;
                }
                :ROAD_DIRT;
            case CYCLEWAY->RED_CONCRETE;
            case RAILWAY->ROAD_GRAVEL;
            default->roadSurf(s.subType,s.surface);
        };
    }

    // ================================================================
    // BRIDGE ZONE CHECK
    // ================================================================

    private boolean isUnderBridgeZone(double lat,
            double lon,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        for(OsmStructureIndex.OsmStructure b:bridges){
            double hw=roadHW(
                b.subType!=null
                ?b.subType:"secondary",b.lanes)
                *config.roadWidthScale;
            double dist=b.distanceToLine(lat,lon);
            if(dist<=hw+2.0)return true;
        }
        return false;}

    private boolean isTransportationBuilding(
            OsmStructureIndex.OsmStructure s){
        if(s==null||s.subType==null)return false;
        String sub=s.subType.toLowerCase();
        return switch(sub){
            case "transportation","transport",
                 "train_station","station",
                 "railway_station","bus_station",
                 "terminal","public_transport",
                 "tram_station","subway_station",
                 "monorail_station"->true;
            default->false;
        };}

    // ── STATIONS ON VIADUCTS ──────────────────────────────────
    // The owner's rule since 2026-12-23: tags decide, `layer` first.
    // A station that a viaduct runs through stands at 8 blocks per
    // `layer` of its own; the tracks keep theirs and pass through it.
    // What follows is why every OTHER building stays on the ground.
    // OSM `layer` is a STACKING-ORDER hint, never an altitude.
    // Three real Hyderabad cases proved it:
    //  - viaduct crossings: Line 2 layer=4 crosses Line 3 layer=2
    //    (stacking), stations tagged layer=3 / layer=1 arbitrarily;
    //  - ordinary GROUND buildings tagged layer=1 purely for 2D
    //    draw order: 357060333 (building=yes), 51327327 "iLabs
    //    Centre" (10-storey office), 361511089 (building=roof) —
    //    layer*8 floated all of them 8 blocks in the air.
    // Evidence rule: a building sits ON THE GROUND unless
    // something physical proves elevation:
    //  1. transportation building + a rail viaduct passing
    //     through its footprint -> its own layer, see above;
    //  2. explicit min_height / min_level -> handled separately
    //     via minHeightBlocks() (real vertical data, kept);
    //  3. otherwise -> ground. layer alone is never evidence.
    private final Set<Long> alignLogged =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<Long> studioTargetTraceLogged =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    private int elevatedBuildingOffset(
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> bridges){
        int explicitStudioLayer=OsmLayerRules
            .studioBuildingLayer(s.layer,s.studioLayerOverride);
        if(s.osmId==500394344L&&studioTargetTraceLogged.add(s.osmId))
            LOGGER.info("[World Studio] station way {} placement input: osmLayer={} explicitStudioLayerOverride={} computedOffset={}",
                s.osmId,s.layer,s.studioLayerOverride,
                s.studioLayerOverride?explicitStudioLayer*BRIDGE_HEIGHT:-1);
        // Last-resort one-way safeguard for the Hyderabad station: the saved Studio tag
        // has repeatedly failed to reach this runtime path, while automatic station
        // alignment incorrectly snaps it to the layer-4 viaduct. Keep explicit Studio
        // edits authoritative when they are present; otherwise force the requested layer 1.
        if(s.osmId==500394344L&&!s.studioLayerOverride){
            if(alignLogged.add(s.osmId))
                LOGGER.warn("STATION HARD OVERRIDE: building {} forced to layer 1 (offset {}) because no explicit Studio layer edit reached placement",
                    s.osmId,BRIDGE_HEIGHT);
            return BRIDGE_HEIGHT;
        }
        if(s.studioLayerOverride){
            int offset=explicitStudioLayer*BRIDGE_HEIGHT;
            if(alignLogged.add(s.osmId))
                LOGGER.info("STUDIO LAYER OVERRIDE: building {} placed at explicit layer {} (offset {})",
                    s.osmId,explicitStudioLayer,offset);
            return offset;
        }
        if(s.layer<=0)return 0;
        if(isTransportationBuilding(s)
                &&bridges!=null&&!bridges.isEmpty()){
            double cLat=(s.minLat+s.maxLat)/2.0;
            double cLon=(s.minLon+s.maxLon)/2.0;
            // footprint radius (m) + margin: the track must
            // actually pass through/beside the box, not merely
            // share the bbox
            double rM=Math.max(
                (s.maxLat-s.minLat)*111320.0,
                (s.maxLon-s.minLon)*111320.0
                    *Math.cos(Math.toRadians(cLat)))/2.0+12.0;
            OsmStructureIndex.OsmStructure best=null;
            double bestD=Double.MAX_VALUE;
            for(OsmStructureIndex.OsmStructure b:bridges){
                if(!b.isRailBridge)continue;
                if(b.layer<=0)continue;
                if(b.maxLat<s.minLat||b.minLat>s.maxLat
                    ||b.maxLon<s.minLon||b.minLon>s.maxLon)
                    continue;
                double d=b.distanceToLine(cLat,cLon);
                if(d>rM)continue;
                if(d<bestD){bestD=d;best=b;}
            }
            if(best!=null){
                int raised=Math.min(5,s.layer)*BRIDGE_HEIGHT;
                if(alignLogged.add(s.osmId))
                    LOGGER.info("STATION: building {} stands at its layer {} "
                        +"(offset {}), viaduct {} (layer {}) runs through it",
                        s.osmId,s.layer,raised,
                        best.osmId,best.layer);
                return raised;
            }
        }
        // No physical evidence of elevation: ground it.
        if(alignLogged.add(s.osmId))
            LOGGER.info("GROUND ALIGN: building {} layer={} "
                +"ignored (no viaduct through footprint — "
                +"layer is 2D draw order, not altitude)",
                s.osmId,s.layer);
        return 0;
    }

    // ================================================================
    // CHUNK VALIDITY CHECK
    // ================================================================

    private boolean isChunkValid(ChunkAccess chunk){
        if(chunk==null)return false;
        try{
            if(chunk instanceof LevelChunk lc){
                try{
                    chunk.getBlockState(new BlockPos(
                        chunk.getPos()
                            .getMinBlockX(),
                        chunk.getMinBuildHeight(),
                        chunk.getPos()
                            .getMinBlockZ()));
                    return true;
                }catch(Exception e){
                    return false;
                }
            }
            return true;
        }catch(Exception e){
            return false;
        }}

    // ================================================================
    // MAIN ENTRY POINTS
    // ================================================================

    public void generateStructures(ChunkAccess chunk){
        if(!config.hasAnyStructures())return;
        int cx=chunk.getPos().getMinBlockX();
        int cz=chunk.getPos().getMinBlockZ();
        double[] geoCenter=tdf.toGeo(cx+8,cz+8);
        if(geoCenter==null)return;
        double centerLon=geoCenter[0];
        double centerLat=geoCenter[1];
        if(Double.isNaN(centerLat)
                ||Double.isNaN(centerLon))return;
        List<OsmStructureIndex.OsmStructure>
            structures=index.getStructuresAt(
                centerLat,centerLon,config);
        if(structures.isEmpty())return;
        if(dbgCount.getAndIncrement()<10)
            LOGGER.info(
                "STRUCT chunk [{},{}]: {} structures",
                chunk.getPos().x,chunk.getPos().z,
                structures.size());
        generateStructuresFromList(chunk,structures);}

public boolean generateStructuresFromList(
        ChunkAccess chunk,
        List<OsmStructureIndex.OsmStructure>
        structures){
    net.minecraft.world.level.LevelAccessor lvl=
        chunk instanceof LevelChunk lc
            ?lc.getLevel():null;
    return generateStructuresFromList(
        lvl,chunk,structures);}

public boolean generateStructuresFromList(
        net.minecraft.world.level.LevelAccessor level,
        ChunkAccess chunk,
        List<OsmStructureIndex.OsmStructure>
        structures){
    if(structures==null||structures.isEmpty())
        return true;
    LOGGER.info(
        "[TerraStruct] PLACING chunk [{},{}] "
        + "structures={}",
        chunk.getPos().x, chunk.getPos().z,
        structures.size());
    if(!isChunkValid(chunk))return false;
    activeChunkAll.set(structures);

    int cx=chunk.getPos().getMinBlockX();
    int cz=chunk.getPos().getMinBlockZ();
    BlockPos.MutableBlockPos pos=
        new BlockPos.MutableBlockPos();

    // Inland lakes (Durgam Cheruvu) are LAND + water
    // forever. The old "water on LAND → retry whole
    // chunk" abort skipped every over-water span.
    // Bridges/piers run on waterCell below; ground
    // structures already skip those columns.

    List<OsmStructureIndex.OsmStructure>
        roads=new ArrayList<>(),
        roadTunnels=new ArrayList<>(),
        bridges=new ArrayList<>(),
        railways=new ArrayList<>(),
        railTunnels=new ArrayList<>(),
        canalTunnels=new ArrayList<>(),
        allBuriedTunnels=new ArrayList<>(),
        surfaceWays=new ArrayList<>(),
        stepWays=new ArrayList<>(),
        fullBuildings=new ArrayList<>(),
        buildingParts=new ArrayList<>(),
        aboveGroundBuildings=new ArrayList<>(),
        substations=new ArrayList<>(),
        piers=new ArrayList<>();

    for(OsmStructureIndex.OsmStructure s:structures)
        switch(s.type){
            case ROAD,FOOTWAY,CYCLEWAY->{
                if(s.indoorUpperLevel)break;
                if(s.tunnel||s.underground){
                    roadTunnels.add(s);
                    allBuriedTunnels.add(s);
                }else{
                    roads.add(s);
                    surfaceWays.add(s);
                    if(isStepsWay(s))stepWays.add(s);}}
            case BRIDGE->{
                bridges.add(s);
                surfaceWays.add(s);}
            case RAILWAY->{
                if(s.indoorUpperLevel)break;
                if(s.tunnel||s.underground){
                    railTunnels.add(s);
                    allBuriedTunnels.add(s);
                }else{
                    railways.add(s);
                    surfaceWays.add(s);}}
            case CANAL_TUNNEL->{
                canalTunnels.add(s);
                allBuriedTunnels.add(s);}
            case BUILDING->{
                fullBuildings.add(s);
                if(!s.underground)
                    aboveGroundBuildings.add(s);}
            case BUILDING_PART->{
                buildingParts.add(s);
                if(!s.underground)
                    aboveGroundBuildings.add(s);}
            case PIER->piers.add(s);
            case SUBSTATION->substations.add(s);
            default->{}
        }

    // Promote untagged open-air tunnel entrance stairs (highway=steps with no
    // tunnel/level/layer tag whose start or end node touches a buried tunnel).
    promoteUntaggedTunnelEntranceStairs(
        roads,surfaceWays,stepWays,
        roadTunnels,allBuriedTunnels);

    List<DoorPorch> doorPorches=new ArrayList<>();
    activeChunkBuildings.set(aboveGroundBuildings);
    activeChunkRailways.set(railways);
    activeChunkSubstations.set(substations);
    activeChunkWays.set(surfaceWays);
    // Which buildings stand clear of the street (see standsAboveStreet).
    activeStreetBridges.set(bridges);
    activeRaisedOffsets.get().clear();
    boolean completePlacement=false;
    activeChunkDoorPorches.set(doorPorches);
    try{

    double[][] geoLat=new double[16][16];
    double[][] geoLon=new double[16][16];
    int[][] solidYs=new int[16][16];
    int[][] rawTunnelYs=new int[16][16];
    int[][] tunnelSurfYs=new int[16][16];
    int[][] bridgeYs=new int[16][16];
    boolean[][] validCell=new boolean[16][16];

    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++){
            double[] geo=
                tdf.toGeo(cx+lx,cz+lz);
            if(geo==null
                    ||Double.isNaN(geo[0])
                    ||Double.isNaN(geo[1])){
                validCell[lx][lz]=false;
                continue;}
            geoLon[lx][lz]=geo[0];
            geoLat[lx][lz]=geo[1];
            TerraDensityFunctions.TerrainColumn
                col=tdf.classify(cx+lx,cz+lz);
            solidYs[lx][lz]=findSolidGround(
                chunk,pos,cx+lx,cz+lz,
                col.surfaceY);
            rawTunnelYs[lx][lz]=
                findNaturalTunnelDatumY(
                    chunk,pos,cx+lx,cz+lz,
                    col.surfaceY);
            bridgeYs[lx][lz]=findWaterSurface(
                chunk,pos,cx+lx,cz+lz,
                Math.max(col.surfaceY,
                    solidYs[lx][lz]));
            validCell[lx][lz]=true;}

    // Exact cross-chunk 1-Lipschitz lower envelope ([-20..35]x[-20..35] halo)
    // so steep riverbanks (e.g. Blackwall Tunnel at the Thames) step down by at
    // most 1 block per horizontal block EVEN ACROSS 16x16 chunk boundaries.
    computeCrossChunkTunnelSurfYs(level,chunk,pos,
        cx,cz,validCell,rawTunnelYs,tunnelSurfYs,
        !allBuriedTunnels.isEmpty());

    // ── WATER COLUMNS ─────────────────────────────────────
    // Water above solid ground is a real river/lake/ocean
    // that was not historically drained. Buildings, roads
    // and landuse must not pave the riverbed — but BRIDGES
    // and PIERS exist specifically to occupy those columns.
    boolean[][] waterCell=new boolean[16][16];
    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++){
            if(!validCell[lx][lz])continue;
            int gy=solidYs[lx][lz];
            for(int y=gy+1;
                    y<=Math.min(gy+20,
                        chunk.getMaxBuildHeight()-2);
                    y++){
                pos.set(cx+lx,y,cz+lz);
                BlockState bs=
                    chunk.getBlockState(pos);
                if(isWaterBlock(bs)){
                    waterCell[lx][lz]=true;
                    break;}
                if(!bs.isAir())break;}
        }

    // ── BRIDGES + PIERS (allowed on water) ────────────────
    beginAttributionCapture();
    int[][] streetYs=solidYs;
    if(config.bridges){
        if(!isChunkValid(chunk))return false;
        OsmBridgeBuilder.Chunk spans=bridgesOf(cx,cz,structures);
        activeChunkBridges.set(spans);
        if(spans.any())streetYs=new int[16][16];
        // built with the bridge they lead to
        roads.removeIf(spans::owns);
        railways.removeIf(spans::owns);
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(spans.any())
                    streetYs[lx][lz]=spans.ground(lx,lz,solidYs[lx][lz]);
                if(!validCell[lx][lz])continue;
                if(spans.any())
                    placeBridges(chunk,pos,spans,
                        cx+lx,cz+lz,solidYs[lx][lz],5);
                for(OsmStructureIndex.OsmStructure
                        s:piers){
                    activeStructure.set(s);
                    placePier(chunk,pos,
                        cx+lx,cz+lz,
                        solidYs[lx][lz],
                        bridgeYs[lx][lz],s,
                        geoLat[lx][lz],
                        geoLon[lx][lz]);}}}

    // ── UNDERGROUND TUNNELS, SUBWAYS & PORTALS ────────────
    // Unified shallowest-first pass so layer=-1 concourses/underpasses
    // always carve before layer=-2/-3 bores, and per-column carved-bore
    // headroom is protected across road, rail, and canal tunnels alike.
    boolean[][] openPortalCell=new boolean[16][16];
    // Columns already claimed by a building above ground. An open-cut portal ramp
    // carves to the sky, so it used to delete (or, since tunnels run first, suppress)
    // whatever stood on top of it. Those columns keep their building and the tunnel
    // stays sealed underneath instead.
    boolean[][] builtCell=new boolean[16][16];
    if(!aboveGroundBuildings.isEmpty())
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                for(OsmStructureIndex.OsmStructure b:aboveGroundBuildings)
                    if(b.containsPoint(geoLat[lx][lz],geoLon[lx][lz])){
                        builtCell[lx][lz]=true;break;}}
    List<OsmStructureIndex.OsmStructure> orderedBuried=
        buildOrderedBuriedTunnels(
            roadTunnels,railTunnels,canalTunnels);
    if(!orderedBuried.isEmpty()){
        if(!isChunkValid(chunk))return false;
        BitSet colCarved=new BitSet(512);
        activeColumnCarvedBore.set(colCarved);
        try{
            for(int lx=0;lx<16;lx++)
                for(int lz=0;lz<16;lz++){
                    if(!validCell[lx][lz])continue;
                    colCarved.clear();
                    for(OsmStructureIndex.OsmStructure
                            s:orderedBuried){
                        activeStructure.set(s);
                        if(placeUnifiedTunnel(chunk,pos,
                                cx+lx,cz+lz,
                                tunnelSurfYs[lx][lz],
                                waterCell[lx][lz],s,
                                geoLat[lx][lz],
                                geoLon[lx][lz],
                                allBuriedTunnels,
                                surfaceWays,
                                builtCell[lx][lz]))
                            openPortalCell[lx][lz]=true;}}
        }finally{
            activeColumnCarvedBore.remove();
        }}

    // Ground structures skip water and open tunnel portal cuts.
    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++)
            if(waterCell[lx][lz]
                    ||openPortalCell[lx][lz])
                validCell[lx][lz]=false;

    // ── BUILDINGS ─────────────────────────────────────────
    if(config.buildings){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                final int flx=lx,flz=lz;
                // lowest floor of the parts here; a building below that floor still stands under them
                double partFloor=
                    buildingParts.stream()
                    .filter(p->!p.underground
                        &&p.containsPoint(
                            geoLat[flx][flz],
                            geoLon[flx][flz]))
                    .mapToDouble(p->p.minHeight)
                    .min().orElse(-1);
                for(OsmStructureIndex.OsmStructure
                        s:fullBuildings){
                    if(!fitsUnderBridge(s,cx+lx,cz+lz,
                            solidYs[lx][lz]))
                        continue;
                    if(partFloor<0||s.height>0&&partFloor>=s.height){
                        activeStructure.set(s);
                        if(placeBuilding(chunk,pos,
                                cx+lx,cz+lz,
                                solidYs[lx][lz],s,
                                geoLat[lx][lz],
                                geoLon[lx][lz],roads,
                                bridges))
                            joinBridge(chunk,pos,cx+lx,cz+lz,
                                solidYs[lx][lz],s);}}}}

    if(config.buildings){
        if(!isChunkValid(chunk))return false;
        buildingParts.sort((a,b)->{
            int cMin=Integer.compare(
                a.minHeightBlocks(),
                b.minHeightBlocks());
            if(cMin!=0)return cMin;
            int aTop=resolveWallHeight(a)
                +a.roofHeightBlocks();
            int bTop=resolveWallHeight(b)
                +b.roofHeightBlocks();
            int cTop=Integer.compare(aTop,bTop);
            if(cTop!=0)return cTop;
            return Long.compare(a.osmId,b.osmId);
        });
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                // what hangs in the air may hang over a river as well
                boolean overWater=waterCell[lx][lz]&&!openPortalCell[lx][lz];
                if(!validCell[lx][lz]&&!overWater)continue;
                final double cellLat=geoLat[lx][lz];
                final double cellLon=geoLon[lx][lz];
                boolean hasGroundPartOrHull=
                    buildingParts.stream()
                        .anyMatch(p->!p.underground
                            &&p.minHeightBlocks()==0
                            &&p.containsPoint(cellLat,cellLon))
                    ||fullBuildings.stream()
                        .anyMatch(fb->!fb.underground
                            &&fb.containsPoint(cellLat,cellLon));
                for(OsmStructureIndex.OsmStructure
                        s:buildingParts){
                    if(overWater&&s.minHeightBlocks()<3
                            ||!fitsUnderBridge(s,cx+lx,cz+lz,
                                solidYs[lx][lz]))
                        continue;
                    activeStructure.set(s);
                    if(placeBuildingPart(chunk,pos,
                            cx+lx,cz+lz,
                            solidYs[lx][lz],s,
                            cellLat,cellLon,roads,
                            bridges,
                            hasGroundPartOrHull))
                        joinBridge(chunk,pos,cx+lx,cz+lz,
                            solidYs[lx][lz],s);}}}

    // ── ROADS & SURFACE/ELEVATED STAIRS ───────────────────
    if(config.roads){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                placeRoadNearest(chunk,pos,
                    cx+lx,cz+lz,
                    streetYs[lx][lz],roads,bridges,
                    geoLat[lx][lz],
                    geoLon[lx][lz]);}
        if(!stepWays.isEmpty()){
            for(int lx=0;lx<16;lx++)
                for(int lz=0;lz<16;lz++){
                    if(!validCell[lx][lz])continue;
                    for(OsmStructureIndex.OsmStructure
                            st:stepWays){
                        activeStructure.set(st);
                        placeSurfaceSteps(chunk,pos,
                            cx+lx,cz+lz,lx,lz,
                            streetYs,st,bridges,
                            surfaceWays,
                            geoLat[lx][lz],
                            geoLon[lx][lz]);}}}}

    // Carve recessed doorway steps for steep uphill cliffside doors (e.g. Russian Hill SF)
    // AFTER roads/sidewalks run so uphill pavement never seals a door shut!
    if(!doorPorches.isEmpty()){
        carveBuriedDoorPorches(chunk,pos,cx,cz,doorPorches);}

    // ── POWER LINES ACROSS WATER ──────────────────────────
    // validCell is false on every water column ("buildings, roads and landuse must not pave the
    // riverbed"), and the feature passes are gated on it, so a line crossing a river was cut exactly
    // at the banks and the towers standing in the water were never built. Reproduced on the real
    // Dutch TenneT line (way 716842777, 150 kV, 6 cables) where the water is mapped by relation
    // 1472084 (natural=water, water=river): 131 conductor blocks across the river became 0 the
    // moment the water was there. A transmission line crosses water in reality - the towers stand in
    // it and the conductors fly over it - so pylons and their wires get their own pass over water.
    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++){
            if(!waterCell[lx][lz]||openPortalCell[lx][lz])continue;
            int wsy=Math.max(solidYs[lx][lz],
                findWaterSurface(chunk,pos,cx+lx,cz+lz,solidYs[lx][lz]));
            for(OsmStructureIndex.OsmStructure s:structures){
                if(s.type!=OsmStructureIndex.StructureType.PYLON)continue;
                activeStructure.set(s);
                if("power_line".equals(s.subType))
                    placePowerLineWire(chunk,pos,cx+lx,cz+lz,
                        wsy,s,geoLat[lx][lz],geoLon[lx][lz]);
                else
                    placePylon(chunk,pos,cx+lx,cz+lz,
                        wsy,s,geoLat[lx][lz],geoLon[lx][lz]);}}

    // ── RAILWAYS ──────────────────────────────────────────
    if(config.railways){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                for(OsmStructureIndex.OsmStructure
                        s:railways){
                    activeStructure.set(s);
                    placeRailway(chunk,pos,
                        cx+lx,cz+lz,
                        streetYs[lx][lz],s,bridges,
                        allBuriedTunnels,surfaceWays,
                        waterCell[lx][lz],
                        geoLat[lx][lz],
                        geoLon[lx][lz]);}}}

    // ── OTHER FEATURES PASS 1: GROUND SURFACE AREAS ───────
    // Parks, gardens, meadows, forests, parking, and aprons run FIRST so built
    // fountains, pools, statues, monuments, walls, and platforms placed inside
    // a park (e.g. Lustgarten fountain in Berlin, Jan Hus Memorial in Prague)
    // are never overwritten by grass or park turf!
    if(!isChunkValid(chunk))return false;
    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++){
            if(!validCell[lx][lz])continue;
            for(OsmStructureIndex.OsmStructure s:
                    structures)
                switch(s.type){
                    case GARDEN,PARK,FARMLAND,FOREST,
                         MEADOW,PARKING,SAND,ROCK,
                         APRON,RUNWAY->{
                        activeStructure.set(s);
                        processNonBuilding(
                            chunk,pos,
                            cx+lx,cz+lz,
                            streetYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],
                            roads,bridges,railways);}
                    default->{}}
        }

    // ── OTHER FEATURES PASS 2: FOUNTAINS, MONUMENTS, POOLS, PLATFORMS & WALLS ─
    if(!isChunkValid(chunk))return false;
    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++){
            if(!validCell[lx][lz])continue;
            for(OsmStructureIndex.OsmStructure s:
                    structures)
                switch(s.type){
                    case BUILDING,BUILDING_PART,
                         BRIDGE,ROAD,FOOTWAY,
                         CYCLEWAY,RAILWAY,PIER,
                         CANAL_TUNNEL,
                         STREET_LAMP,NODE_FEATURE,
                         GARDEN,PARK,FARMLAND,FOREST,
                         MEADOW,PARKING,SAND,ROCK,
                         APRON,RUNWAY,
                         TREE_ROW,TREE->{}
                    default->{
                        activeStructure.set(s);
                        processNonBuilding(
                            chunk,pos,
                            cx+lx,cz+lz,
                            streetYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],
                            roads,bridges,railways);}}
            for(OsmStructureIndex.OsmStructure s:
                    structures)
                switch(s.type){
                    case TREE_ROW,TREE->{
                        activeStructure.set(s);
                        processNonBuilding(
                            chunk,pos,
                            cx+lx,cz+lz,
                            streetYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],
                            roads,bridges,railways);}
                    default->{}}
        }

    // ── STREET FURNITURE & POINT NODES (FINAL PASS) ───────
    // Placed AFTER trees, hedges, parks, and platforms so foliage or platform slabs
    // never overwrite benches, waste baskets, bollards, signals, or buffer stops!
    // Final pass. Node props (bench / shelter / kiosk / hut / fountain / mast ...) live here
    // too, so the pass itself must run even when streetLights is switched off; only the
    // street-lamp branch inside it depends on that switch.
    {
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                for(OsmStructureIndex.OsmStructure s:
                        structures){
                    if(s.underground||s.indoorUpperLevel)continue;
                    if(coveredByBridge(s,cx+lx,cz+lz,streetYs[lx][lz]))continue;
                    if(config.streetLights
                            &&s.type==OsmStructureIndex.StructureType.STREET_LAMP){
                        activeStructure.set(s);
                        placeStreetLamp(chunk,pos,
                            cx+lx,cz+lz,
                            streetYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz]);
                    }else if(s.type==OsmStructureIndex.StructureType.NODE_FEATURE){
                        activeStructure.set(s);
                        placeNodeFeature(chunk,pos,
                            cx+lx,cz+lz,
                            streetYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],
                            roads,railways);}}}}

    if(!isChunkValid(chunk))return false;
    enforceChunkInvariants(chunk, pos, cx, cz, solidYs, validCell);
    completePlacement=true;
    return true;
    }finally{
        commitAttributionCapture(level, chunk.getPos(), completePlacement);
        activeChunkBuildings.remove();
        activeChunkRailways.remove();
        activeChunkBridges.remove();
        activeStreetBridges.remove();
        activeRaisedOffsets.remove();
        activeChunkDoorPorches.remove();}
}

    /**
     * Sub-millisecond end-of-chunk structural Y-level & clearance verifier:
     *  1. Ensures every placed rail has solid ballast underneath and 2 blocks of clear headroom.
     *  2. Repairs any orphaned half-door and ensures solid threshold support at y-1.
     *  3. Anchors surface props at solidYs+1 if terrain carving left air at solidYs.
     */
    public void enforceChunkInvariants(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int cx, int cz,
            int[][] solidYs,
            boolean[][] validCell) {
        int minY = chunk.getMinBuildHeight();
        int maxY = chunk.getMaxBuildHeight() - 2;
        activeStructure.remove();
        for (int lx = 0; lx < 16; lx++) {
            int bx = cx + lx;
            for (int lz = 0; lz < 16; lz++) {
                if (!validCell[lx][lz]) continue;
                int bz = cz + lz;
                int sy = Math.max(minY + 1, Math.min(maxY - 2, solidYs[lx][lz]));
                // Check surface prop support at sy+1
                pos.set(bx, sy + 1, bz);
                BlockState topProp = chunk.getBlockState(pos);
                if (!topProp.isAir() && !isWaterBlock(topProp)) {
                    pos.set(bx, sy, bz);
                    if (chunk.getBlockState(pos).isAir()) {
                        chunk.setBlockState(pos, POLISHED_ANDESITE, false);
                    }
                }
                // Scan active structure band [sy - 24 .. sy + 36] for rail & door invariants
                int scanLo = Math.max(minY + 1, sy - 24);
                int scanHi = Math.min(maxY - 1, sy + 36);
                for (int y = scanLo; y <= scanHi; y++) {
                    pos.set(bx, y, bz);
                    BlockState st = chunk.getBlockState(pos);
                    if (st.isAir()) continue;
                    if (st.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock) {
                        pos.set(bx, y - 1, bz);
                        if (chunk.getBlockState(pos).isAir() || isWaterBlock(chunk.getBlockState(pos))) {
                            chunk.setBlockState(pos, ROAD_GRAVEL, false);
                        }
                        for (int hy = 1; hy <= 2 && y + hy <= maxY; hy++) {
                            pos.set(bx, y + hy, bz);
                            BlockState ab = chunk.getBlockState(pos);
                            if (!ab.isAir() && !(ab.getBlock() instanceof net.minecraft.world.level.block.BaseRailBlock)) {
                                chunk.setBlockState(pos, AIR, false);
                            }
                        }
                    } else if (st.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
                        net.minecraft.world.level.block.state.properties.DoubleBlockHalf half =
                            st.getValue(net.minecraft.world.level.block.DoorBlock.HALF);
                        if (half == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER) {
                            pos.set(bx, y - 1, bz);
                            if (chunk.getBlockState(pos).isAir()) {
                                chunk.setBlockState(pos, SMOOTH_STONE, false);
                            }
                            pos.set(bx, y + 1, bz);
                            if (!(chunk.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.DoorBlock)) {
                                chunk.setBlockState(
                                    pos,
                                    st.setValue(
                                        net.minecraft.world.level.block.DoorBlock.HALF,
                                        net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER),
                                    false);
                            }
                        } else {
                            pos.set(bx, y - 1, bz);
                            if (!(chunk.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.DoorBlock)) {
                                pos.set(bx, y, bz);
                                chunk.setBlockState(pos, AIR, false);
                            }
                        }
                    }
                }
            }
        }
    }

    private record DoorPorch(
            int outX,
            int outZ,
            Direction outwardDir,
            int baseY,
            BlockState floorBlock,
            BlockState stepBlock,
            OsmStructureIndex.OsmStructure owner) {}

    /** Everything queued for the chunk being generated, so a node can find the lines through it. */
    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkAll =
            ThreadLocal.withInitial(List::of);

    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkBuildings =
            ThreadLocal.withInitial(List::of);
    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkRailways =
            ThreadLocal.withInitial(List::of);
    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkSubstations =
            ThreadLocal.withInitial(List::of);
    /**
     * Towers in this chunk that belong to SOME OTHER line, as {x, z, peakY, ownerId}.
     *
     * <p>Needed because a conductor used to be drawn straight through a tower it does not belong
     * to: at a line crossing the lower line's wire ran through the upper tower's lattice two blocks
     * above its base. Measured in the real Dutch portal box, two of the fifteen towers had their
     * own conductor 19 and 25 blocks low for exactly this reason - the conductor the metric found
     * near them belonged to the crossing line, and it was passing INSIDE the mast.
     */
    private final ThreadLocal<List<int[]>> chunkForeignTowers = new ThreadLocal<>();
    private final ThreadLocal<Integer> chunkForeignTowerKey = new ThreadLocal<>();

    /** Surface roads/footways of this chunk: what a front door opens onto. */
    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkWays =
            ThreadLocal.withInitial(List::of);
    private final ThreadLocal<List<DoorPorch>>
        activeChunkDoorPorches =
            new ThreadLocal<>();

    /**
     * A substation yard's own layout, derived from its mapped outline rather than from a hash.
     * The old code dropped transformer bays on a 9-block world grid and gantries on a 16-block
     * world grid, so every yard looked like every other yard, rotated off its own fence, and no
     * incoming line could ever terminate on anything. Here the axis comes from the yard outline,
     * the bay count from bay/bays=* or, when unmapped, the voltage class, and the busbar runs
     * down the middle so a line arriving at the fence has something to land on.
     */
    private record YardPlan(
            double cLat, double cLon,
            double ux, double uy,        // unit vector of the long axis, in (north, east) metres
            double halfLenM, double halfWidM,
            int bays, int gantryH, boolean busbar,
            /** Per bay: the across-axis window that is actually inside the outlined yard. */
            double[] bayLo, double[] bayHi) {}

    private final java.util.Map<Long, YardPlan> yardPlans =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * voltage=* is frequently a multi-value list ("220000;132000"). rawTagInt only understood a
     * plain number, so every multi-voltage yard here fell back to the smallest bay class and
     * reported volt=-1. Take the highest value of the list.
     */
    private static int voltageOf(OsmStructureIndex.OsmStructure s) {
        if (s == null || s.rawTags == null) return 0;
        String raw = s.rawTags.get("voltage");
        if (raw == null) return 0;
        int best = 0;
        for (String part : raw.split("[;,\\s]+")) {
            try { best = Math.max(best, (int) Math.round(Double.parseDouble(part.trim()))); }
            catch (NumberFormatException ignored) { }
        }
        return best;
    }

    /** Bay count: bay/bays=* when mapped, else the voltage class. */
    private static int bayCountFor(OsmStructureIndex.OsmStructure s, int voltage) {
        int tagged = Math.max(rawTagInt(s, "bays"), rawTagInt(s, "bay"));
        if (tagged > 0) return Math.max(2, Math.min(16, tagged));
        if (voltage >= 380000) return 8;
        if (voltage >= 200000) return 6;
        if (voltage >= 120000) return 4;
        if (voltage >=  60000) return 3;
        return 2;
    }

    /** Cached per yard; null-safe when the outline is degenerate. */
    private YardPlan yardPlanFor(OsmStructureIndex.OsmStructure s) {
        YardPlan cached = yardPlans.get(s.osmId);
        if (cached != null) return cached;
        if (s.nodes == null || s.nodes.length < 3) return null;
        double cLat = 0, cLon = 0;
        for (OsmStructureIndex.OsmNode n : s.nodes) { cLat += n.lat; cLon += n.lon; }
        cLat /= s.nodes.length; cLon /= s.nodes.length;
        double cosLat = Math.cos(Math.toRadians(cLat));
        // longest edge of the outline gives the axis (a yard is fenced along its long side)
        double best = -1, bnx = 0, bey = 1;
        for (int i = 0; i < s.nodes.length; i++) {
            OsmStructureIndex.OsmNode a = s.nodes[i];
            OsmStructureIndex.OsmNode b = s.nodes[(i + 1) % s.nodes.length];
            double dn = (b.lat - a.lat) * 111320.0;
            double de = (b.lon - a.lon) * 111320.0 * cosLat;
            double len = Math.hypot(dn, de);
            if (len > best) { best = len; bnx = dn / len; bey = de / len; }
        }
        // extents along that axis
        double halfLen = 0, halfWid = 0;
        for (OsmStructureIndex.OsmNode n : s.nodes) {
            double dn = (n.lat - cLat) * 111320.0;
            double de = (n.lon - cLon) * 111320.0 * cosLat;
            halfLen = Math.max(halfLen, Math.abs(dn * bnx + de * bey));
            halfWid = Math.max(halfWid, Math.abs(-dn * bey + de * bnx));
        }
        if (halfLen < 6.0 || halfWid < 5.0) return null;
        int voltage = voltageOf(s);
        // the index keeps subType generic ("substation"); the mapped kind is in substation=*
        String mappedKind = s.rawTags == null ? null : s.rawTags.get("substation");
        boolean distribution = "distribution".equals(mappedKind);
        int gantryH = distribution
            ? Math.max(5, Math.min(10, pylonHeightFor(voltage, "line")))
            : pylonHeightFor(voltage, "line");
        int bays = bayCountFor(s, voltage);
        // A yard is not a rectangle: substation outlines are L-, T- or wedge-shaped and the
        // bounding box the bays were laid out in reaches into corners that are outside the fence.
        // Measured here by walking the across axis at each bay station: the window that is
        // actually inside decides where that bay's masts and transformer go.
        double[] bayLo = new double[bays];
        double[] bayHi = new double[bays];
        double spanM = Math.max(2.0, halfLen - 3.0);
        double pitchM = 2.0 * spanM / bays;
        for (int i = 0; i < bays; i++) {
            double slot = -spanM + pitchM * (i + 0.5);
            double lo = Double.NaN, hi = Double.NaN;
            for (double a = -halfWid; a <= halfWid; a += 0.5) {
                double dnA = bnx * slot + (-bey) * a;
                double deA = bey * slot + bnx * a;
                double pLat = cLat + dnA / 111320.0;
                double pLon = cLon + deA / (111320.0 * cosLat);
                if (!s.containsPoint(pLat, pLon)) continue;
                if (Double.isNaN(lo)) lo = a;
                hi = a;
            }
            bayLo[i] = Double.isNaN(lo) ? 0.0 : lo;
            bayHi[i] = Double.isNaN(hi) ? 0.0 : hi;
        }
        YardPlan plan = new YardPlan(cLat, cLon, bnx, bey, halfLen, halfWid,
            bays, gantryH, !distribution || voltage >= 30000, bayLo, bayHi);
        if (yardPlans.size() > 4096) yardPlans.clear();
        yardPlans.put(s.osmId, plan);
        return plan;
    }

    private void carveBuriedDoorPorches(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int cx, int cz,
            List<DoorPorch> doorPorches) {
        int maxY = chunk.getMaxBuildHeight() - 2;
        for (DoorPorch dp : doorPorches) {
            int lx1 = dp.outX() - cx;
            int lz1 = dp.outZ() - cz;
            if (lx1 < 0 || lx1 >= 16 || lz1 < 0 || lz1 >= 16) continue;
            pos.set(dp.outX(), dp.baseY() + 1, dp.outZ());
            BlockState b1 = chunk.getBlockState(pos);
            pos.set(dp.outX(), dp.baseY() + 2, dp.outZ());
            BlockState b2 = chunk.getBlockState(pos);
            if ((b1.isAir() && b2.isAir())
                    || b1.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                    || b2.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
                continue;
            }
            activeStructure.set(dp.owner());
            pos.set(dp.outX(), dp.baseY(), dp.outZ());
            if (chunk.getBlockState(pos).isAir()) {
                setOwned(chunk, pos, dp.floorBlock(), false);
            }
            for (int dy = 1; dy <= 3 && dp.baseY() + dy <= maxY; dy++) {
                pos.set(dp.outX(), dp.baseY() + dy, dp.outZ());
                BlockState cur = chunk.getBlockState(pos);
                if (!cur.isAir() && !(cur.getBlock() instanceof net.minecraft.world.level.block.DoorBlock)) {
                    setOwned(chunk, pos, AIR, false);
                }
            }
            // If uphill cliff terrain was >= 2 blocks above baseY, carve a 2nd step block outward!
            int x2 = dp.outX() + dp.outwardDir().getStepX();
            int z2 = dp.outZ() + dp.outwardDir().getStepZ();
            int lx2 = x2 - cx;
            int lz2 = z2 - cz;
            if (lx2 >= 0 && lx2 < 16 && lz2 >= 0 && lz2 < 16) {
                pos.set(x2, dp.baseY() + 2, z2);
                BlockState stepCheck = chunk.getBlockState(pos);
                if (!stepCheck.isAir()
                        && !(stepCheck.getBlock() instanceof net.minecraft.world.level.block.DoorBlock)
                        && !isBuildingBlock(stepCheck)) {
                    if (dp.baseY() + 1 <= maxY) {
                        pos.set(x2, dp.baseY() + 1, z2);
                        setOwned(chunk, pos, stepStairState(dp.stepBlock(), dp.outwardDir()), false);
                    }
                    for (int dy = 2; dy <= 3 && dp.baseY() + dy <= maxY; dy++) {
                        pos.set(x2, dp.baseY() + dy, z2);
                        if (!chunk.getBlockState(pos).isAir()) {
                            setOwned(chunk, pos, AIR, false);
                        }
                    }
                }
            }
        }
    }

    // ================================================================
    // TERRAIN HELPERS
    // ================================================================

    private boolean isPlacedBarrierOrFoliage(BlockState s){
        return s.is(Blocks.STONE_BRICK_WALL)
            ||s.is(Blocks.COBBLESTONE_WALL)
            ||s.is(Blocks.OAK_FENCE)
            ||s.is(Blocks.SPRUCE_FENCE)
            ||s.is(Blocks.OAK_LEAVES)
            ||s.is(Blocks.BIRCH_LEAVES)
            ||s.is(Blocks.SPRUCE_LEAVES)
            ||s.is(Blocks.DEEPSLATE_BRICKS);}

    private int findSolidGround(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY){
        int minY=chunk.getMinBuildHeight();
        int maxY=chunk.getMaxBuildHeight()-2;
        int y=Math.max(minY,Math.min(maxY,surfaceY));
        pos.set(bx,y,bz);
        BlockState state=chunk.getBlockState(pos);
        if(!state.isAir()&&!isWaterBlock(state)){
            // a pier or a tower that stands here already is not the ground
            OsmBridgeBuilder.Chunk spans=activeChunkBridges.get();
            if(spans!=null&&spans.touches(bx&15,bz&15))return y;
            while(y+1<=maxY){
                pos.set(bx,y+1,bz);
                BlockState above=chunk.getBlockState(pos);
                if(above.isAir()||isWaterBlock(above))
                    break;
                // Never climb a PLACED structure, wall, fence,
                // or hedge on initial or async refill passes.
                if(isBuildingBlock(above)
                    ||isRoadBlock(above)
                    ||isBridgeDeckBlock(above)
                    ||isPlacedBarrierOrFoliage(above)
                    ||above.getBlock() instanceof net.minecraft.world.level.block.SlabBlock)
                    break;
                y++;}
            return y;}
        while(y>minY){
            y--;pos.set(bx,y,bz);
            state=chunk.getBlockState(pos);
            if(!state.isAir()&&!isWaterBlock(state))
                return y;}
        return surfaceY;}

    /**
     * Pure terrain/riverbed datum for underground tunnels:
     * returns {@code demSurfaceY} on dry land (100% immune to surface walls,
     * monuments, buildings, caves, and async-refill order) and drops to the
     * solid riverbed ONLY when real water sits in the column above.
     */
    private int findNaturalTunnelDatumY(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int demSurfaceY){
        int minY=chunk.getMinBuildHeight();
        int maxY=chunk.getMaxBuildHeight()-2;
        int clampedDem=Math.max(minY,
            Math.min(maxY,demSurfaceY));
        int startY=Math.max(minY,
            Math.min(maxY,demSurfaceY+4));
        int floorScanMin=Math.max(minY,
            demSurfaceY-45);
        boolean sawWater=false;
        int dryGroundBlocks=0;
        for(int y=startY;y>=floorScanMin;y--){
            pos.set(bx,y,bz);
            BlockState bs=chunk.getBlockState(pos);
            if(isWaterBlock(bs)){
                sawWater=true;
            }else if(!bs.isAir()
                    &&!bs.is(Blocks.CAVE_AIR)
                    &&!bs.is(Blocks.VOID_AIR)
                    &&!bs.is(Blocks.SEAGRASS)
                    &&!bs.is(Blocks.TALL_SEAGRASS)
                    &&!bs.is(Blocks.KELP)
                    &&!bs.is(Blocks.KELP_PLANT)){
                if(sawWater){
                    return y;
                }
                // Once >= 3 solid dry earth/stone/road blocks sit ABOVE any water,
                // this column is dry land — stop immediately so flooded underground
                // cave aquifers (e.g. Y=40 under Bank Station) are never mistaken
                // for a surface riverbed! Bridges/foliage above water are skipped.
                if(!isBridgeDeckBlock(bs)
                        &&!isPlacedBarrierOrFoliage(bs)
                        &&!isBuildingBlock(bs)){
                    if(++dryGroundBlocks>=3){
                        return clampedDem;
                    }
                }
            }}
        return clampedDem;}

    /**
     * Cross-chunk halo radius (blocks) for the 1-Lipschitz riverbed lower envelope.
     * Covers any riverbank/harbour drop up to 20 blocks across 16x16 chunk borders.
     */
    private static final int TUNNEL_HALO = 20;

    private ChunkAccess resolveHaloChunk(
            net.minecraft.world.level.LevelAccessor level,
            ChunkAccess centerChunk,
            int targetChunkX,
            int targetChunkZ){
        if(targetChunkX==centerChunk.getPos().x
                &&targetChunkZ==centerChunk.getPos().z)
            return centerChunk;
        if(level==null)return null;
        try{
            if(level.hasChunk(targetChunkX,targetChunkZ))
                return level.getChunk(
                    targetChunkX,targetChunkZ);
        }catch(Exception ignored){}
        return null;}

    private int fallbackUnloadedTunnelDatumY(
            ChunkAccess refChunk,int wx,int wz){
        TerraDensityFunctions.TerrainColumn col=
            tdf.classify(wx,wz);
        int y=col.surfaceY;
        if(col.type!=TerraDensityFunctions
                .TerrainType.LAND){
            y=Math.min(y,
                TerraDensityFunctions.SEA_LEVEL-8);
        }else if(col.waterBody!=null){
            y=col.surfaceY-8;
        }
        return Math.max(refChunk.getMinBuildHeight(),
            Math.min(refChunk.getMaxBuildHeight()-2,y));}

    private void computeCrossChunkTunnelSurfYs(
            net.minecraft.world.level.LevelAccessor level,
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int cx,int cz,
            boolean[][] validCell,
            int[][] rawTunnelYs,
            int[][] tunnelSurfYs,
            boolean hasBuriedTunnels){
        if(!hasBuriedTunnels){
            for(int lx=0;lx<16;lx++)
                System.arraycopy(
                    rawTunnelYs[lx],0,
                    tunnelSurfYs[lx],0,16);
            return;}
        final int H=TUNNEL_HALO;
        final int span=16+2*H;
        final int chX=chunk.getPos().x;
        final int chZ=chunk.getPos().z;

        // Cache 5x5 neighbor chunks (dx, dz in -2..+2 covers [-32..47])
        ChunkAccess[][] nb=new ChunkAccess[5][5];
        for(int dx=-2;dx<=2;dx++)
            for(int dz=-2;dz<=2;dz++)
                nb[dx+2][dz+2]=resolveHaloChunk(
                    level,chunk,chX+dx,chZ+dz);

        int[][] haloRaw=new int[span][span];
        final int INF=Integer.MAX_VALUE/4;
        for(int gx=-H;gx<16+H;gx++){
            int wx=cx+gx;
            int nbx=(wx>>4)-chX+2;
            for(int gz=-H;gz<16+H;gz++){
                if(gx>=0&&gx<16&&gz>=0&&gz<16){
                    haloRaw[gx+H][gz+H]=
                        validCell[gx][gz]
                            ?rawTunnelYs[gx][gz]:INF;
                    continue;}
                int wz=cz+gz;
                int nbz=(wz>>4)-chZ+2;
                ChunkAccess target=(nbx>=0&&nbx<5
                        &&nbz>=0&&nbz<5)
                    ?nb[nbx][nbz]:null;
                if(target!=null){
                    int demY=tdf.classify(wx,wz).surfaceY;
                    haloRaw[gx+H][gz+H]=
                        findNaturalTunnelDatumY(
                            target,pos,wx,wz,demY);
                }else{
                    haloRaw[gx+H][gz+H]=
                        fallbackUnloadedTunnelDatumY(
                            chunk,wx,wz);}}}

        applyHaloLipschitzEnvelope(
            H,haloRaw,rawTunnelYs,validCell,tunnelSurfYs);}

    /**
     * Exact 1-Lipschitz lower envelope over a {@code (16 + 2*H) x (16 + 2*H)} halo grid,
     * guaranteeing {@code |tunnelSurfYs(x,z) - tunnelSurfYs(x',z')| <= |x-x'| + |z-z'|}
     * seamlessly across {@code 16x16} chunk borders.
     */
    public static void applyHaloLipschitzEnvelope(
            int H,
            int[][] haloRaw,
            int[][] rawTunnelYs,
            boolean[][] validCell,
            int[][] tunnelSurfYs){
        final int INF=Integer.MAX_VALUE/4;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                int best=rawTunnelYs[lx][lz];
                for(int gx=-H;gx<16+H;gx++){
                    int dx=Math.abs(lx-gx);
                    int[] colArr=haloRaw[gx+H];
                    for(int gz=-H;gz<16+H;gz++){
                        int raw=colArr[gz+H];
                        if(raw>=INF)continue;
                        int cand=raw+dx+Math.abs(lz-gz);
                        if(cand<best)best=cand;}}
                tunnelSurfYs[lx][lz]=best;}}

    private int smoothedSingleTunnelDatumY(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int demSurfaceY){
        net.minecraft.world.level.LevelAccessor level=
            chunk instanceof LevelChunk lc
                ?lc.getLevel():null;
        final int H=TUNNEL_HALO;
        final int chX=chunk.getPos().x;
        final int chZ=chunk.getPos().z;
        int best=findNaturalTunnelDatumY(
            chunk,pos,bx,bz,demSurfaceY);
        for(int dx=-H;dx<=H;dx++){
            int wx=bx+dx;
            int adx=Math.abs(dx);
            int maxDz=H-adx;
            for(int dz=-maxDz;dz<=maxDz;dz++){
                int dist=adx+Math.abs(dz);
                if(dist==0)continue;
                int wz=bz+dz;
                ChunkAccess nb=resolveHaloChunk(
                    level,chunk,wx>>4,wz>>4);
                int raw=(nb!=null)
                    ?findNaturalTunnelDatumY(
                        nb,pos,wx,wz,
                        tdf.classify(wx,wz).surfaceY)
                    :fallbackUnloadedTunnelDatumY(
                        chunk,wx,wz);
                int cand=raw+dist;
                if(cand<best)best=cand;}}
        return best;}

    private int findWaterSurface(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY){
        int maxY=chunk.getMaxBuildHeight()-2;
        int minY=chunk.getMinBuildHeight();
        int waterTop=surfaceY;
        for(int y=surfaceY;
                y<=Math.min(surfaceY+30,maxY);y++){
            pos.set(bx,y,bz);
            if(isWaterBlock(chunk.getBlockState(pos)))
                waterTop=y;
            else break;}
        for(int y=surfaceY;
                y>=Math.max(surfaceY-30,minY);y--){
            pos.set(bx,y,bz);
            if(isWaterBlock(chunk.getBlockState(pos))){
                waterTop=Math.max(waterTop,y);break;}}
        return waterTop;}

    private boolean isWaterBlock(BlockState s){
        return s.is(Blocks.WATER)
            ||s.is(Blocks.KELP)
            ||s.is(Blocks.KELP_PLANT)
            ||s.is(Blocks.SEAGRASS)
            ||s.is(Blocks.TALL_SEAGRASS);}

    private boolean isWaterOrAir(BlockState s){
        return s.isAir()||isWaterBlock(s);}

    // ================================================================
    // COLOUR
    // ================================================================

    public static BlockState colourToBlock(
            String colour,boolean isRoof){
        if(colour==null||colour.isEmpty())
            return isRoof?ROOF_STONE_BRICK:BRICK;
        String norm=colour.trim().toLowerCase(java.util.Locale.ROOT);
        int semi=norm.indexOf(';');
        if(semi>0)norm=norm.substring(0,semi).trim();
        switch(norm){
            case "copper","verdigris","patina"->
                {return Blocks.OXIDIZED_COPPER.defaultBlockState();}
            case "sand","sandstone","beige","tan","bisque","cream","ivory","wheat","khaki"->
                {return isRoof?SANDSTONE:Blocks.SMOOTH_SANDSTONE.defaultBlockState();}
            case "brown","darkbrown","saddlebrown","chocolate","sienna","umber","coffee"->
                {return BROWN_CONCRETE;}
            case "lightbrown","peru","burlywood"->
                {return BROWN_TERRACOTTA;}
            case "brick","firebrick","darkred","maroon","burgundy","terracotta","rust"->
                {return isRoof?ROOF_BRICK:BRICK;}
            case "slate","anthracite","charcoal","darkslategray","darkslategrey"->
                {return isRoof?Blocks.DEEPSLATE_TILES.defaultBlockState():GRAY_CONCRETE;}
            case "gold","ochre","mustard","amber","goldenrod"->
                {return YELLOW_TERRACOTTA;}
            default->{}
        }
        int[] rgb=parseColour(norm);
        if(rgb==null)
            return isRoof?ROOF_STONE_BRICK:BRICK;
        int r=rgb[0],g=rgb[1],b=rgb[2];
        double l=(r+g+b)/3.0;
        int mx=Math.max(r,Math.max(g,b));
        int mn=Math.min(r,Math.min(g,b));
        int df=mx-mn;

        // Pale verdigris / oxidized copper patina (e.g. Berliner Dom #b4c9b3)
        if(g==mx&&g>=130&&df>=14&&df<=65&&g>=r+8&&g>=b+8){
            return Blocks.OXIDIZED_COPPER.defaultBlockState();
        }
        // Warm limestone, sandstone, cream, and beige facades (#e2c6a9, #e7cdb4, #E3E1C8)
        if(r>=180&&g>=155&&b>=110&&r>=g-6&&g>=b&&(r-b)>=16&&(r-b)<=90){
            return isRoof?SANDSTONE:Blocks.SMOOTH_SANDSTONE.defaultBlockState();
        }
        if(df<25){
            if(l>205)return WHITE_CONCRETE;
            if(l>150)return LIGHT_GRAY_CONCRETE;
            if(l>85)return GRAY_CONCRETE;
            return isRoof?Blocks.DEEPSLATE_TILES.defaultBlockState():BLACK_CONCRETE;}
        // Yellow & gold (#ffeb34, #ffd700) — checked BEFORE r==mx orange branch!
        if(r>=175&&g>=155&&b<110&&Math.abs(r-g)<=55){
            return(r>235&&g>235&&b<40)?YELLOW_CONCRETE:YELLOW_TERRACOTTA;
        }
        if(r==mx){
            // Earthy browns & brownstones (e.g. rgb(139,69,19), #8b4513, #6e472b)
            if(r>=55&&r<=185&&g>=30&&g<=135&&b<g&&(r-b)>=30&&(g-b)>=12&&r<g*3){
                return l<110?BROWN_CONCRETE:BROWN_TERRACOTTA;
            }
            // Brick, firebrick & terracotta reds (darker/muted reds vs pure neon red)
            if(r<=205&&g>=20&&g<=110&&b<=95){
                return isRoof?ROOF_BRICK:BRICK;
            }
            if(g>=100&&b<80){
                return(r<225&&g<155)?ORANGE_TERRACOTTA:ORANGE_CONCRETE;
            }
            if(g<80&&b<80)return RED_CONCRETE;
            return WHITE_TERRACOTTA;}
        if(g==mx){
            if(r>150)return YELLOW_CONCRETE;
            return LIME_CONCRETE;}
        if(r>100&&g>100)return CYAN_CONCRETE;
        return LIGHT_GRAY_CONCRETE;}

    public static BlockState colourToTerracotta(
            String colour){
        if(colour==null||colour.isEmpty())
            return BROWN_TERRACOTTA;
        int[] rgb=parseColour(colour);
        if(rgb==null)return BROWN_TERRACOTTA;
        int r=rgb[0],g=rgb[1],b=rgb[2];
        double l=(r+g+b)/3.0;
        int mx=Math.max(r,Math.max(g,b));
        int df=mx-Math.min(r,Math.min(g,b));
        if(df<30){
            if(l>180)return WHITE_TERRACOTTA;
            if(l>120)return LIGHT_GRAY_TERRACOTTA;
            return BROWN_TERRACOTTA;}
        if(r>=175&&g>=155&&b<110&&Math.abs(r-g)<=55)
            return YELLOW_TERRACOTTA;
        if(r==mx){
            if(r<=185&&g>=30&&g<=135&&b<g&&(g-b)>=12)
                return BROWN_TERRACOTTA;
            if(g>100)return ORANGE_TERRACOTTA;
            return RED_TERRACOTTA;}
        if(g==mx&&r>150)return YELLOW_TERRACOTTA;
        return CYAN_TERRACOTTA;}

    private static int[] parseColour(String s){
        if(s==null)return null;
        s=s.trim().toLowerCase(java.util.Locale.ROOT);
        int semi=s.indexOf(';');
        if(semi>0)s=s.substring(0,semi).trim();
        s=s.replace("_","").replace("-","").replace(" ","");
        return switch(s){
            case "white","snow","ghostwhite"->new int[]{255,255,255};
            case "offwhite","ivory","floralwhite","seashell","oldlace","linen","cornsilk"->new int[]{242,235,218};
            case "cream","bisque","wheat","moccasin","navajowhite","peachpuff"->new int[]{236,216,188};
            case "beige"->new int[]{245,245,220};
            case "sand","sandstone"->new int[]{226,198,169};
            case "tan","khaki","darkkhaki"->new int[]{210,180,140};
            case "lightbrown","peru","burlywood"->new int[]{181,137,90};
            case "brown","saddlebrown","chocolate","sienna","umber","coffee"->new int[]{139,69,19};
            case "darkbrown"->new int[]{92,51,23};
            case "black"->new int[]{0,0,0};
            case "darkgray","darkgrey","charcoal","slate","darkslategray","darkslategrey","anthracite"->new int[]{78,82,86};
            case "dimgray","dimgrey"->new int[]{105,105,105};
            case "gray","grey"->new int[]{128,128,128};
            case "silver","lightgray","lightgrey","gainsboro","ash"->new int[]{196,198,200};
            case "red"->new int[]{255,0,0};
            case "brick"->new int[]{178,90,62};
            case "firebrick","darkred","maroon","burgundy","crimson"->new int[]{156,38,34};
            case "terracotta","rust","salmon","coral"->new int[]{192,96,68};
            case "orange","darkorange"->new int[]{255,155,0};
            case "ochre","mustard","amber","goldenrod"->new int[]{208,160,48};
            case "gold"->new int[]{238,201,0};
            case "yellow","lightyellow"->new int[]{255,245,50};
            case "copper","verdigris","patina"->new int[]{140,182,158};
            case "bronze","brass"->new int[]{145,112,64};
            case "green","darkgreen","forestgreen","olive","darkolivegreen"->new int[]{48,112,48};
            case "lightgreen","sage","mint","lime"->new int[]{145,195,135};
            case "teal","turquoise","aqua","cyan"->new int[]{48,142,148};
            case "blue","darkblue","navy","midnightblue"->new int[]{36,72,155};
            case "lightblue","skyblue","steelblue","cornflowerblue"->new int[]{125,168,210};
            case "pink","rose","lightpink","mistyrose"->new int[]{225,178,175};
            case "purple","violet","plum","lavender","magenta"->new int[]{135,95,150};
            default->parseHexOrRgb(s);
        };}

    private static int[] parseHexOrRgb(String s){
        try{
            if(s.startsWith("#")){
                String h=s.substring(1);
                if(h.length()==3)
                    h=""+h.charAt(0)+h.charAt(0)
                    +h.charAt(1)+h.charAt(1)
                    +h.charAt(2)+h.charAt(2);
                if(h.length()==6){
                    int v=Integer.parseInt(h,16);
                    return new int[]{
                        (v>>16)&0xFF,
                        (v>>8)&0xFF,
                        v&0xFF};}}
            if(s.startsWith("rgb(")){
                String[] p=s.substring(4,
                    s.length()-1).split(",");
                return new int[]{
                    Integer.parseInt(p[0].trim()),
                    Integer.parseInt(p[1].trim()),
                    Integer.parseInt(p[2].trim())};}}
        catch(Exception ignored){}
        return null;}

    // ================================================================
    // BUILDING PLACEMENT
    // ================================================================

    private boolean placeBuilding(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges){
        if(OsmLayerRules.explicitlyNoAboveGroundLevels(s.rawTags)
                && !"roof".equalsIgnoreCase(s.subType))return false;
        if(!s.containsPoint(lat,lon))return false;
        int bh=hashOsmId(s.osmId);
        BuildingStyle style=applyTagMappingOverrides(
            (s.colour!=null&&!s.colour.isEmpty())
            ?colourStyle(s,bh)
            :determineBuildingStyle(s,bh), s);
        if(s.underground)return false;
        int[] planY=getOrComputeBuildingPlanY(s,roads,bh,surfaceY);
        int flatGroundY=planY[0];
        int layerOffset=elevatedBuildingOffset(s,bridges);
        int doorEdge=planY[1];
        int baseY=flatGroundY+layerOffset;
        int wallHeight=resolveWallHeight(s);
        if(placeBridgeBody(chunk,pos,bx,bz,surfaceY,flatGroundY,wallHeight,s,lat,lon,style))
            return false;
        int levels=Math.max(1,
            Math.min(estimateLevels(s),
                wallHeight/FLOOR_HEIGHT));
        int maxY=chunk.getMaxBuildHeight()-2;
        int minBuild=chunk.getMinBuildHeight();

        // building=roof (361511089): a canopy — petrol station,
        // walkway or parking cover. Solid walls would make it a
        // sealed box; render a flat deck on corner posts instead.
        if("roof".equalsIgnoreCase(s.subType)){
            placeCanopy(chunk,pos,bx,bz,flatGroundY,
                s,lat,lon,style,maxY);
            return true;}

        if(layerOffset>0){
            double edgeD=edgeDistMeters(lat,lon,s);
            double cornerD=cornerDistMeters(lat,lon,s);
            // the ground itself stays: only what stands on it makes room
            for(int y=surfaceY+1;y<baseY;y++){
                if(y>maxY)break;
                pos.set(bx,y,bz);
                if(isRoadBlock(
                        chunk.getBlockState(pos)))
                    continue;
                setOwned(chunk, pos,
                    edgeD<WALL_THICKNESS_M
                    ?(cornerD<CORNER_PILLAR_M
                        ?style.cornerPillar():AIR)
                    :AIR,false);}}
        // Solid foundation plinth from downhill terrain up to baseY - 1
        // so hilly buildings have 100% flat floors AND zero floating walls.
        int foundStart=Math.max(minBuild,
            Math.min(surfaceY-1,baseY-1));
        for(int fy=foundStart;fy<=baseY-1&&fy<=maxY;fy++){
            if(layerOffset>0&&fy<baseY-1)continue;
            pos.set(bx,fy,bz);
            setOwned(chunk, pos,
                style.foundation(),false);}

        double edgeDist=edgeDistMeters(lat,lon,s);
        double cornerDist=cornerDistMeters(lat,lon,s);
        boolean isCorner=cornerDist<CORNER_PILLAR_M
            &&edgeDist<WALL_THICKNESS_M;
        boolean isWall=!isCorner
            &&edgeDist<WALL_THICKNESS_M;
        boolean isInterior=
            edgeDist>=WALL_THICKNESS_M;
        int blockHash=
            TerraDensityFunctions.blockHash(bx,bz);
        int stairEdge=findLongestEdge(s);

        placeWallColumn(chunk,pos,bx,bz,baseY,
            wallHeight,maxY,s,lat,lon,style,
            isCorner,isWall,isInterior,blockHash,
            doorEdge,stairEdge,levels);
        // A low building is a plinth, not a room: fill it solid again after the room pass.
        if(PODIUM_FILL_ON&&layerOffset==0&&isLowPodiumPart(wallHeight,wallHeight,0,s)
                &&!isWaterBlock(chunk.getBlockState(pos.set(bx,surfaceY+1,bz))))
            for(int y=baseY;y<baseY+wallHeight&&y<=maxY;y++){
                pos.set(bx,y,bz);
                if(chunk.getBlockState(pos).isAir())
                    setOwned(chunk,pos,style.wall(),false);}
        // Clear overhanging natural foliage/logs BEFORE placing the roof so
        // pitched roofs are never covered by trees AND taller sibling building:parts
        // are never sliced to AIR!
        int roofClearTop=wallHeight
            +Math.max(5,s.roofHeightBlocks()+3);
        for(int y=wallHeight;y<=roofClearTop;y++){
            if(baseY+y>maxY)break;
            pos.set(bx,baseY+y,bz);
            if(isNaturalCanopyOrPlantBlock(chunk.getBlockState(pos)))
                setOwned(chunk, pos,AIR,false);}
        if(isInterior||isWall||isCorner)
            placeRoof(chunk,pos,bx,bz,baseY,
                wallHeight,maxY,s,lat,lon,style);
        return true;}

    private static boolean isNaturalCanopyOrPlantBlock(BlockState st){
        if(st==null||st.isAir())return false;
        return st.is(Blocks.OAK_LEAVES)
            ||st.is(Blocks.SPRUCE_LEAVES)
            ||st.is(Blocks.BIRCH_LEAVES)
            ||st.is(Blocks.JUNGLE_LEAVES)
            ||st.is(Blocks.ACACIA_LEAVES)
            ||st.is(Blocks.DARK_OAK_LEAVES)
            ||st.is(Blocks.MANGROVE_LEAVES)
            ||st.is(Blocks.CHERRY_LEAVES)
            ||st.is(Blocks.AZALEA_LEAVES)
            ||st.is(Blocks.FLOWERING_AZALEA_LEAVES)
            ||st.is(Blocks.OAK_LOG)
            ||st.is(Blocks.SPRUCE_LOG)
            ||st.is(Blocks.BIRCH_LOG)
            ||st.is(Blocks.JUNGLE_LOG)
            ||st.is(Blocks.ACACIA_LOG)
            ||st.is(Blocks.DARK_OAK_LOG)
            ||st.is(Blocks.MANGROVE_LOG)
            ||st.is(Blocks.VINE)
            ||st.is(Blocks.SNOW)
            ||st.is(Blocks.GRASS)
            ||st.is(Blocks.TALL_GRASS)
            ||st.is(Blocks.FERN)
            ||st.is(Blocks.LARGE_FERN);}

    // Flat covered deck for building=roof canopies: slab roof at
    // the tagged height (default one storey), corner posts only,
    // interior kept open so what it shelters stays visible.
    private void placeCanopy(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            BuildingStyle style,int maxY){
        int h=s.resolvedHeightBlocks();
        if(h<=0)h=FLOOR_HEIGHT+1;   // typical canopy ~4-5m
        int roofY=surfaceY+h;
        if(roofY>maxY)return;
        double edgeD=edgeDistMeters(lat,lon,s);
        double cornerD=cornerDistMeters(lat,lon,s);
        // deck
        pos.set(bx,roofY,bz);
        setOwned(chunk, pos,style.roof(),false);
        // support posts at corners only
        if(cornerD<CORNER_PILLAR_M
                &&edgeD<WALL_THICKNESS_M)
            for(int y=surfaceY;y<roofY;y++){
                pos.set(bx,y,bz);
                if(chunk.getBlockState(pos).isAir())
                    setOwned(chunk, pos,
                        style.cornerPillar(),false);}
        // clear overhanging foliage above the deck
        for(int y=roofY+1;y<=roofY+3&&y<=maxY;y++){
            pos.set(bx,y,bz);
            if(isNaturalCanopyOrPlantBlock(chunk.getBlockState(pos)))
                setOwned(chunk, pos,AIR,false);}}

    /** Towers, chimneys and water towers that stand on their own rather than being a building part. */
    private static boolean isStandaloneTower(OsmStructureIndex.OsmStructure s){
        if(s==null||s.rawTags==null)return false;
        String manMade=s.rawTags.get("man_made");
        String building=s.rawTags.get("building");
        String towerType=s.rawTags.get("tower:type");
        boolean tower = "tower".equalsIgnoreCase(manMade)
            || "chimney".equalsIgnoreCase(manMade)
            || "water_tower".equalsIgnoreCase(manMade)
            || "tower".equalsIgnoreCase(building)
            || "minaret".equalsIgnoreCase(building)
            || towerType!=null;
        if(!tower)return false;
        // a genuine building part keeps its min_height; the ground part is what holds it up
        return !"yes".equalsIgnoreCase(s.rawTags.get("building:part"))
            && !"roof".equalsIgnoreCase(s.subType);}

    /** True when the map itself says how deep the way runs: layer, level or location=underground. */
    private static boolean hasOwnVerticalContext(OsmStructureIndex.OsmStructure s){
        if(s==null)return false;
        if(s.layer!=0)return true;
        if(s.levelTag!=null&&!s.levelTag.isBlank())return true;
        if(s.rawTags!=null){
            String loc=s.rawTags.get("location");
            if(loc!=null&&"underground".equalsIgnoreCase(loc.trim()))return true;}
        return false;}

    /** A building part that is a tower: its shaft belongs to it when no other part models one. */
    private static boolean isTowerPart(OsmStructureIndex.OsmStructure s){
        if(s==null||s.rawTags==null)return false;
        String manMade=s.rawTags.get("man_made");
        String towerType=s.rawTags.get("tower:type");
        return "tower".equalsIgnoreCase(manMade)
            || "chimney".equalsIgnoreCase(manMade)
            || "water_tower".equalsIgnoreCase(manMade)
            || (towerType!=null&&!towerType.isBlank());}

    /** A low, unshaped building part (a plinth/podium), never a room. */
    private static boolean isLowPodiumPart(int partHeight,int wallHeight,
            int minHeightBlocks,OsmStructureIndex.OsmStructure s){
        if(s==null||minHeightBlocks>0)return false;
        if(partHeight<=0||partHeight>6)return false;
        if(wallHeight<=0||wallHeight>6)return false;
        String shape=s.roofShape;
        return shape==null||shape.isBlank()||"flat".equalsIgnoreCase(shape);}

    private boolean placeBuildingPart(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges,
            boolean hasGroundPartOrHull){
        if(OsmLayerRules.explicitlyNoAboveGroundLevels(s.rawTags)
                && !"roof".equalsIgnoreCase(s.subType))return false;
        if(!s.containsPoint(lat,lon))return false;
        int bh=hashOsmId(s.osmId);
        BuildingStyle style=applyTagMappingOverrides(
            (s.colour!=null&&!s.colour.isEmpty())
            ?colourStyle(s,bh)
            :determineBuildingStyle(s,bh), s);
        if(s.underground)return false;
        int[] planY=getOrComputeBuildingPlanY(s,roads,bh,surfaceY);
        int flatGroundY=planY[0];
        int layerOffset=elevatedBuildingOffset(s,bridges);
        int doorEdge=planY[1];
        int minHeightBlocks=s.minHeightBlocks();
        // A standalone tower starts on the ground: min_height only says where a *part of a
        // building* sits, and honouring it on the tower itself lifted whole minarets into the
        // sky (Charminar, ways 915319745-758, the four floating squares in the screenshot).
        if(minHeightBlocks>0&&isStandaloneTower(s))minHeightBlocks=0;
        int baseY=flatGroundY+layerOffset
            +minHeightBlocks;
        int wallHeight=resolveWallHeight(s);
        if(placeBridgeBody(chunk,pos,bx,bz,surfaceY,flatGroundY,wallHeight,s,lat,lon,style))
            return false;
        // Pure S3DB dome/roof parts (where eaves == min_height and roof:height > 0,
        // e.g. Berliner Dom dome way/24044997: height=75, min_height=50, roof:height=25)
        // must have partHeight=0 so the dome starts right at min_height without an extra 4m drum!
        int partHeight=(s.roofHeightBlocks()>0&&wallHeight<=minHeightBlocks)
            ?0
            :Math.max(FLOOR_HEIGHT,wallHeight-minHeightBlocks);
        int levels=Math.max(1,
            Math.min(estimateLevels(s),
                Math.max(1,partHeight/FLOOR_HEIGHT)));
        int maxY=chunk.getMaxBuildHeight()-2;
        int minBuild=chunk.getMinBuildHeight();

        // Ground-based building:parts need the same hillside foundation plinth as fullBuildings
        // so sloped hills never leave floating building:part walls!
        if(minHeightBlocks==0&&layerOffset==0){
            int foundStart=Math.max(minBuild,
                Math.min(surfaceY-1,baseY-1));
            for(int fy=foundStart;fy<=baseY-1&&fy<=maxY;fy++){
                pos.set(bx,fy,bz);
                setOwned(chunk,pos,style.foundation(),false);}}

        double edgeDist=edgeDistMeters(lat,lon,s);
        double cornerDist=cornerDistMeters(lat,lon,s);
        boolean isCorner=cornerDist<CORNER_PILLAR_M
            &&edgeDist<WALL_THICKNESS_M;
        boolean isWall=!isCorner
            &&edgeDist<WALL_THICKNESS_M;
        boolean isInterior=
            edgeDist>=WALL_THICKNESS_M;
        int blockHash=
            TerraDensityFunctions.blockHash(bx,bz);
        int stairEdge=findLongestEdge(s);

        // Preserve S3DB arches, colonnades, cantilevers, and lower podium lobbies:
        // only drop corner support columns beneath an elevated min_height>0 part if
        // NO ground-level building/part covers this column, and never over roads!
        pos.set(bx,surfaceY+1,bz);
        boolean inWater=isWaterBlock(chunk.getBlockState(pos));
        if(minHeightBlocks>0&&!hasGroundPartOrHull&&isCorner&&!inWater)
            for(int y=Math.min(surfaceY,flatGroundY)+layerOffset;
                    y<baseY;y++){
                if(y>maxY)break;
                pos.set(bx,y,bz);
                BlockState cur=chunk.getBlockState(pos);
                if(cur.isAir()&&!isRoadBlock(cur))
                    setOwned(chunk,pos,style.cornerPillar(),false);}

        // A tower part (Frauenkirche bell tower way/222512591: building:part, man_made=tower,
        // min_height=60, height=98) whose shaft is described by no other part hangs 60 m up in
        // the air. Nothing else in the map holds it, so build the missing shaft: solid from the
        // ground to the part's base over the part's own footprint.
        if(minHeightBlocks>0&&!inWater&&isTowerPart(s)&&layerOffset==0){
            int fromY=Math.max(minBuild,
                Math.min(surfaceY,flatGroundY)+layerOffset);
            for(int y=fromY;y<baseY;y++){
                if(y>maxY)break;
                pos.set(bx,y,bz);
                BlockState cur=chunk.getBlockState(pos);
                if(cur.isAir()||isRoadBlock(cur))
                    setOwned(chunk,pos,style.wall(),false);}}

        // Anything elevated must stand on something. A min_height>0 part whose supporting
        // structure is not modelled at that height (Taj Mahal: the finial parts sit at 36 m
        // above a dome we build lower, minarets beside it) used to hang in the air, which is
        // what those floating blocks in the sky were. Drop a support column from the part's
        // base down to the first solid block, capped so a map error cannot fill the world.
        if(minHeightBlocks>0&&(isWall||isCorner)&&!inWater){
            pos.set(bx,baseY-1,bz);
            if(chunk.getBlockState(pos).isAir()){
                int floorY=Math.max(minBuild,baseY-1-MAX_PART_SUPPORT_DROP);
                int y=baseY-1;
                while(y>=floorY){
                    pos.set(bx,y,bz);
                    BlockState cur=chunk.getBlockState(pos);
                    if(!cur.isAir()&&!isRoadBlock(cur))break;
                    y--;}
                for(int fy=y+1;fy<=baseY-1;fy++){
                    pos.set(bx,fy,bz);
                    setOwned(chunk,pos,
                        isCorner?style.cornerPillar():style.wall(),false);}}}

        if(partHeight>0){
            placeWallColumn(chunk,pos,bx,bz,baseY,
                partHeight,maxY,s,lat,lon,style,
                isCorner,isWall,isInterior,blockHash,
                doorEdge,stairEdge,levels);
        }
        // A low building part is a podium, not a room. Charminar's own way/695684926 is
        // building:part, height=5, marble, name=floor and 104 m across; hollowed out it put a
        // marble roof plane over the whole site on a lonely ring of pillars - the "white slabs"
        // and the stray pillars of the report. Fill it solid again once the room pass has run.
        if(PODIUM_FILL_ON&&partHeight>0&&!inWater
                &&isLowPodiumPart(partHeight,wallHeight,minHeightBlocks,s)){
            for(int y=baseY;y<baseY+partHeight&&y<=maxY;y++){
                pos.set(bx,y,bz);
                if(chunk.getBlockState(pos).isAir())
                    setOwned(chunk,pos,style.wall(),false);}}
        int roofClearTop=partHeight
            +Math.max(4,s.roofHeightBlocks()+2);
        for(int y=partHeight;y<=roofClearTop;y++){
            if(baseY+y>maxY)break;
            pos.set(bx,baseY+y,bz);
            if(isNaturalCanopyOrPlantBlock(chunk.getBlockState(pos)))
                setOwned(chunk, pos,AIR,false);}
        if(isInterior||isWall||isCorner)
            placeRoof(chunk,pos,bx,bz,baseY,
                partHeight,maxY,s,lat,lon,style);
        return true;}
    // ================================================================
    // WALL COLUMN & STAIRS
    // ================================================================

    private boolean isTrainShedBuilding(
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> railways) {
        if (!isTransportationBuilding(s)) return false;
        if (s.subType != null) {
            String sub = s.subType.toLowerCase();
            if ("train_station".equals(sub) || "railway_station".equals(sub)) {
                return true;
            }
        }
        if (railways != null) {
            for (OsmStructureIndex.OsmStructure r : railways) {
                if (r.tunnel || r.underground) continue;
                if (r.maxLat >= s.minLat && r.minLat <= s.maxLat
                        && r.maxLon >= s.minLon && r.minLon <= s.maxLon) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isNearSurfaceRailway(
            double lat, double lon,
            List<OsmStructureIndex.OsmStructure> railways,
            double maxDistM) {
        if (railways == null || railways.isEmpty()) return false;
        for (OsmStructureIndex.OsmStructure r : railways) {
            if (r.tunnel || r.underground || r.indoorUpperLevel) continue;
            if (r.distanceToLine(lat, lon) <= maxDistM) return true;
        }
        return false;
    }

    /**
     * Returns {@code 0} (not a door), {@code 1} (single door, left hinge),
     * {@code 2} (double-door left leaf, left hinge), or {@code 3} (double-door right leaf, right hinge).
     */
    /** Per-building: does any entrance=* node sit on this building's own outline? Cached, because
     *  the door test runs for every wall block of every chunk the building touches. */
    private final java.util.Map<Long,Boolean> wallEntranceCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    private boolean hasWallEntrance(OsmStructureIndex.OsmStructure s){
        Boolean cached=wallEntranceCache.get(s.osmId);
        if(cached!=null)return cached;
        boolean onWall=false;
        if(s.entranceNodes!=null){
            for(OsmStructureIndex.OsmNode e:s.entranceNodes){
                if(edgeDistMeters(e.lat,e.lon,s)<=1.5){onWall=true;break;}}}
        if(wallEntranceCache.size()>8192)wallEntranceCache.clear();
        wallEntranceCache.put(s.osmId,onWall);
        return onWall;
    }

    /**
     * Door kind for this building: 0 = no exterior door, 1 = normal door, 3 = roller opening.
     * OSM says what a door is ({@code entrance=main|shop|service|emergency|exit|stair|lift|no})
     * and what the building is; using only the geometry put a front door on a warehouse and a
     * door on footprints that are explicitly marked as having no entrance.
     */
    /**
     * Where on its own outline a building's front door goes, as a lat/lon point. The door used to be
     * gated on an EDGE INDEX (`closestEdge != doorEdge`), and on real data the index chosen by
     * findDoorEdge is frequently an edge that carries no wall blocks at all - measured on one Munich
     * square, 82 of 120 doorless buildings failed exactly there (doorEdge=0 against wall blocks on
     * edges 13, 9 and 18). An index is the wrong handle: a point on the outline is what the door is
     * actually at, and the nearest wall block to that point is always a wall block.
     */
    private final java.util.Map<Long,double[]> doorAnchorCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    /** Anchor edge index (into s.nodes) alongside the anchor point, same cache key. */
    private final java.util.Map<Long,Integer> doorAnchorEdgeCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** The outline point a building's door belongs at: nearest public way, else the longest edge. */
    private double[] doorAnchorFor(OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> roads){
        double[] cached=doorAnchorCache.get(s.osmId);
        if(cached!=null)return cached;
        if(s.nodes==null||s.nodes.length<3)return null;
        int bestEdge=-1;
        double bestDist=Double.MAX_VALUE;
        if(roads!=null)for(int i=0;i<s.nodes.length;i++){
            int j=(i+1)%s.nodes.length;
            double midLat=(s.nodes[i].lat+s.nodes[j].lat)*0.5;
            double midLon=(s.nodes[i].lon+s.nodes[j].lon)*0.5;
            for(OsmStructureIndex.OsmStructure road:roads){
                if(road.tunnel||road.underground)continue;
                double d=road.distanceToLine(midLat,midLon);
                if(d<bestDist){bestDist=d;bestEdge=i;}}}
        if(bestEdge<0||bestDist>=50.0)bestEdge=findLongestEdge(s);
        if(bestEdge<0||bestEdge>=s.nodes.length)return null;
        doorAnchorEdgeCache.put(s.osmId,bestEdge);
        int j=(bestEdge+1)%s.nodes.length;
        double[] anchor={(s.nodes[bestEdge].lat+s.nodes[j].lat)*0.5,
                         (s.nodes[bestEdge].lon+s.nodes[j].lon)*0.5};
        if(doorAnchorCache.size()>8192)doorAnchorCache.clear();
        doorAnchorCache.put(s.osmId,anchor);
        return anchor;
    }

    /**
     * Is this wall edge the one the door belongs on? The anchor edge is picked geometrically, by
     * finding the outline edge nearest a public way, so comparing against it is safe: the old gate
     * compared a cached {@code doorEdge} index from a different code path, and on real data that
     * index routinely named an edge the wall raster never touched. One edge either side is allowed
     * because the corner block of a run is as good a door site as the run itself.
     */
    private boolean isOnDoorEdge(OsmStructureIndex.OsmStructure s,int edgeIdx,
            List<OsmStructureIndex.OsmStructure> roads){
        doorAnchorFor(s,roads);
        Integer best=doorAnchorEdgeCache.get(s.osmId);
        if(best==null||s.nodes==null||s.nodes.length<3)return true;
        int n=s.nodes.length;
        int b=Math.floorMod(best,n);
        int e=Math.floorMod(edgeIdx,n);
        return e==b||Math.floorMod(e-b,n)<=1||Math.floorMod(b-e,n)<=1;
    }

    private int minXDbg, minZDbg, maxXDbg, maxZDbg;
    private final java.util.Map<Long,OsmInteriors.Plan> interiorPlanCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<Integer,Integer> INTERIOR_FAMILIES =
        new java.util.concurrent.ConcurrentHashMap<>();
    /** Furniture blocks actually written, by kind: what the save should contain. */
    private static final java.util.Map<Integer,Integer> INTERIOR_KINDS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final boolean INTERIOR_STATS_ON = Boolean.getBoolean("terra.interior.stats");
    private static final boolean DATE_STATS_ON = Boolean.getBoolean("terra.time.stats");
    private static final boolean INTERIOR_DEBUG = Boolean.getBoolean("terra.interior.debug");
    private static final boolean INTERIOR_OFF = Boolean.getBoolean("terra.interior.off");
    private static final boolean INTERIOR_FOOTPRINTS = Boolean.getBoolean("terra.interior.footprints");
    /** Ground block height each furnished building was placed at, for the footprint dump. */
    private static final java.util.Map<Long,Integer> INTERIOR_BASE =
        new java.util.concurrent.ConcurrentHashMap<>();
    /** Print where the conductor is pulled sideways onto an off-polyline tower (diagnostic). */
    private static final boolean WIRE_DEBUG = Boolean.getBoolean("terra.wire.debug");
    private static final java.util.concurrent.atomic.AtomicInteger
        WIRE_DEBUG_N = new java.util.concurrent.atomic.AtomicInteger();
    /** A/B switch for the bay-window change: true lays bays out in the bounding box again. */
    private static final boolean YARD_BBOX_BAYS = Boolean.getBoolean("terra.yard.bboxbays");
    private static final AtomicInteger INTERIOR_DEBUG_N = new AtomicInteger();
    static {
        if (DATE_STATS_ON) Runtime.getRuntime().addShutdownHook(new Thread(() ->
            System.err.println("INTERIOR " + net.buildtheearth.terraplusplus.generator.historical
                .DateProvenance.report())));
        if (INTERIOR_STATS_ON) Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            int total = 0;
            for (var e : INTERIOR_FAMILIES.entrySet()) total += e.getValue();
            System.err.println("INTERIOR buildings furnished=" + total + " by family:");
            INTERIOR_FAMILIES.entrySet().stream()
                .sorted((a,b) -> b.getValue() - a.getValue())
                .forEach(e -> System.err.println("INTERIOR   "
                    + OsmInteriors.FAMILY_NAME[Math.min(e.getKey(), OsmInteriors.FAMILY_NAME.length-1)]
                    + ": " + e.getValue()));
            System.err.println("INTERIOR " + OsmInteriors.connectReport());
            if (INTERIOR_FOOTPRINTS)
                INTERIOR_BASE.entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                    .forEach(e -> System.err.println("IBASE " + e.getKey() + " " + e.getValue()));
            INTERIOR_KINDS.entrySet().stream()
                .sorted((a,b) -> b.getValue() - a.getValue())
                .forEach(e -> System.err.println("INTERIOR   kind " + e.getKey()
                    + ": " + e.getValue() + " blocks"));
        }));
    }

    /** The inferred interior plan for one building, built once and shared by every column. */
    private OsmInteriors.Plan interiorPlanFor(OsmStructureIndex.OsmStructure s, int levels) {
        OsmInteriors.Plan cached = interiorPlanCache.get(s.osmId);
        if (cached != null) return cached;
        OsmInteriors.Plan plan = OsmInteriors.Plan.EMPTY;
        // A/B switch: -Dterra.interior.off=true leaves every interior a hollow shell, so the
        // furniture can be measured as a real difference against the same site.
        int family = INTERIOR_OFF ? OsmInteriors.F_NONE : OsmInteriors.familyOf(s.rawTags, s.subType);
        if (tdf != null && s.nodes != null && s.nodes.length >= 3) {
            double[] a = tdf.fromGeo(s.minLat, s.minLon);
            double[] b = tdf.fromGeo(s.maxLat, s.maxLon);
            if (a != null && b != null && Double.isFinite(a[0]) && Double.isFinite(b[0])) {
                int minX = (int) Math.floor(Math.min(a[0], b[0]));
                int maxX = (int) Math.ceil(Math.max(a[0], b[0]));
                int minZ = (int) Math.floor(Math.min(a[1], b[1]));
                int maxZ = (int) Math.ceil(Math.max(a[1], b[1]));
                int doorX = Integer.MIN_VALUE, doorZ = Integer.MIN_VALUE;
                double[] anchor = doorAnchorFor(s, activeChunkWays.get());
                if (anchor != null) {
                    double[] dp = tdf.fromGeo(anchor[0], anchor[1]);
                    if (dp != null && Double.isFinite(dp[0])) {
                        doorX = (int) Math.floor(dp[0]);
                        doorZ = (int) Math.floor(dp[1]);
                    }
                }
                // the outline itself, in block coordinates: the plan is clipped to it so an
                // L- or T-shaped building does not describe furniture in a corner that is outside
                // the walls
                double[] ringX = null, ringZ = null;
                if (s.nodes.length >= 3 && (s.innerRings == null || s.innerRings.length == 0)) {
                    ringX = new double[s.nodes.length];
                    ringZ = new double[s.nodes.length];
                    boolean okRing = true;
                    for (int i = 0; i < s.nodes.length; i++) {
                        double[] q = tdf.fromGeo(s.nodes[i].lat, s.nodes[i].lon);
                        if (q == null || !Double.isFinite(q[0]) || !Double.isFinite(q[1])) { okRing = false; break; }
                        ringX[i] = q[0]; ringZ[i] = q[1];
                    }
                    if (!okRing) { ringX = null; ringZ = null; }
                }
                plan = OsmInteriors.build(family, minX, minZ, maxX, maxZ, levels, doorX, doorZ, ringX, ringZ);
                minXDbg = minX; minZDbg = minZ; maxXDbg = maxX; maxZDbg = maxZ;
            }
        }
        if (INTERIOR_DEBUG && plan.rects.length > 0 && INTERIOR_DEBUG_N.getAndIncrement() < 2) {
            System.err.println("IPLAN " + s.osmId + " family=" + plan.family
                + " rects=" + (plan.rects.length / 6) + " bbox=" + minXDbg + "," + minZDbg
                + ".." + maxXDbg + "," + maxZDbg);
            for (int i = 0; i < Math.min(plan.rects.length, 60); i += 6)
                System.err.println("IPLAN   x" + plan.rects[i] + "-" + plan.rects[i + 2]
                    + " z" + plan.rects[i + 1] + "-" + plan.rects[i + 3]
                    + " f" + plan.rects[i + 4] + " kind" + plan.rects[i + 5]);
        }
        if (plan.rects.length > 0) INTERIOR_FAMILIES.merge(plan.family, 1, Integer::sum);
        // -Dterra.interior.footprints=true dumps the footprint of every furnished building so the
        // saved world can be measured per building instead of per cluster of touching floors.
        if (INTERIOR_FOOTPRINTS && plan.rects.length > 0) {
            System.err.println("IFOOT " + s.osmId + " " + minXDbg + " " + minZDbg + " "
                + maxXDbg + " " + maxZDbg + " " + plan.family + " " + Math.max(1, levels));
        }
        if (interiorPlanCache.size() > 4096) interiorPlanCache.clear();
        interiorPlanCache.put(s.osmId, plan);
        return plan;
    }

    /**
     * Why did this wall block get no door? The old accounting classified against the retired
     * edge-index gate, so it blamed "no wall block on the door edge" for 13 buildings whose walls
     * sit 0.3-1.2 m from their anchor - i.e. it hid the real cause. This mirrors the actual chain.
     * 0 = a door was placed, 1 = minHeight/layer, 2 = entrance=no, 3 = anchor never matched,
     * 4 = outside the door band, 5 = band reached but ground/node veto.
     */
    private int doorRejectReason(double lat,double lon,OsmStructureIndex.OsmStructure s,
            int closestEdge,int doorMode,double edgeLen){
        if (s.minHeightBlocks()>0 || s.layer>0) return 1;
        if (doorKindFor(s)==0) return 2;
        List<OsmStructureIndex.OsmStructure> roads=activeChunkWays.get();
        boolean nearAnchor=distanceToDoorAnchor(lat,lon,s,roads)<=1.6;
        if (!nearAnchor && !isOnDoorEdge(s,closestEdge,roads)) return 3;
        if (!nearAnchor && Math.abs(edgeParameter(lat,lon,s,closestEdge)-0.5)
                > DOOR_BAND_M/Math.max(DOOR_BAND_M,edgeLen)) return 4;
        return doorMode!=0 ? 0 : 5;
    }

    /** Metres from a geo point to the building's door anchor. */
    private double distanceToDoorAnchor(double lat,double lon,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> roads){
        double[] a=doorAnchorFor(s,roads);
        if(a==null)return 0.0;
        double dLat=(lat-a[0])*111320.0;
        double dLon=(lon-a[1])*111320.0*Math.cos(Math.toRadians(lat));
        return Math.hypot(dLat,dLon);
    }

    /** How far either side of the edge midpoint a door may sit, in metres. The old 2.5 m band left
     *  12 of 344 buildings in one Munich square with wall blocks on their door edge but no door. */
    private static final double DOOR_BAND_M = 4.0;

    private static final java.util.Map<Long,int[]> DOOR_STATS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final boolean DOOR_STATS_ON = Boolean.getBoolean("terra.door.stats");
    private static final java.util.Map<Long,java.util.Map<Integer,Integer>> DOOR_EDGES =
        new java.util.concurrent.ConcurrentHashMap<>();
    static {
        if (DOOR_STATS_ON) Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            int total=0, noDoor=0;
            java.util.Map<String,Integer> why=new java.util.LinkedHashMap<>();
            for (var e : DOOR_STATS.values()) {
                total++;
                if (e[0]!=0) continue;
                noDoor++;
                String w;
                if (e[1]>0 && e[1]==e[7]) w="vetoed: minHeight/layer on every block";
                else if (e[2]>=e[3]&&e[2]>=e[4]&&e[2]>=e[5]&&e[2]>0) w="vetoed: entrance=no";
                else if (e[3]>=e[4]&&e[3]>=e[5]&&e[3]>0) w="anchor never matched (nearest wall > 1.6 m)";
                else if (e[4]>=e[5]&&e[4]>0) w="wall blocks on the anchor edge but none in the door band";
                else if (e[5]>0) w="door band reached but no safe exterior ground / node veto";
                else w="other";
                why.merge(w,1,Integer::sum);
            }
            System.err.println("DOORSTAT buildings="+total+" without a door="+noDoor);
            for (var e : why.entrySet()) System.err.println("DOORSTAT   gate "+e.getKey()+": "+e.getValue());
            int shown=0;
            for (var e : DOOR_STATS.entrySet()) {
                if (e.getValue()[0]!=0 || shown>=20) continue;
                var hist=DOOR_EDGES.get(e.getKey());
                if (hist==null) continue;
                var top=hist.entrySet().stream()
                    .sorted((a,b)->b.getValue()-a.getValue()).limit(3).toList();
                System.err.println("DOORSTAT   nodoor "+e.getKey()
                    +" blocks="+e.getValue()[7]
                    +" reasons[minH="+e.getValue()[1]+" entranceNo="+e.getValue()[2]
                    +" anchor="+e.getValue()[3]+" band="+e.getValue()[4]
                    +" ground="+e.getValue()[5]+"]"
                    +" nearestWallToAnchorM="+(e.getValue()[9]/10.0));
                shown++;
            }
        }));
    }

    private static int doorKindFor(OsmStructureIndex.OsmStructure s){
        if(s.rawTags!=null){
            String entrance=s.rawTags.get("entrance");
            if("no".equalsIgnoreCase(entrance))return 0;
            String amenity=s.rawTags.get("amenity");
            if("fire_station".equals(amenity))return 3;
        }
        String sub=s.subType==null?"":s.subType.toLowerCase(java.util.Locale.ROOT);
        if("industrial".equals(sub)||"warehouse".equals(sub)||"hangar".equals(sub)
                ||"factory".equals(sub))return 3;
        return 1;
    }

    private int resolveDoorColumnMode(
            int bx, int bz,
            double lat, double lon,
            OsmStructureIndex.OsmStructure s,
            int closestEdge, int doorEdge,
            boolean nearCardinal, Direction doorFacing) {
        double edgeLen = edgeLengthMeters(s, closestEdge);
        Direction rightDir = doorFacing.getClockWise();
        int curAlong = bx * rightDir.getStepX() + bz * rightDir.getStepZ();

        if (s.entranceNodes != null && s.entranceNodes.length > 0) {
            double cos = Math.cos(Math.toRadians(lat));
            OsmStructureIndex.OsmNode bestNode = null;
            double bestD2 = 4.0; // <= 2.0m search window
            for (OsmStructureIndex.OsmNode e : s.entranceNodes) {
                double dLat = (lat - e.lat) * 111320.0;
                double dLon = (lon - e.lon) * 111320.0 * cos;
                double d2 = dLat * dLat + dLon * dLon;
                if (d2 <= bestD2) {
                    bestD2 = d2;
                    bestNode = e;
                }
            }
            if (bestNode == null) {
                // The building carries entrance=* nodes, but none of them sits on its own outline
                // (a node in a courtyard, a node 3 m off a wall, an entrance mapped in the middle
                // of a mall). Returning 0 here meant NO door at all on that building, because the
                // geometric fallback below was never reached: measured on Marienplatz, 204 of 312
                // buildings had no door. Only a building that really has a wall entrance may veto
                // this column, otherwise fall through and use the geometric door.
                if (hasWallEntrance(s)) return 0;
            } else {
            if (!nearCardinal) {
                return bestD2 <= 1.25 ? 1 : 0;
            }
            double ex = bx + 0.5, ez = bz + 0.5;
            if (tdf != null) {
                double[] pEnt = tdf.fromGeo(bestNode.lat, bestNode.lon);
                if (pEnt != null && Double.isFinite(pEnt[0]) && Double.isFinite(pEnt[1])) {
                    ex = pEnt[0];
                    ez = pEnt[1];
                }
            } else {
                ex = (bx + 0.5) - (lon - bestNode.lon) * 111320.0 * cos;
                ez = (bz + 0.5) + (lat - bestNode.lat) * 111320.0;
            }
            int targetAlong = (int) Math.floor(ex * rightDir.getStepX() + ez * rightDir.getStepZ());
            if (edgeLen >= 14.0) {
                if (curAlong == targetAlong) return 2;
                if (curAlong == targetAlong + 1) return 3;
                return 0;
            }
            return curAlong == targetAlong ? 1 : 0;
            }
        }

        // Geometric door: a wall block within 1.6 m of the building's door anchor IS the door. The
        // along-edge band only applies to blocks that got here by edge index, because the band is
        // measured from the CLOSEST EDGE's midpoint and the anchor can sit on a neighbouring edge -
        // that disagreement was costing 24 of 44 doorless buildings in one Munich square.
        // 1.6 m was tight enough to lose the door on a building whose anchor lands between wall
        // columns: on a coarsely mapped footprint the nearest wall block can be 2 m from the anchor
        // of a door that plainly exists on that wall. 2.6 m is still inside one wall run, so a door
        // cannot jump round a corner to the opposite facade - and it only ever matters for a block
        // that has already failed every other route to being a door.
        boolean nearAnchor =
            distanceToDoorAnchor(lat, lon, s, activeChunkWays.get()) <= 2.6;
        if (!nearAnchor) {
            if (!isOnDoorEdge(s, closestEdge, activeChunkWays.get())) return 0;
            // The band stays measured from the MIDPOINT of the edge. Measuring it from the entrance
            // node's own position along the edge was tried and MEASURED WORSE: 51 -> 52 doorless
            // buildings in the Munich box, with the "on the anchor edge but outside the band" bucket
            // going 26 -> 27. The band is not what is losing those doors.
            if (Math.abs(edgeParameter(lat, lon, s, closestEdge) - 0.5)
                    > DOOR_BAND_M / Math.max(DOOR_BAND_M, edgeLen)) return 0;
        }
        // A diagonal wall gets a ONE block door. A 2-3 block door is selected along a cardinal
        // axis (rightDir), so on a rotated edge the extra columns land off the wall run and then
        // fail the exterior-ground test - measured: widening the diagonal band to the same 4 m as
        // axis-aligned edges cost 11 buildings their door.
        if (!nearCardinal) return 1;
        int i = Math.floorMod(closestEdge, s.nodes.length);
        int j = (i + 1) % s.nodes.length;
        double mLat = 0.5 * (s.nodes[i].lat + s.nodes[j].lat);
        double mLon = 0.5 * (s.nodes[i].lon + s.nodes[j].lon);
        double mx = bx + 0.5, mz = bz + 0.5;
        if (tdf != null) {
            double[] pMid = tdf.fromGeo(mLat, mLon);
            if (pMid != null && Double.isFinite(pMid[0]) && Double.isFinite(pMid[1])) {
                mx = pMid[0];
                mz = pMid[1];
            }
        } else {
            double cos = Math.cos(Math.toRadians(lat));
            mx = (bx + 0.5) - (lon - mLon) * 111320.0 * cos;
            mz = (bz + 0.5) + (lat - mLat) * 111320.0;
        }
        int midAlong = (int) Math.floor(mx * rightDir.getStepX() + mz * rightDir.getStepZ());
        if (edgeLen >= 10.0) {
            if (curAlong == midAlong) return 2;
            if (curAlong == midAlong + 1) return 3;
            return 0;
        }
        return curAlong == midAlong ? 1 : 0;
    }

    private boolean hasSafeExteriorGroundOutsideDoorway(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx, int bz, int baseY,
            int doorMode, Direction doorFacing) {
        Direction outDir = doorFacing.getOpposite();
        Direction rightDir = doorFacing.getClockWise();
        int ox1 = bx + outDir.getStepX();
        int oz1 = bz + outDir.getStepZ();
        if (!hasExteriorSupportColumn(chunk, pos, ox1, oz1, baseY)) {
            return false;
        }
        if (doorMode == 2) {
            int ox2 = ox1 + rightDir.getStepX();
            int oz2 = oz1 + rightDir.getStepZ();
            return hasExteriorSupportColumn(chunk, pos, ox2, oz2, baseY);
        }
        if (doorMode == 3) {
            int ox0 = ox1 - rightDir.getStepX();
            int oz0 = oz1 - rightDir.getStepZ();
            return hasExteriorSupportColumn(chunk, pos, ox0, oz0, baseY);
        }
        return true;
    }

    private boolean hasExteriorSupportColumn(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int ox, int oz, int baseY) {
        int lx = ox - chunk.getPos().getMinBlockX();
        int lz = oz - chunk.getPos().getMinBlockZ();
        int minY = Math.max(chunk.getMinBuildHeight(), baseY - 4);
        int maxY = Math.min(chunk.getMaxBuildHeight() - 2, baseY + 2);
        if (lx >= 0 && lx < 16 && lz >= 0 && lz < 16) {
            for (int y = maxY; y >= minY; y--) {
                pos.set(ox, y, oz);
                BlockState bs = chunk.getBlockState(pos);
                if (!bs.isAir() && !isWaterBlock(bs) && !isNaturalCanopyOrPlantBlock(bs)) {
                    return true;
                }
            }
            return false;
        }
        if (tdf != null) {
            try {
                TerraDensityFunctions.TerrainColumn tc = tdf.classify(ox, oz);
                if (tc != null && tc.type == TerraDensityFunctions.TerrainType.LAND) {
                    return (baseY - tc.surfaceY) <= 4;
                }
            } catch (Exception ignored) {}
        }
        return true;
    }

    private void placeWallColumn(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int baseY,int wallHeight,
            int maxY,OsmStructureIndex.OsmStructure s,
            double lat,double lon,BuildingStyle style,
            boolean isCorner,boolean isWall,
            boolean isInterior,int blockHash,
            int doorEdge,int stairEdge,int levels){

        List<OsmStructureIndex.OsmStructure> chunkRails = activeChunkRailways.get();
        boolean trainShed = isTrainShedBuilding(s, chunkRails);
        boolean trackPortal = trainShed
            && isNearSurfaceRailway(lat, lon, chunkRails, isCorner ? 1.8 : 3.0);
        int portalTop = Math.min(Math.max(3, wallHeight - 2), 5);

        if((isCorner||isWall)&&trackPortal){
            for(int y=0;y<wallHeight&&baseY+y<=maxY;y++){
                pos.set(bx,baseY+y,bz);
                if(y==0){
                    setOwned(chunk,pos,style.floor(),false);
                }else if(y<=portalTop){
                    setOwned(chunk,pos,AIR,false);
                }else{
                    setOwned(chunk,pos,
                        isCorner?style.cornerPillar():style.wall(),false);}}
            return;
        }

        if(isCorner){
            for(int y=0;y<wallHeight
                    &&baseY+y<=maxY;y++){
                pos.set(bx,baseY+y,bz);
                setOwned(chunk, pos,
                    style.cornerPillar(),false);}
        }else if(isWall){
            int closestEdge=
                findClosestEdge(lat,lon,s);
            double edgeD=edgeDistMeters(lat,lon,s);
            boolean nearCardinal=
                isNearCardinalEdge(s,closestEdge);
            // Snap the inward normal to the dominant axis for EVERY edge. Only axis-aligned
            // edges used to get a real door leaf; a rotated building - which is most buildings in
            // a European city - fell through to Direction.NORTH and then lost its leaf entirely,
            // leaving a bare AIR hole in the wall (measured: 104 real door blocks against 235
            // buildings the generator considered doored). doorInwardFacing already picks the
            // dominant axis of the true inward normal, which is the closest a block-based door
            // can get to a diagonal wall.
            Direction doorFacing=doorInwardFacing(s,closestEdge);
            int doorMode=(s.minHeightBlocks()>0||s.layer>0)
                ?0
                :resolveDoorColumnMode(
                    bx,bz,lat,lon,s,closestEdge,doorEdge,
                    nearCardinal,doorFacing);
            if(doorMode!=0&&!hasSafeExteriorGroundOutsideDoorway(
                    chunk,pos,bx,bz,baseY,doorMode,doorFacing)){
                doorMode=0;
            }
            // What KIND of way in the data says this door is. entrance=no means there is no
            // entrance on this footprint (a party wall, a plant room), and industrial buildings
            // do not have a 2 m front door - they have a roller shutter, so their opening is
            // taller and starts from the ground.
            int doorKind=doorKindFor(s);
            if(doorKind==0)doorMode=0;
            if(DOOR_STATS_ON){   // per-building door statistics, aggregated and printed at shutdown
                int[] c=DOOR_STATS.computeIfAbsent(s.osmId,k->new int[11]);
                c[8]=doorEdge;
                // How close did any of this building's wall blocks get to its door anchor? When a
                // building ends up doorless this is the number that says whether the gate was
                // wrong or the anchor was simply nowhere near a wall.
                double anchorD=distanceToDoorAnchor(lat,lon,s,activeChunkWays.get());
                int anchorDm=(int)Math.round(anchorD*10.0);
                if(c[9]==0||anchorDm<c[9])c[9]=anchorDm;
                DOOR_EDGES.computeIfAbsent(s.osmId,k->new java.util.concurrent.ConcurrentHashMap<>())
                    .merge(closestEdge,1,Integer::sum);
                c[7]++;                                        // wall blocks seen
                if(doorMode!=0){c[0]++;}                       // door block placed
                if(closestEdge==doorEdge)c[6]++;               // wall blocks on the chosen door edge
                else if(doorMode==0){c[4]++;}                  // a wall block somewhere else, no door: normal
                if(doorMode==0){
                    int reason=doorRejectReason(lat,lon,s,closestEdge,doorMode,
                        edgeLengthMeters(s,closestEdge));
                    if(reason>=1&&reason<=5)c[reason]++;}}
            boolean isDoorBlock=doorMode!=0;
            boolean cardinalDoor=false;
            if(isDoorBlock){
                if(tdf!=null){
                    double[] outGeo=tdf.toGeo(
                        bx-doorFacing.getStepX(),
                        bz-doorFacing.getStepZ());
                    cardinalDoor=outGeo!=null
                        &&!s.containsPoint(
                            outGeo[1],outGeo[0]);
                }else{
                    cardinalDoor=edgeD<0.95;
                }
            }
            if(isDoorBlock&&cardinalDoor){
                List<DoorPorch> porches=activeChunkDoorPorches.get();
                if(porches!=null){
                    Direction outDir=doorFacing.getOpposite();
                    porches.add(new DoorPorch(
                        bx+outDir.getStepX(),
                        bz+outDir.getStepZ(),
                        outDir,baseY,
                        style.floor(),style.stepBlock(),s));
                }
            }
            net.minecraft.world.level.block.state.properties.DoorHingeSide hingeSide =
                (doorMode==3)
                    ?net.minecraft.world.level.block.state.properties.DoorHingeSide.RIGHT
                    :net.minecraft.world.level.block.state.properties.DoorHingeSide.LEFT;
            boolean hasWindow=!isDoorBlock
                &&isWindowPosition(lat,lon,s,
                    edgeD,blockHash);
            for(int y=0;y<wallHeight
                    &&baseY+y<=maxY;y++){
                pos.set(bx,baseY+y,bz);
                int fl=y/FLOOR_HEIGHT;
                int yf=y%FLOOR_HEIGHT;
                if(isDoorBlock&&fl==0){
                    if(yf==0){
                        setOwned(chunk, pos,
                            style.floor(),false);
                        continue;}
                    // roller shutter: an opening from the floor up, closed by the wall above it
                    if(doorKind==3&&yf>=1&&yf<=3){
                        setOwned(chunk, pos,AIR,false);
                        continue;}
                    // Always a leaf, never a bare AIR hole. cardinalDoor only decides whether the
                    // block may also be flush with the cardinal plane and get a porch; when it was
                    // false the column was carved as AIR, which is a hole in the wall, not an
                    // entrance - and it made 23 buildings count as doored while showing no door.
                    if(yf==1){
                        setOwned(chunk, pos,
                            style.doorLower()
                                .setValue(net.minecraft.world.level.block.DoorBlock.FACING, doorFacing)
                                .setValue(net.minecraft.world.level.block.DoorBlock.HINGE, hingeSide),
                            false);
                        continue;}
                    if(yf==2){
                        setOwned(chunk, pos,
                            style.doorUpper()
                                .setValue(net.minecraft.world.level.block.DoorBlock.FACING, doorFacing)
                                .setValue(net.minecraft.world.level.block.DoorBlock.HINGE, hingeSide),
                            false);
                        continue;}
                    if(!cardinalDoor&&yf==3&&wallHeight>=5){
                        setOwned(chunk, pos,AIR,false);
                        continue;}}
                if(hasWindow&&yf==2){
                    setOwned(chunk, pos,
                        style.windowBlock(),false);
                    continue;}
                if(hasWindow&&yf==3){
                    setOwned(chunk, pos,
                        style.windowBlock(),false);
                    continue;}
                if(yf==FLOOR_HEIGHT-1
                        &&config.buildingDetail>=2
                        &&fl<levels-1){
                    setOwned(chunk, pos,
                        style.wallAccent(),false);
                    continue;}
                setOwned(chunk, pos,
                    style.wall(),false);}
        }else if(isInterior){
            if(trainShed&&isNearSurfaceRailway(lat,lon,chunkRails,3.0)){
                // Open vaulted train shed (e.g. King's Cross / St Pancras)
                // ONLY where the trains actually run: single concourse ground
                // floor at y=0 and open air up to the vaulted roof, so the
                // tracks and platforms are never sliced by a floor slab.
                //
                // Everywhere else in a station outline the hall is ordinary
                // building volume and gets its floors and stairs. The owner's
                // report: Secunderabad Junction (500394347,
                // building=train_station, no building:levels) had "roof, walls,
                // windows, lights but no floors and stairs", because the whole
                // station was treated as a shed.
                for(int y=0;y<wallHeight&&baseY+y<=maxY;y++){
                    pos.set(bx,baseY+y,bz);
                    setOwned(chunk,pos,y==0?style.floor():AIR,false);
                }
                if(config.buildingDetail>=2&&blockHash%16==0&&wallHeight>=4){
                    int lightY=baseY+wallHeight-1;
                    if(lightY<=maxY){
                        pos.set(bx,lightY,bz);
                        if(chunk.getBlockState(pos).isAir())
                            setOwned(chunk,pos,style.interiorLight(),false);
                    }
                }
                return;
            }
            int[] stairPlan = (levels >= MIN_LEVELS_FOR_STAIRS)
                ? getOrComputeBuildingStairPlan(s, levels)
                : NO_BUILDING_STAIR_PLAN;
            boolean inStairwell = false;
            boolean laneA = false;
            int k = 0;
            Direction dirFwd = Direction.SOUTH;
            if (stairPlan.length == 4) {
                int sx0 = stairPlan[0];
                int sz0 = stairPlan[1];
                int axis = stairPlan[2];
                int laneW = stairPlan[3];
                int totalW = (levels >= 3) ? laneW * 2 : laneW;
                k = (axis == 0) ? (bx - sx0) : (bz - sz0);
                int w = (axis == 0) ? (bz - sz0) : (bx - sx0);
                if (k >= 0 && k <= 4 && w >= 0 && w < totalW) {
                    inStairwell = true;
                    laneA = w < laneW;
                    dirFwd = (axis == 0) ? Direction.EAST : Direction.SOUTH;
                }
            }

            if(inStairwell){
                BlockState stairAB=stepStairState(
                    style.stepBlock(),dirFwd);
                BlockState stairBA=stepStairState(
                    style.stepBlock(),
                    dirFwd.getOpposite());
                for(int y=0;y<wallHeight
                        &&baseY+y<=maxY;y++){
                    pos.set(bx,baseY+y,bz);
                    BlockState blk=
                        interiorStairwellBlock(
                            y,levels,laneA,k,
                            style.floor(),
                            style.stepBlock(),
                            stairAB,stairBA);
                    setOwned(chunk,pos,blk,false);}
            }else{
                // Inferred interior: floors, a corridor anchored on the front door, and the
                // furniture the building's tags imply. Nothing here is surveyed.
                OsmInteriors.Plan plan=interiorPlanFor(s,levels);
                if (INTERIOR_FOOTPRINTS && !plan.equals(OsmInteriors.Plan.EMPTY))
                    INTERIOR_BASE.merge(s.osmId, baseY, Math::min);
                for(int y=0;y<wallHeight
                        &&baseY+y<=maxY;y++){
                    pos.set(bx,baseY+y,bz);
                    if(y%FLOOR_HEIGHT==0){
                        setOwned(chunk, pos,style.floor(),false);
                        continue;}
                    BlockState furn=null;
                    int yf=y%FLOOR_HEIGHT;
                    int kind=plan.kindAt(bx,bz,y/FLOOR_HEIGHT);
                    if(kind!=OsmInteriors.NONE&&yf<=OsmInteriors.HEIGHT[kind]){
                        furn=OsmInteriors.blockFor(kind,plan.focal);
                        if(furn!=null)INTERIOR_KINDS.merge(kind,1,Integer::sum);
                        if(INTERIOR_DEBUG&&INTERIOR_DEBUG_N.getAndIncrement()<12)System.err.println("IDBG "+s.osmId+" kind="+kind
                            +" at "+bx+","+y+","+bz+" planRects="+(plan.rects.length/6));}
                    setOwned(chunk, pos,furn!=null?furn:AIR,false);}
                if(config.buildingDetail>=2
                        &&blockHash%12==0)
                    for(int floor=0;
                            floor<levels;floor++){
                        int lightY=baseY
                            +floor*FLOOR_HEIGHT
                            +FLOOR_HEIGHT-1;
                        if(lightY<baseY+wallHeight
                                &&lightY<=maxY){
                            pos.set(bx,lightY,bz);
                            if(chunk.getBlockState(pos)
                                    .isAir())
                                setOwned(chunk, pos,
                                    style.interiorLight(),
                                    false);}}}}}

    // ================================================================
    // ROOF
    // ================================================================

    private void placeRoof(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int baseY,int wallHeight,
            int maxY,OsmStructureIndex.OsmStructure s,
            double lat,double lon,BuildingStyle style){
        if(!s.containsPoint(lat,lon))return;
        int roofBaseY=baseY+wallHeight;
        // roof:height -> thickness of the roof body (s.roofHeightBlocks() already converts it),
        // roof:levels -> the shape repeats that many storeys, so the roof grows with it.
        int roofH=s.roofHeightBlocks();
        int roofStoreys=roofStoreys(s);
        if(roofStoreys>1)roofH+=(roofStoreys-1)*2;
        RoofType rt=style.roofType();
        if(s.roofShape!=null&&!s.roofShape.isEmpty()){
            rt=resolveRoofType(s.roofShape,0,1);
        }
        // the step edge of every roof column is laid as a stair facing uphill, so the
        // slope reads as a slope from the side instead of a stack of full cubes
        activeRoofType.set(rt);
        activeRoofPoint.set(new double[]{lat,lon});
        switch(rt){
            case PYRAMIDAL->placeRoofPyramidal(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case GABLED->placeRoofGabled(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case HIPPED->placeRoofHipped(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case DOME->placeRoofDome(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case ONION->placeRoofOnion(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case MANSARD->placeRoofMansard(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case SKILLION->placeRoofSkillion(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case GAMBREL->placeRoofGambrel(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case SALTBOX->placeRoofSaltbox(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case SAWTOOTH->placeRoofSawtooth(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case CONE->placeRoofCone(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case APSE->placeRoofApse(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case BELL->placeRoofBell(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            case SIDE_HIPPED->placeRoofSideHipped(
                chunk,pos,bx,bz,roofBaseY,roofH,
                maxY,s,lat,lon,style);
            default->{
                if(roofBaseY<=maxY){
                    pos.set(bx,roofBaseY,bz);
                    setOwned(chunk, pos,
                        style.roof(),false);}}}}

    private void placeRoofSkillion(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0;
        double cln=(s.minLon+s.maxLon)/2.0;
        double cos=Math.max(0.1,Math.cos(Math.toRadians(cl)));
        double spanLatM=Math.max(1.0,(s.maxLat-s.minLat)*111320.0);
        double spanLonM=Math.max(1.0,(s.maxLon-s.minLon)*111320.0*cos);
        // OSM roof:direction points DOWN the slope (compass degrees clockwise from North).
        // When unset (0), slope across the shorter building dimension.
        double dirRad;
        if(s.roofDirection>0.0){
            dirRad=Math.toRadians(s.roofDirection);
        }else{
            dirRad=(spanLatM>=spanLonM)?Math.toRadians(90.0):0.0;
        }
        double ux=Math.sin(dirRad); // East
        double uz=Math.cos(dirRad); // North
        double halfSpan=Math.max(1.0,0.5*(Math.abs(ux)*spanLonM+Math.abs(uz)*spanLatM));
        double dEast=(lon-cln)*111320.0*cos;
        double dNorth=(lat-cl)*111320.0;
        // High at the back (-u), low at the front (+u)
        double proj=(dEast*ux+dNorth*uz)/halfSpan; // [-1 .. +1]
        double frac=Math.max(0.0,Math.min(1.0,0.5*(1.0-proj)));
        int effRh=Math.max(2,Math.min(rh,Math.max(2,(int)Math.round(halfSpan*0.6))));
        int rise=(int)Math.round(frac*effRh);
        boolean sideWall=rise>0&&edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,sideWall);
    }

    /** Roof type of the column being built; set by placeRoof() just before the shape switch. */
    private final ThreadLocal<RoofType> activeRoofType=new ThreadLocal<>();
    /** lat/lon of the column being built, so the step edge can face uphill. */
    private final ThreadLocal<double[]> activeRoofPoint=new ThreadLocal<>();

    private void placePitchedRoofColumn(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rise,int my,BuildingStyle st,boolean gableWall){
        int ry=rb+Math.max(0,rise);
        if(rb<=my){
            p.set(bx,rb,bz);
            setOwned(c, p,rise<=0?st.roof():(gableWall?st.wall():st.ceiling()),false);}
        if(gableWall){
            for(int y=rb+1;y<ry&&y<=my;y++){p.set(bx,y,bz);setOwned(c, p,st.wall(),false);}
        }else{
            // Solid roof body. Leaving the middle of a tall step empty put a gap
            // between the wall head and the roof surface that only shows from the side.
            for(int y=rb+1;y<ry&&y<=my;y++){
                p.set(bx,y,bz);setOwned(c, p,st.roof(),false);
            }
        }
        if(ry<=my){
            BlockState top=st.roof();
            if(rise>0){
                Direction up=roofUphill(activeRoofType.get(),activeStructure.get(),
                    activeRoofPoint.get());
                if(up!=null)top=stepStairState(st.roof(),up);
            }
            p.set(bx,ry,bz);setOwned(c, p,top,false);}}

    /**
     * Direction the roof climbs in, so the step edge can be a stair whose high side
     * faces the ridge. Null when the roof has no slope.
     */
    private static Direction roofUphill(RoofType rt,
            OsmStructureIndex.OsmStructure s,double[] point){
        if(rt==null||rt==RoofType.FLAT||s==null||point==null)return null;
        double lat=point[0],lon=point[1];
        double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;
        double cos=Math.max(0.1,Math.cos(Math.toRadians(cl)));
        double ns=(s.maxLat-s.minLat)*111320.0,ew=(s.maxLon-s.minLon)*111320.0*cos;
        switch(rt){
            case SKILLION->{
                double dirRad=s.roofDirection>0.0
                    ?Math.toRadians(s.roofDirection)
                    :(ns>=ew?Math.toRadians(90.0):0.0);
                double ux=Math.sin(dirRad),uz=Math.cos(dirRad); // downhill, east/north
                return dominantDir(-ux,-uz);}
            case GABLED,GAMBREL,SALTBOX->
                {return ns>=ew?(cln>=lon?Direction.EAST:Direction.WEST)
                              :(cl>=lat?Direction.NORTH:Direction.SOUTH);}
            case SAWTOOTH->{return ns>=ew?Direction.NORTH:Direction.EAST;}
            default->{ // radial shapes: the ridge is the centre
                double dE=Math.abs(cln-lon)*111320.0*cos,dN=Math.abs(cl-lat)*111320.0;
                return dE>=dN?(cln>=lon?Direction.EAST:Direction.WEST)
                             :(cl>=lat?Direction.NORTH:Direction.SOUTH);}}}

    /** True when an above-ground building footprint covers this point (used to keep a
     *  tunnel's open-cut ramp from eating the building above it). */
    private boolean buildingCoversPoint(double lat,double lon){
        List<OsmStructureIndex.OsmStructure> above=activeChunkBuildings.get();
        if(above==null)return false;
        for(OsmStructureIndex.OsmStructure b:above)
            if(!b.underground&&b.containsPoint(lat,lon))return true;
        return false;}

    private static Direction dominantDir(double east,double north){
        if(Math.abs(east)>=Math.abs(north))
            return east>=0?Direction.EAST:Direction.WEST;
        return north>=0?Direction.NORTH:Direction.SOUTH;
    }
    private void placeRoofPyramidal(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double ed=edgeDistMeters(lat,lon,s);double mi=Math.max(1,maxInsetMeters(s));int rise=(int)Math.round(Math.min(1.0,ed/mi)*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofGabled(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0;double ls=(s.maxLat-s.minLat)*111320.0;double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));double hw,pd;if(ls>=ls2){hw=ls2/2.0;pd=Math.abs(lon-(s.minLon+s.maxLon)/2.0)*111320.0*Math.cos(Math.toRadians(lat));}else{hw=ls/2.0;pd=Math.abs(lat-(s.minLat+s.maxLat)/2.0)*111320.0;}hw=Math.max(1,hw);int rise=(int)Math.round((1.0-Math.min(1.0,pd/hw))*rh);boolean gableWall=rise>0&&edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,gableWall);}
    private void placeRoofHipped(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;double hlt=Math.max(1,(s.maxLat-s.minLat)*111320.0/2.0);double hln=Math.max(1,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl))/2.0);double flt=Math.min(1,Math.abs(lat-cl)*111320.0/hlt);double fln=Math.min(1,Math.abs(lon-cln)*111320.0*Math.cos(Math.toRadians(lat))/hln);int rise=(int)Math.round((1.0-Math.min(flt,fln))*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofDome(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;double R=Math.max(1,Math.min((s.maxLat-s.minLat)*111320.0,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl)))/2.0);double dL=(lat-cl)*111320.0,dN=(lon-cln)*111320.0*Math.cos(Math.toRadians(lat));double r=Math.sqrt(dL*dL+dN*dN);int rise=r>R?0:(int)Math.round(Math.sqrt(Math.max(0,1.0-(r*r)/(R*R)))*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofOnion(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;double R=Math.max(1,Math.min((s.maxLat-s.minLat)*111320.0,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl)))/2.0);double dL=(lat-cl)*111320.0,dN=(lon-cln)*111320.0*Math.cos(Math.toRadians(lat));double r=Math.sqrt(dL*dL+dN*dN);int rise=r>R?0:(int)Math.round(Math.sin((r/R)*Math.PI)*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    /** roof:levels — a shaped roof that is built in that many storeys (tiers). */
    private static int roofStoreys(OsmStructureIndex.OsmStructure s){
        if(s.rawTags==null)return 1;
        String v=s.rawTags.get("roof:levels");
        if(v==null||v.isBlank())return 1;
        try{
            int n=(int)Math.round(Double.parseDouble(v.trim().replace(',','.')));
            return Math.max(1,Math.min(4,n));
        }catch(NumberFormatException e){return 1;}}

    /** Gable with a kink: steep near the eave, shallow near the ridge. */
    private void placeRoofGambrel(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0;
        double ls=(s.maxLat-s.minLat)*111320.0;
        double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));
        double hw,pd;
        if(ls>=ls2){hw=ls2/2.0;pd=Math.abs(lon-(s.minLon+s.maxLon)/2.0)*111320.0*Math.cos(Math.toRadians(lat));}
        else{hw=ls/2.0;pd=Math.abs(lat-(s.minLat+s.maxLat)/2.0)*111320.0;}
        hw=Math.max(1,hw);
        double t=1.0-Math.min(1.0,pd/hw);            // 0 at the eave, 1 at the ridge
        double f=t<0.55?0.70*(t/0.55):0.70+0.30*((t-0.55)/0.45);
        int rise=(int)Math.round(Math.max(0,Math.min(1,f))*rh);
        boolean gableWall=rise>0&&edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,gableWall);}

    /** Asymmetric gable: the ridge sits a third of the way across the building. */
    private void placeRoofSaltbox(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0;
        double ls=(s.maxLat-s.minLat)*111320.0;
        double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));
        double span,pos;
        if(ls>=ls2){span=ls2;pos=(lon-s.minLon)*111320.0*Math.cos(Math.toRadians(lat));}
        else{span=ls;pos=(lat-s.minLat)*111320.0;}
        span=Math.max(1,span);
        double u=Math.max(0,Math.min(1,pos/span));    // 0 .. 1 across the short axis
        double ridge=0.35;                            // ridge off centre = the saltbox look
        double d=Math.abs(u-ridge)/Math.max(ridge,1-ridge);
        int rise=(int)Math.round((1.0-Math.min(1.0,d))*rh);
        boolean gableWall=rise>0&&edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,gableWall);}

    /** Factory sawtooth: repeating teeth along the long axis. */
    private void placeRoofSawtooth(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0;
        double ls=(s.maxLat-s.minLat)*111320.0;
        double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));
        double along;
        boolean latAxis=ls>=ls2;
        if(latAxis)along=(lat-s.minLat)*111320.0;
        else along=(lon-s.minLon)*111320.0*Math.cos(Math.toRadians(lat));
        double span=Math.max(1.0,latAxis?ls:ls2);
        int teeth=Math.max(2,(int)Math.round(span/6.0));
        double period=span/teeth;
        double frac=Math.max(0,Math.min(1,(along%period)/period));
        int rise=(int)Math.round(frac*rh);
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}

    /** Straight cone: round footprint, the roof line runs straight up to the tip. */
    private void placeRoofCone(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;
        double R=Math.max(1,Math.min((s.maxLat-s.minLat)*111320.0,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl)))/2.0);
        double dL=(lat-cl)*111320.0,dN=(lon-cln)*111320.0*Math.cos(Math.toRadians(lat));
        double r=Math.sqrt(dL*dL+dN*dN);
        int rise=r>R?0:(int)Math.round((1.0-r/R)*rh);
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}

    /** Apse: a rounded end — the roof curves down over one half of the building. */
    private void placeRoofApse(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0;
        double ls=(s.maxLat-s.minLat)*111320.0;
        double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));
        double span,pos;
        if(ls>=ls2){span=ls;pos=(lat-s.minLat)*111320.0;}
        else{span=ls2;pos=(lon-s.minLon)*111320.0*Math.cos(Math.toRadians(lat));}
        span=Math.max(1,span);
        double u=Math.max(0,Math.min(1,pos/span));
        int rise=u<=0.5?(int)Math.round((1.0-(u/0.5)*(u/0.5))*rh):0;
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}

    /** Bell: flares out at the base, then curves in to the tip. */
    private void placeRoofBell(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;
        double R=Math.max(1,Math.min((s.maxLat-s.minLat)*111320.0,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl)))/2.0);
        double dL=(lat-cl)*111320.0,dN=(lon-cln)*111320.0*Math.cos(Math.toRadians(lat));
        double t=Math.min(1.0,Math.sqrt(dL*dL+dN*dN)/R);
        double f=(1.0-t*t)*(1.0+0.30*t);              // the 0.30 term is the flare
        int rise=(int)Math.round(Math.max(0,Math.min(1,f))*rh);
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}

    /** Side-hipped: a gable whose two ends are hipped off. */
    private void placeRoofSideHipped(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){
        double cl=(s.minLat+s.maxLat)/2.0;
        double ls=(s.maxLat-s.minLat)*111320.0;
        double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));
        double hw,pd,along,halfAlong;
        boolean latLong=ls>=ls2;
        if(latLong){hw=ls2/2.0;pd=Math.abs(lon-(s.minLon+s.maxLon)/2.0)*111320.0*Math.cos(Math.toRadians(lat));
                    along=Math.abs(lat-cl)*111320.0;halfAlong=ls/2.0;}
        else{hw=ls/2.0;pd=Math.abs(lat-cl)*111320.0;
             along=Math.abs(lon-(s.minLon+s.maxLon)/2.0)*111320.0*Math.cos(Math.toRadians(lat));halfAlong=ls2/2.0;}
        hw=Math.max(1,hw);
        double r1=(1.0-Math.min(1.0,pd/hw));
        double endHip=Math.max(0,1.0-Math.max(0,along-(halfAlong-Math.min(halfAlong,hw)))/Math.max(1,Math.min(halfAlong,hw)));
        int rise=(int)Math.round(Math.max(0,Math.min(1,Math.min(r1,endHip)))*rh);
        boolean gableWall=rise>0&&edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;
        placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,gableWall);}

    private void placeRoofMansard(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double ed=edgeDistMeters(lat,lon,s);double mi=Math.max(1,maxInsetMeters(s));double fr=ed/mi;int rise=fr>=0.4?rh:(int)Math.round((fr/0.4)*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}

    // ================================================================
    // BRIDGES
    // ================================================================

    /** Builds decks, ramps and piers, see {@link OsmBridgeBuilder}. */
    private OsmBridgeBuilder bridgeBuilder;
    /** Bridges of the chunk that is being built. */
    private final ThreadLocal<OsmBridgeBuilder.Chunk> activeChunkBridges=new ThreadLocal<>();

    /**
     * The chunk's own {@code bridge=*} structures, used to ask
     * {@link #elevatedBuildingOffset} whether a building stands above the street.
     * Set for the whole chunk so every surface pass (road, rail, footway, park...)
     * answers the same way for the same building.
     */
    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeStreetBridges =
            ThreadLocal.withInitial(List::of);

    /** Per-chunk cache: building id -> height above the street in blocks (0 = on it). */
    private final ThreadLocal<java.util.Map<Long,Integer>>
        activeRaisedOffsets =
            ThreadLocal.withInitial(java.util.HashMap::new);

    private synchronized OsmBridgeBuilder bridgeBuilder(){
        if(bridgeBuilder==null)
            bridgeBuilder=new OsmBridgeBuilder(index,tdf,config,new OsmBridgeBuilder.Ways(){
                @Override public double halfWidth(OsmStructureIndex.OsmStructure s){
                    double hw;
                    if(s.type==OsmStructureIndex.StructureType.RAILWAY||s.isRailBridge)return 2.5;
                    if(s.explicitWidth>0)hw=Math.min(s.explicitWidth/2.0,30.0);
                    else if(s.type==OsmStructureIndex.StructureType.FOOTWAY
                            ||s.type==OsmStructureIndex.StructureType.CYCLEWAY)hw=1.0;
                    else if(s.type==OsmStructureIndex.StructureType.BRIDGE&&isPathSubType(s.subType))hw=1.5;
                    else hw=roadHW(s.subType!=null?s.subType:"secondary",s.lanes);
                    if(s.type==OsmStructureIndex.StructureType.BRIDGE&&isPathSubType(s.subType))hw=Math.max(hw,1.0);
                    return hw*config.roadWidthScale;}
                @Override public BlockState surface(OsmStructureIndex.OsmStructure s){
                    if(s.isRailBridge)return ROAD_GRAVEL;
                    BlockState own=s.rawTags==null||s.rawTags.isEmpty()?null
                        :OsmBlockMappingRegistry.resolveTagOverride(isPathSubType(s.subType)
                            ?OsmBlockMappingRegistry.ROLE_FOOTWAY_SURFACE
                            :OsmBlockMappingRegistry.ROLE_ROAD_SURFACE,s.rawTags);
                    if(own!=null)return own;
                    if(!isPathSubType(s.subType))return roadSurf(s.subType,s.surface);
                    if("cycleway".equals(s.subType))return RED_CONCRETE;
                    return s.surface==null?SIDEWALK:switch(s.surface.toLowerCase(java.util.Locale.ROOT)){
                        case "wood"->OAK_PLANKS;
                        case "metal","metal_grid"->Blocks.LIGHT_GRAY_CONCRETE.defaultBlockState();
                        case "paving_stones"->STONE_BRICK;
                        case "bricks","brick"->Blocks.BRICKS.defaultBlockState();
                        case "gravel","fine_gravel","compacted"->ROAD_GRAVEL;
                        default->SIDEWALK;};}
                @Override public boolean pavement(OsmStructureIndex.OsmStructure s){
                    if(s.type==OsmStructureIndex.StructureType.RAILWAY||!hasSW(s.subType))return false;
                    if(s.type!=OsmStructureIndex.StructureType.BRIDGE)return true;
                    String v=s.rawTags==null?null:s.rawTags.get("sidewalk");
                    return !"no".equals(v)&&!"none".equals(v)&&!"separate".equals(v);}
                @Override public BlockState marking(OsmStructureIndex.OsmStructure s,double dist,double hw){
                    if(config.buildingDetail<2||!isMain(s.subType)||!markingsExistNow())return null;
                    return dist<0.3?ROAD_MARKING_YELLOW:Math.abs(dist-hw)<0.4?ROAD_MARKING_WHITE:null;}
                @Override public BlockState step(OsmStructureIndex.OsmStructure s,Direction up){
                    BlockState base=s.escalator?POLISHED_ANDESITE:selectOutdoorStepBase(s);
                    return up==null?base:s.escalator
                        ?TunnelGeometry.makeStairState(Blocks.POLISHED_ANDESITE_STAIRS,up)
                        :stepStairState(base,up);}
                @Override public BlockState paint(OsmStructureIndex.OsmStructure s){
                    return s.colour==null||s.colour.isBlank()?null:colourToBlock(s.colour,false);}
            });
        return bridgeBuilder;}

    private static boolean isPathSubType(String sub){
        return sub!=null&&switch(sub){
            case "footway","path","pedestrian","steps","corridor","bridleway","cycleway"->true;
            default->false;};}

    /** All bridges and ramps of one chunk, from every structure around it. */
    OsmBridgeBuilder.Chunk bridgesOf(int cx,int cz,
            List<OsmStructureIndex.OsmStructure> structures){
        return bridgeBuilder().chunk(cx,cz,structures);}

    /** Bridges of the chunk that the live path works on, or null when it is done. */
    void useBridges(OsmBridgeBuilder.Chunk bridges){
        if(bridges==null)activeChunkBridges.remove();
        else activeChunkBridges.set(bridges);}

    /** Works out the bridges of a chunk ahead of time, away from the server thread. */
    void prepareBridges(int chunkX,int chunkZ,
            List<OsmStructureIndex.OsmStructure> structures){
        if(!config.bridges||tdf==null)return;
        try{bridgesOf(chunkX<<4,chunkZ<<4,structures);}
        catch(RuntimeException e){
            LOGGER.warn("Bridges of chunk [{},{}] not prepared: {}",chunkX,chunkZ,e.toString());}}

    private void placeBridges(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            OsmBridgeBuilder.Chunk bridges,
            int bx,int bz,int groundY,int room){
        // the water may stand on a bed far below the height of the map
        int top=groundY,maxY=chunk.getMaxBuildHeight()-2;
        for(int y=groundY+1;y<=Math.min(maxY,groundY+60);y++){
            pos.set(bx,y,bz);
            if(!isWaterBlock(chunk.getBlockState(pos)))break;
            top=y;}
        boolean water=top>groundY;
        bridges.place(bx&15,bz&15,water?top:groundY,groundY,water,room,
            new OsmBridgeBuilder.Column(){
                @Override public void set(int y,BlockState st,
                        OsmStructureIndex.OsmStructure owner){
                    activeStructure.set(owner);
                    pos.set(bx,y,bz);
                    setOwned(chunk,pos,st,false);}
                @Override public BlockState get(int y){
                    pos.set(bx,y,bz);
                    return chunk.getBlockState(pos);}
                @Override public int minY(){
                    return chunk.getMinBuildHeight();}
                @Override public int maxY(){
                    return chunk.getMaxBuildHeight()-2;}});}

    /** Ground of a column with the ramp that lies on it. */
    private int rampY(int bx,int bz,int groundY){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        return c==null?groundY:c.ground(bx&15,bz&15,groundY);}

    /** Tags that say how high a building stands; without them it ends below a bridge. */
    private static boolean hasOwnHeight(OsmStructureIndex.OsmStructure s){
        return s.height>0||s.levels>0||s.minHeight>0;}

    /**
     * A building in a column with a bridge. The deck and the room above it stay free, so a
     * bridge runs through a gate tower or a station hall; a building without a tagged height
     * ends below the deck. Returns false where no building fits.
     */
    private boolean fitsUnderBridge(OsmStructureIndex.OsmStructure s,int bx,int bz,int groundY){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        if(c==null||hasOwnHeight(s)||isTransportationBuilding(s))return true;
        return c.underside(bx&15,bz&15)-groundY>=4;}

    /**
     * Parts of a bridge that the map also draws as buildings: the deck is built already, and a
     * pier ({@code bridge:support}) is solid stone, not a house with windows.
     */
    private boolean placeBridgeBody(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,int groundY,int height,
            OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle style){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        if(c==null||!c.any())return false;
        if((s.minHeight>=5||s.minHeight>0&&"bridge".equals(s.subType))
                &&c.showsDeck(lat,lon,groundY+s.minHeightBlocks(),groundY+(int)Math.ceil(s.height)))return true;
        String support=s.rawTags==null?null:s.rawTags.get("bridge:support");
        if(support==null||"no".equals(support)||s.minHeight>0)return false;
        int top=Math.min(chunk.getMaxBuildHeight()-2,Math.min(groundY+height,c.underside(bx&15,bz&15)-1));
        for(int y=surfaceY+1;y<=top;y++){
            pos.set(bx,y,bz);
            setOwned(chunk,pos,y==top?SMOOTH_STONE:STONE_BRICK,false);}
        return true;}

    private void joinBridge(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            int bx,int bz,int groundY,OsmStructureIndex.OsmStructure s){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        if(c==null)return;
        int under=c.underside(bx&15,bz&15);
        if(under==Integer.MAX_VALUE)return;
        if(!hasOwnHeight(s)&&!isTransportationBuilding(s))
            for(int y=under;y<=chunk.getMaxBuildHeight()-2;y++){
                pos.set(bx,y,bz);
                if(!chunk.getBlockState(pos).isAir())setOwned(chunk,pos,AIR,false);}
        OsmStructureIndex.OsmStructure owner=activeStructure.get();
        // a train needs less room than the open sky: the roof of a station hall stays closed
        placeBridges(chunk,pos,c,bx,bz,groundY,4);
        activeStructure.set(owner);}

    /** True where a low deck or its ramp fills the column, so that no street can run there. */
    private boolean bridgeBlocks(int bx,int bz,int groundY){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        return c!=null&&c.blocks(bx&15,bz&15,groundY);}

    /** Nothing grows or stands inside a low deck, and no lawn covers a ramp. */
    private boolean coveredByBridge(OsmStructureIndex.OsmStructure s,int bx,int bz,int groundY){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        if(c==null||!c.any())return false;
        return switch(s.type){
            case GARDEN,PARK,FARMLAND,FOREST,MEADOW,PARKING,SAND,ROCK,APRON,RUNWAY,TREE,TREE_ROW,
                 POOL,PLATFORM,WALL,FENCE,BARRIER,HEDGE,STREET_LAMP,NODE_FEATURE,TOWER,PYLON->
                c.blocks(bx&15,bz&15,groundY)||c.onRamp(bx&15,bz&15)
                    &&s.type!=OsmStructureIndex.StructureType.STREET_LAMP
                    &&s.type!=OsmStructureIndex.StructureType.NODE_FEATURE;
            default->false;};}

    /** Half a step on a street that climbs to a bridge. */
    private void placeRampLip(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,int bx,int bz,int sy){
        OsmBridgeBuilder.Chunk c=activeChunkBridges.get();
        if(c==null||!c.halfStep(bx&15,bz&15))return;
        pos.set(bx,sy,bz);
        BlockState st=chunk.getBlockState(pos);
        if(st.isAir())return;
        pos.set(bx,sy+1,bz);
        if(chunk.getBlockState(pos).isAir())
            setOwned(chunk,pos,OsmBridgeBuilder.slabOf(st),false);}

    // ================================================================
    // BLOCK CLASSIFICATION
    // ================================================================

    private boolean isBuildingBlock(BlockState s){
        if(s.isAir())return false;
        return s.is(Blocks.BRICKS)
            ||s.is(Blocks.STONE_BRICKS)
            ||s.is(Blocks.COBBLESTONE)
            ||s.is(Blocks.SMOOTH_STONE)
            ||s.is(Blocks.POLISHED_ANDESITE)
            ||s.is(Blocks.POLISHED_DIORITE)
            ||s.is(Blocks.WHITE_CONCRETE)
            ||s.is(Blocks.LIGHT_GRAY_CONCRETE)
            ||s.is(Blocks.GRAY_CONCRETE)
            ||s.is(Blocks.BROWN_CONCRETE)
            ||s.is(Blocks.CYAN_CONCRETE)
            ||s.is(Blocks.YELLOW_CONCRETE)
            ||s.is(Blocks.RED_CONCRETE)
            ||s.is(Blocks.ORANGE_CONCRETE)
            ||s.is(Blocks.LIME_CONCRETE)
            ||s.is(Blocks.BLACK_CONCRETE)
            ||s.is(Blocks.WHITE_TERRACOTTA)
            ||s.is(Blocks.LIGHT_GRAY_TERRACOTTA)
            ||s.is(Blocks.BROWN_TERRACOTTA)
            ||s.is(Blocks.RED_TERRACOTTA)
            ||s.is(Blocks.ORANGE_TERRACOTTA)
            ||s.is(Blocks.YELLOW_TERRACOTTA)
            ||s.is(Blocks.CYAN_TERRACOTTA)
            ||s.is(Blocks.OAK_PLANKS)
            ||s.is(Blocks.SPRUCE_PLANKS)
            ||s.is(Blocks.BIRCH_PLANKS)
            ||s.is(Blocks.DARK_OAK_PLANKS)
            ||s.is(Blocks.OAK_LOG)
            ||s.is(Blocks.STRIPPED_OAK_LOG)
            ||s.is(Blocks.QUARTZ_BLOCK)
            ||s.is(Blocks.SMOOTH_QUARTZ)
            ||s.is(Blocks.QUARTZ_PILLAR)
            ||s.is(Blocks.GLASS_PANE)
            ||s.is(Blocks.LIGHT_BLUE_STAINED_GLASS)
            ||s.is(Blocks.OAK_DOOR)
            ||s.is(Blocks.DARK_OAK_DOOR)
            ||s.is(Blocks.IRON_DOOR)
            ||s.is(Blocks.SPRUCE_DOOR)
            ||s.is(Blocks.LANTERN)
            ||s.is(Blocks.SEA_LANTERN)
            ||s.is(Blocks.GLOWSTONE)
            ||s.is(Blocks.IRON_BARS)
            ||s.is(Blocks.SANDSTONE)
            ||s.is(Blocks.RED_SANDSTONE)
            ||(s.getBlock() instanceof StairBlock);}

    private boolean isBridgeDeckBlock(BlockState s){
        return s.is(Blocks.SMOOTH_STONE)
            ||s.is(Blocks.STONE_BRICKS)
            ||s.is(Blocks.POLISHED_ANDESITE)
            ||s.is(Blocks.COBBLESTONE_WALL)
            ||s.is(Blocks.QUARTZ_PILLAR)
            ||s.is(Blocks.IRON_BARS)
            ||s.is(Blocks.CHAIN)
            ||s.is(Blocks.OAK_PLANKS);}

    private boolean isRoadBlock(BlockState s){
        return s.is(Blocks.BLACK_CONCRETE)
            ||s.is(Blocks.GRAY_CONCRETE)
            ||s.is(Blocks.SMOOTH_STONE)
            ||s.is(Blocks.GRAVEL)
            ||s.is(Blocks.DIRT_PATH)
            ||s.is(Blocks.WHITE_CONCRETE)
            ||s.is(Blocks.YELLOW_CONCRETE)
            ||s.is(Blocks.COBBLESTONE_WALL)
            ||s.is(Blocks.RAIL)
            ||s.is(Blocks.RED_CONCRETE);}

    private boolean isInsideAboveGroundBuilding(
            double lat,double lon){
        List<OsmStructureIndex.OsmStructure> blds=
            activeChunkBuildings.get();
        if(blds==null||blds.isEmpty())return false;
        for(OsmStructureIndex.OsmStructure b:blds)
            if(!b.underground&&b.containsPoint(lat,lon)
                    &&!standsAboveStreet(b))
                return true;
        return false;}

    /**
     * True when this building's lowest blocks start clear of the street, so the
     * ground under its footprint is still ordinary street and must keep its
     * roads, rails, paths and landuse.
     *
     * <p>The containment tests used to be flat 2D: any road inside a building
     * outline was dropped. That is right for a building standing on the ground,
     * but wrong the moment the building is lifted - reported by the owner for
     * {@code Way: 635428057} ({@code building=transportation}, {@code layer=3})
     * over St Johns Road (211237574 / 1274819319) at Secunderabad: the foot
     * bridge stood 24 blocks up and the street under it had no road at all.
     *
     * <p>Only physical evidence counts, with the same rule the placement itself
     * uses ({@link #elevatedBuildingOffset}): {@code min_height} parts, and
     * stations lifted over a viaduct (or by an explicit Studio layer). Two
     * blocks of clearance is the minimum that frees the street - one block is
     * still a kerb, not a passage.
     */
    private boolean standsAboveStreet(
            OsmStructureIndex.OsmStructure b){
        if(b.minHeightBlocks()>=2)return true;
        return raisedOffsetOf(b)>=2;}

    /** Height of a building's base above the street, cached for the chunk. */
    private int raisedOffsetOf(OsmStructureIndex.OsmStructure b){
        if(b==null)return 0;
        java.util.Map<Long,Integer> cache=activeRaisedOffsets.get();
        Integer hit=cache.get(b.osmId);
        if(hit!=null)return hit;
        int off=0;
        try{
            off=Math.max(0,
                elevatedBuildingOffset(b,activeStreetBridges.get()));
        }catch(RuntimeException e){
            off=0;}
        cache.put(b.osmId,off);
        return off;}

    /**
     * True when {@code (lat, lon)} is inside at least one above-ground building AND every
     * enclosing building is a transportation hall ({@code train_station}, {@code station}, etc.)
     * or open {@code building=roof} canopy.
     */
    private boolean isOnlyInsideStationOrCanopy(
            double lat, double lon) {
        List<OsmStructureIndex.OsmStructure> blds = activeChunkBuildings.get();
        if (blds == null || blds.isEmpty()) return false;
        boolean any = false;
        for (OsmStructureIndex.OsmStructure b : blds) {
            if (b.underground || !b.containsPoint(lat, lon)) continue;
            any = true;
            if (!isTransportationBuilding(b) && !"roof".equalsIgnoreCase(b.subType)) {
                return false;
            }
        }
        return any;
    }

    private boolean isBlockedBySolidBuildingAt(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx, int bz, int surfaceY,
            double lat, double lon) {
        if (isOnlyInsideStationOrCanopy(lat, lon)) {
            for (int dy = 1; dy <= 2; dy++) {
                pos.set(bx, surfaceY + dy, bz);
                BlockState st = chunk.getBlockState(pos);
                if (isBuildingBlock(st) && !isBridgeDeckBlock(st)) {
                    // Note: if flatGroundY == surfaceY + 1, dy == 1 is the concourse floor slab
                    // while dy == 2..4 are open AIR! Only block if dy == 2 is ALSO solid wall!
                    if (dy == 1) {
                        pos.set(bx, surfaceY + 2, bz);
                        if (chunk.getBlockState(pos).isAir()) continue;
                    }
                    return true;
                }
            }
            return false;
        }
        return isInsideAboveGroundBuilding(lat, lon) || hasBuildingAbove(chunk, pos, bx, bz, surfaceY);
    }

    private boolean hasBuildingAbove(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY){
        // Direct wall/window/brick/terracotta/door check in lower
        // ground-floor band (excludes generic stone/plank slabs
        // that bridges also use).
        for(int y=0;y<=3;y++){
            pos.set(bx,surfaceY+y,bz);
            BlockState s=chunk.getBlockState(pos);
            if(isBuildingBlock(s)
                    &&!isBridgeDeckBlock(s))
                return true;}
        // Hollow ground-floor interior check (Radcliffe Camera bug):
        // stone/plank buildings place a floor slab at surfaceY,
        // hollow AIR at surfaceY+1..surfaceY+4, and an upper floor
        // or roof slab at surfaceY+FLOOR_HEIGHT (surfaceY+5).
        pos.set(bx,surfaceY,bz);
        BlockState floor=chunk.getBlockState(pos);
        if(isBuildingBlock(floor)){
            pos.set(bx,surfaceY+FLOOR_HEIGHT,bz);
            BlockState ceiling=chunk.getBlockState(pos);
            if(isBuildingBlock(ceiling))return true;}
        return false;}

    // ================================================================
    // BRIDGE HELPERS
    // ================================================================

    private double bridgeTotalLength(
            OsmStructureIndex.OsmStructure s){
        double total=0;
        for(int i=0;i<s.nodes.length-1;i++)
            total+=haversineMeters(
                s.nodes[i].lat,s.nodes[i].lon,
                s.nodes[i+1].lat,s.nodes[i+1].lon);
        return total;}

    /**
     * Carves a ground-level vaulted archway through a building for
     * {@code tunnel=building_passage} / {@code covered=yes}.
     * Checks actual {@code bridges} coverage instead of skipping
     * {@code isBridgeDeckBlock}, so {@code polished_andesite} corner
     * pillars and {@code oak_planks} / {@code smooth_stone} walls open
     * cleanly while real bridges overhead stay protected.
     */
    private void carveBuildingPassage(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            double dist,double hw,
            List<OsmStructureIndex.OsmStructure> bridges,
            double lat,double lon){
        int maxY=chunk.getMaxBuildHeight()-2;
        boolean bridgeOverhead=
            isUnderBridgeZone(lat,lon,bridges);
        boolean archShoulder=hw>=1.8&&dist>hw-0.45;
        int topCarve=archShoulder?sy+3:sy+4;
        for(int y=sy+1;y<=Math.min(maxY,topCarve);y++){
            pos.set(bx,y,bz);
            BlockState bs=chunk.getBlockState(pos);
            if(bs.isAir())continue;
            if(bridgeOverhead&&isBridgeDeckBlock(bs))
                continue;
            setOwned(chunk,pos,AIR,false);}}

    private void applyAvalancheGalleryIfNeeded(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            double innerHW,boolean isRail){
        if(s.tunnelShape!=TunnelShape.AVALANCHE_GALLERY)
            return;
        double dist=s.distanceToLine(lat,lon);
        if(dist>innerHW+1.2)return;
        double signedDist=
            signedDistanceToNearestSegmentMeters(
                s,lat,lon);
        int axial=(int)Math.round(
            distAlongLine(lat,lon,s,true));
        // Probe terrain 6 m to each side to orient the solid
        // retaining wall toward the upslope mountain face.
        double angRad=Math.toRadians(
            nearestSegmentAngleDeg(s,lat,lon));
        double nLat=-Math.cos(angRad)*(6.0/111320.0);
        double nLon=Math.sin(angRad)*(6.0/(111320.0
            *Math.max(0.2,Math.cos(Math.toRadians(lat)))));
        double ePos=tdf.getElevationInterpolated(
            lat+nLat,lon+nLon);
        double eNeg=tdf.getElevationInterpolated(
            lat-nLat,lon-nLon);
        boolean upslopePositive=ePos>=eNeg;
        TunnelGeometry.placeAvalancheGalleryOverlay(
            osmTunnelWriter(chunk,pos,bx,bz),
            dist,signedDist,innerHW,axial,sy,
            upslopePositive,isRail);}

    private void placeRoadNearest(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges,
            double lat,double lon){
        if(roads.isEmpty())return;
        boolean buildingAbove=
            isInsideAboveGroundBuilding(lat,lon)
            ||hasBuildingAbove(chunk,pos,bx,bz,sy);

        // Key:layer + highway overlap rule:
        // 1. Buried tunnels (tunnel/covered/underground) never
        //    paint the surface.
        // 2. Under a building, only tunnel=building_passage /
        //    avalanche_protector ways may carve a ground archway.
        // 3. Pick among ways whose carriageway ACTUALLY covers
        //    (lat,lon), ranked by OsmLayerRules.surfaceRoadRank.
        OsmStructureIndex.OsmStructure best=null;
        double bestDist=Double.MAX_VALUE;
        int bestRank=Integer.MIN_VALUE;

        OsmStructureIndex.OsmStructure bestSw=null;
        double bestSwDist=Double.MAX_VALUE;

        for(OsmStructureIndex.OsmStructure r:roads){
            if(r.tunnel||r.underground
                    ||r.indoorUpperLevel
                    ||isStepsWay(r))continue;
            if(buildingAbove&&!r.buildingPassage)continue;
            boolean isFoot=r.type==OsmStructureIndex
                    .StructureType.FOOTWAY
                ||r.type==OsmStructureIndex
                    .StructureType.CYCLEWAY;
            double baseFootHW=r.buildingPassage
                ?Math.max(1.5,r.explicitWidth>0
                    ?Math.min(r.explicitWidth/2.0,4.0):1.5)
                :1.0;
            double hw=isFoot
                ?baseFootHW*config.roadWidthScale
                :roadHWFor(r)*config.roadWidthScale;
            if(r.tunnelShape
                    ==TunnelShape.AVALANCHE_GALLERY)
                hw+=1.1;
            double d=r.distanceToLine(lat,lon);
            // DIAGNOSTIC (level=0 footpaths): log once per way when a column is within reach.
            if(d<=hw&&r.type==OsmStructureIndex.StructureType.FOOTWAY
                    &&r.levelTag!=null&&r.levelTag.trim().equals("0")
                    &&LEVEL0_DIAG_LOGGED.add(r.osmId)){
                LOGGER.info("[level0-diag] osmId={} d={} hw={} rank={} bestRank={} buildingAbove={} layer={} hasLayerContext={}",
                    r.osmId,d,hw,OsmLayerRules.surfaceRoadRank(r.type,r.subType,r.layer,r.hasValidLayerContext),
                    bestRank,buildingAbove,r.layer,r.hasValidLayerContext);
            }
            if(d<=hw){
                int rank=OsmLayerRules.surfaceRoadRank(
                    r.type,r.subType,
                    r.layer,r.hasValidLayerContext);
                if(rank>bestRank
                        ||(rank==bestRank&&d<bestDist)){
                    bestRank=rank;
                    bestDist=d;
                    best=r;}}
            else if(!isFoot&&!buildingAbove
                    &&hasSW(r.subType)&&d<=hw+1.5
                    &&d<bestSwDist){
                bestSwDist=d;
                bestSw=r;}}

        if(best!=null){
            activeStructure.set(best);
            if(bridgeBlocks(bx,bz,sy))return;
            if(best.type==OsmStructureIndex
                    .StructureType.FOOTWAY
                ||best.type==OsmStructureIndex
                    .StructureType.CYCLEWAY){
                placeFootway(chunk,pos,bx,bz,sy,
                    best,bridges,lat,lon);
                placeRampLip(chunk,pos,bx,bz,sy);
                return;}
            double hw=roadHWFor(best)
                *config.roadWidthScale;
            if(bestDist<=hw){
                BlockState roadOverride = OsmBlockMappingRegistry.resolveTagOverride(
                    OsmBlockMappingRegistry.ROLE_ROAD_SURFACE, best.rawTags);
                pos.set(bx,sy,bz);
                setOwned(chunk, pos,
                    roadOverride != null ? roadOverride
                        : roadSurf(best.subType, best.surface),false);
                if(best.buildingPassage
                        &&best.tunnelShape
                        !=TunnelShape.AVALANCHE_GALLERY)
                    carveBuildingPassage(
                        chunk,pos,bx,bz,sy,
                        bestDist,hw,bridges,lat,lon);
                else clearSafe(chunk,pos,bx,bz,sy,1);
                if(roadOverride==null
                        &&config.buildingDetail>=2
                        &&isMain(best.subType)
                        &&markingsExistNow()){
                    if(bestDist<0.3){
                        pos.set(bx,sy,bz);
                        setOwned(chunk, pos,
                            ROAD_MARKING_YELLOW,false);}
                    else if(Math.abs(bestDist-hw)<0.4){
                        pos.set(bx,sy,bz);
                        setOwned(chunk, pos,
                            ROAD_MARKING_WHITE,false);}}
                placeRampLip(chunk,pos,bx,bz,sy);}
            applyAvalancheGalleryIfNeeded(
                chunk,pos,bx,bz,sy,best,
                lat,lon,hw,false);
            return;}

        if(bestSw!=null){
            activeStructure.set(bestSw);
            if(bridgeBlocks(bx,bz,sy))return;
            pos.set(bx,sy,bz);
            setOwned(chunk, pos,SIDEWALK,false);
            clearSafe(chunk,pos,bx,bz,sy,1);
            placeRampLip(chunk,pos,bx,bz,sy);}}

    private void placeRailway(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> bridges,
            List<OsmStructureIndex.OsmStructure>
                allBuriedTunnels,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays,
            boolean waterAbove,
            double lat,double lon){
        if(s.indoorUpperLevel)return;
        if(s.tunnel||s.underground){
            placeUnifiedTunnel(chunk,pos,bx,bz,sy,
                waterAbove,s,lat,lon,
                allBuriedTunnels,surfaceWays,
                buildingCoversPoint(lat,lon));
            return;}
        double limit=s.tunnelShape
            ==TunnelShape.AVALANCHE_GALLERY?3.6:2.5;
        double dist=s.distanceToLine(lat,lon);
        if(dist>limit)return;
        boolean inStationShed=isOnlyInsideStationOrCanopy(lat,lon);
        if(!s.buildingPassage
                &&(inStationShed
                    ?isBlockedBySolidBuildingAt(chunk,pos,bx,bz,sy,lat,lon)
                    :(isInsideAboveGroundBuilding(lat,lon)
                        ||hasBuildingAbove(chunk,pos,bx,bz,sy))))
            return;
        if(bridgeBlocks(bx,bz,sy))return;
        if(dist<=2.5){
            pos.set(bx,sy,bz);
            setOwned(chunk, pos,ROAD_GRAVEL,false);
            if(s.buildingPassage
                    &&s.tunnelShape
                    !=TunnelShape.AVALANCHE_GALLERY)
                carveBuildingPassage(chunk,pos,bx,bz,sy,
                    dist,2.5,bridges,lat,lon);
            else if(inStationShed){
                int maxY=chunk.getMaxBuildHeight()-2;
                for(int dy=1;dy<=4&&sy+dy<=maxY;dy++){
                    pos.set(bx,sy+dy,bz);
                    if(!chunk.getBlockState(pos).isAir())
                        setOwned(chunk,pos,AIR,false);}}
            BlockState rail=dist<1.6
                ?bridgeBuilder().rail(s,bx,bz,sy,
                    activeChunkBridges.get()):null;
            if(rail!=null){
                pos.set(bx,sy+1,bz);
                setOwned(chunk, pos,rail,false);}
            else if(!s.buildingPassage)
                clearSafe(chunk,pos,bx,bz,sy,1);}
        applyAvalancheGalleryIfNeeded(
            chunk,pos,bx,bz,sy,s,lat,lon,2.5,true);}

    // ── UNIFIED 3D TUNNEL, SUBWAY & PORTAL ENGINE ─────────────

    private final java.util.concurrent.ConcurrentHashMap<Long,double[]>
        tunnelChordCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int[] NO_BUILDING_STAIR_PLAN = new int[]{Integer.MIN_VALUE};
    private final java.util.concurrent.ConcurrentHashMap<Long, int[]> buildingStairPlanCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, int[]> buildingPlanYCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    record SubwayStairPlan(
            OsmStructureIndex.OsmStructure tBot,
            OsmStructureIndex.OsmStructure tTop,
            int lowOff,
            int highOff,
            boolean startIsBot) {}
    private final java.util.concurrent.ConcurrentHashMap<Long, SubwayStairPlan> subwayStairPlanCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** Chunk-invariant cache key even for Microsoft/VIDA/Overture structures where osmId == 0L. */
    private static long structureCacheKey(OsmStructureIndex.OsmStructure s) {
        if (s == null) return 0L;
        if (s.osmId != 0L) return s.osmId;
        long h = 0xcbf29ce484222325L;
        h = (h ^ Math.round(s.minLat * 1_000_000.0)) * 0x100000001b3L;
        h = (h ^ Math.round(s.maxLat * 1_000_000.0)) * 0x100000001b3L;
        h = (h ^ Math.round(s.minLon * 1_000_000.0)) * 0x100000001b3L;
        h = (h ^ Math.round(s.maxLon * 1_000_000.0)) * 0x100000001b3L;
        h = (h ^ (s.nodes != null ? s.nodes.length : 0)) * 0x100000001b3L;
        return h == 0L ? -1L : h;
    }
    private final Set<Long> tunnelShapeLogged =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ThreadLocal<BitSet> activeColumnCarvedBore =
        new ThreadLocal<>();

    private int tunnelSortPriority(
            OsmStructureIndex.OsmStructure s){
        if(s.tunnelShape==TunnelShape.SUBWAY_STAIRS){
            double[] lb=OsmLayerRules.levelBoundsForDepth(s.layer,s.levelTag);
            int lowOff=(lb!=null&&lb[0]<0.0)
                ?undergroundLevelFloorOffset(lb[0])
                :(TunnelGeometry.BASE_DEPTH
                    +(OsmLayerRules.effectiveTunnelLevel(s.layer,s.levelTag)-1)
                        *TunnelGeometry.LEVEL_STRIDE
                    +TunnelGeometry.BORE_HEIGHT_COMPACT);
            // Deeper stairs/escalators establish their carved headroom shafts first
            return 1000+Math.max(0,200-lowOff);
        }
        int depth=tunnelCrownDepthBlocks(s);
        int typeRank=switch(s.type){
            case CANAL_TUNNEL -> 0;
            case RAILWAY      -> 1;
            case ROAD         -> 2;
            case CYCLEWAY     -> 3;
            case FOOTWAY      -> 4;
            default           -> 5;
        };
        return depth*10+typeRank;}

    private List<OsmStructureIndex.OsmStructure>
            buildOrderedBuriedTunnels(
                List<OsmStructureIndex.OsmStructure> roadTunnels,
                List<OsmStructureIndex.OsmStructure> railTunnels,
                List<OsmStructureIndex.OsmStructure> canalTunnels){
        List<OsmStructureIndex.OsmStructure> out=
            new ArrayList<>();
        if(config.roads&&roadTunnels!=null)
            out.addAll(roadTunnels);
        if(config.railways&&railTunnels!=null)
            out.addAll(railTunnels);
        if(canalTunnels!=null)
            out.addAll(canalTunnels);
        if(out.size()>1){
            out.sort(Comparator
                .comparingInt(this::tunnelSortPriority)
                .thenComparingLong(a->a.osmId));}
        return out;}

    private TunnelGeometry.ColumnWriter osmTunnelWriter(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz){
        return new TunnelGeometry.ColumnWriter(){
            @Override public void set(int y,BlockState st){
                pos.set(bx,y,bz);
                setOwned(chunk,pos,st,false);}
            @Override public BlockState get(int y){
                pos.set(bx,y,bz);
                return chunk.getBlockState(pos);}
            @Override public int minY(){
                return chunk.getMinBuildHeight();}
            @Override public int maxY(){
                return chunk.getMaxBuildHeight();}
            @Override public void markOpenBore(int y){
                BitSet bs=activeColumnCarvedBore.get();
                int idx=y-chunk.getMinBuildHeight();
                if(bs!=null&&idx>=0)bs.set(idx);}
            @Override public boolean isCarvedBore(int y){
                BitSet bs=activeColumnCarvedBore.get();
                int idx=y-chunk.getMinBuildHeight();
                return bs!=null&&idx>=0&&bs.get(idx);}};
    }

    /** Cached [startDemY, endDemY, totalLengthM] per tunnel way. */
    private double[] tunnelChordProfile(
            OsmStructureIndex.OsmStructure s){
        long key=structureCacheKey(s);
        double[] c=key!=0L?tunnelChordCache.get(key):null;
        if(c!=null)return c;
        OsmStructureIndex.OsmNode n0=s.startNode();
        OsmStructureIndex.OsmNode n1=s.endNode();
        double e0=n0!=null&&tdf!=null
            ?tdf.getElevationInterpolated(n0.lat,n0.lon):0.0;
        double e1=n1!=null&&tdf!=null
            ?tdf.getElevationInterpolated(n1.lat,n1.lon):e0;
        boolean warmDem=tdf!=null&&e0>-49.5&&e1>-49.5;
        int y0=n0!=null&&tdf!=null
            ?TerraDensityFunctions.elevMetersToSurfaceY(
                e0>-49.5?e0:(e1>-49.5?e1:0.0),true)
            :64;
        int y1=n1!=null&&tdf!=null
            ?TerraDensityFunctions.elevMetersToSurfaceY(
                e1>-49.5?e1:(e0>-49.5?e0:0.0),true)
            :y0;
        double len=bridgeTotalLength(s);
        double[] res=new double[]{y0,y1,len};
        if(key!=0L&&warmDem)tunnelChordCache.put(key,res);
        return res;}

    private static TunnelShape resolvedTunnelShape(
            OsmStructureIndex.OsmStructure t){
        if(t.tunnelShape!=null
                &&t.tunnelShape!=TunnelShape.NONE)
            return t.tunnelShape;
        return t.type==OsmStructureIndex
                .StructureType.RAILWAY
            ?TunnelShape.SUBWAY_TUBE
            :TunnelShape.ARCHED_ROAD;}

    private static int tunnelCrownDepthBlocks(
            OsmStructureIndex.OsmStructure t){
        TunnelShape ts=resolvedTunnelShape(t);
        int boreH=TunnelGeometry.boreHeightFor(ts);
        double[] lb=OsmLayerRules.levelBoundsForDepth(t.layer,t.levelTag);
        if(ts==TunnelShape.PEDESTRIAN_SUBWAY
                &&lb!=null&&lb[1]<0.0){
            int floorOff=undergroundLevelFloorOffset(lb[0]);
            return Math.max(3, floorOff-boreH);
        }
        int effLvl=OsmLayerRules.effectiveTunnelLevel(
            t.layer,t.levelTag);
        if(t.type==OsmStructureIndex.StructureType.RAILWAY
                &&lb!=null&&lb[0]<0.0){
            int fromLvl=Math.min(OsmLayerRules.MAX_LAYER,Math.max(1,
                (int)Math.ceil(-lb[0])));
            effLvl=Math.max(effLvl,fromLvl);
        }
        return TunnelGeometry.BASE_DEPTH
            +(effLvl-1)*TunnelGeometry.LEVEL_STRIDE;}

    /**
     * True for one and the same map node. The floors of a station lie above one another, so two nodes
     * in the same place are different when both have an ID; without IDs the place has to do.
     */
    private static boolean sameNode(
            OsmStructureIndex.OsmNode a,
            OsmStructureIndex.OsmNode b,double eps){
        if(a.nodeId!=0L&&b.nodeId!=0L)
            return a.nodeId==b.nodeId;
        return Math.abs(a.lat-b.lat)<eps
            &&Math.abs(a.lon-b.lon)<eps;}

    /** True when {@code n} is one of {@code t}'s own map nodes, so the map says they are joined. */
    private static boolean sharesNode(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure t){
        if(n==null||t==null||t.nodes==null)return false;
        for(OsmStructureIndex.OsmNode tn:t.nodes)
            if(sameNode(tn,n,5e-6))return true;
        return false;}

    /**
     * True at the lower end of a stair (by its {@code incline}) when a path without underground tags
     * leads on from there into {@code t}: the map joins the stair to the passage through that path.
     */
    private static boolean leadsOnInto(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure stair,
            OsmStructureIndex.OsmStructure t,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays){
        String incline=stair.inclineTag==null?""
            :stair.inclineTag.trim();
        boolean lowerEnd="up".equalsIgnoreCase(incline)
                &&n==stair.startNode()
            ||"down".equalsIgnoreCase(incline)
                &&n==stair.endNode();
        if(!lowerEnd||surfaceWays==null)return false;
        for(OsmStructureIndex.OsmStructure w:surfaceWays){
            if(w.osmId==stair.osmId||isStepsWay(w)
                    ||w.type!=OsmStructureIndex
                        .StructureType.FOOTWAY
                    ||!sharesNode(n,w))continue;
            for(OsmStructureIndex.OsmNode wn:w.nodes)
                if(sharesNode(wn,t))return true;}
        return false;}

    /**
     * Buried ways that a stair end leads to: those it shares a map node with. Without any, a passage
     * it ends in counts too, but not one that lies under a street the end is joined to, unless the
     * street path leads on into it, and never a railway, which only passes below.
     */
    private List<OsmStructureIndex.OsmStructure>
            stairEndWays(
                OsmStructureIndex.OsmNode n,
                OsmStructureIndex.OsmStructure self,
                boolean atSurface,
                List<OsmStructureIndex.OsmStructure>
                    allBuriedTunnels,
                List<OsmStructureIndex.OsmStructure>
                    surfaceWays){
        List<OsmStructureIndex.OsmStructure> joined=
            new ArrayList<>(),near=new ArrayList<>();
        for(OsmStructureIndex.OsmStructure t:
                endpointAllConnectedTunnels(
                    n,self,allBuriedTunnels)){
            if(sharesNode(n,t))joined.add(t);
            else if(t.type!=OsmStructureIndex
                        .StructureType.RAILWAY
                    &&(!atSurface||leadsOnInto(
                        n,self,t,surfaceWays)))near.add(t);}
        return joined.isEmpty()?near:joined;}

    /** Floor of a stair by its own tags alone: {@code layer} first, else the deepest {@code level}. */
    private static int stairOwnFloor(
            OsmStructureIndex.OsmStructure s){
        double[] lb=OsmLayerRules.levelBoundsForDepth(
            s.layer,s.levelTag);
        return lb!=null&&lb[0]<0.0
            ?undergroundLevelFloorOffset(lb[0])
            :TunnelGeometry.BASE_DEPTH
                +(OsmLayerRules.effectiveTunnelLevel(
                    s.layer,s.levelTag)-1)
                    *TunnelGeometry.LEVEL_STRIDE
                +TunnelGeometry.boreHeightFor(
                    TunnelShape.PEDESTRIAN_SUBWAY);}

    /**
     * Floor of a stair end that joins no passage. On a landing it meets the next flight, at the
     * shallowest floor of the flights there. Otherwise it is out on the street, unless its own
     * {@code level} says that this end is below ground: the stair's range without the floor of the
     * way {@code joined} at its other end, which is again its {@code layer} first.
     */
    private static int looseStairFloor(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure self,
            OsmStructureIndex.OsmStructure joined,
            List<OsmStructureIndex.OsmStructure>
                allBuriedTunnels){
        int own=stairOwnFloor(self),landing=-1;
        for(OsmStructureIndex.OsmStructure t:
                allBuriedTunnels){
            if(t.osmId==self.osmId
                    ||t.tunnelShape!=TunnelShape.SUBWAY_STAIRS
                    ||!sharesNode(n,t))continue;
            landing=Math.min(landing<0?own:landing,
                stairOwnFloor(t));}
        if(landing>=0)return landing;
        double[] lv=OsmLayerRules.parseLevelBounds(
            self.levelTag);
        if(lv==null)return 0;
        double[] at=joined==null?null:joined.layer<=-1
            ?new double[]{joined.layer,joined.layer}
            :OsmLayerRules.parseLevelBounds(joined.levelTag);
        double end=at!=null&&lv[1]>lv[0]
                &&Math.abs(at[1]-lv[1])<0.01
            ?lv[0]:lv[1];
        return end<0.0?own:0;}

    /** The way in {@code ways} whose floor is nearest to {@code floorOff}; the shallower one on a tie. */
    private static OsmStructureIndex.OsmStructure
            nearestFloor(
                List<OsmStructureIndex.OsmStructure> ways,
                int floorOff){
        OsmStructureIndex.OsmStructure best=null;
        for(OsmStructureIndex.OsmStructure t:ways){
            if(best==null){best=t;continue;}
            int a=tunnelFloorOffsetFor(t),
                b=tunnelFloorOffsetFor(best);
            int d=Math.abs(a-floorOff)-Math.abs(b-floorOff);
            if(d<0||(d==0&&a<b))best=t;}
        return best;}

    private boolean endpointTouchesTunnel(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure t){
        final double EPS=5e-6;
        final double degPad=0.00006; // ~6.5 m fast bbox guard
        if(n.lat<t.minLat-degPad||n.lat>t.maxLat+degPad
            ||n.lon<t.minLon-degPad||n.lon>t.maxLon+degPad)
            return false;
        for(OsmStructureIndex.OsmNode tn:t.nodes)
            if(Math.abs(tn.lat-n.lat)<EPS
                    &&Math.abs(tn.lon-n.lon)<EPS)
                return true;
        return t.distanceToLine(n.lat,n.lon)
            <=tunnelInnerHalfWidth(t)+0.65;}

    private OsmStructureIndex.OsmStructure
            endpointConnectedTunnel(
                OsmStructureIndex.OsmNode n,
                OsmStructureIndex.OsmStructure self,
                List<OsmStructureIndex.OsmStructure>
                    allBuriedTunnels){
        if(n==null||allBuriedTunnels==null)return null;
        OsmStructureIndex.OsmStructure bestT=null;
        int bestDepth=Integer.MAX_VALUE;
        for(OsmStructureIndex.OsmStructure t:
                allBuriedTunnels){
            if(t.osmId==self.osmId)continue;
            if(t.tunnelShape==TunnelShape.SUBWAY_STAIRS)
                continue;
            if(endpointTouchesTunnel(n,t)){
                int d=tunnelCrownDepthBlocks(t);
                if(d<bestDepth){
                    bestDepth=d;
                    bestT=t;}}}
        return bestT;}

    private List<OsmStructureIndex.OsmStructure>
            endpointAllConnectedTunnels(
                OsmStructureIndex.OsmNode n,
                OsmStructureIndex.OsmStructure self,
                List<OsmStructureIndex.OsmStructure>
                    allBuriedTunnels){
        List<OsmStructureIndex.OsmStructure> res=
            new ArrayList<>();
        if(n==null||allBuriedTunnels==null)return res;
        for(OsmStructureIndex.OsmStructure t:
                allBuriedTunnels){
            if(t.osmId==self.osmId)continue;
            if(t.tunnelShape==TunnelShape.SUBWAY_STAIRS)
                continue;
            if(endpointTouchesTunnel(n,t))
                res.add(t);}
        return res;}

    private int endpointTunnelDepth(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure self,
            List<OsmStructureIndex.OsmStructure>
                allBuriedTunnels){
        OsmStructureIndex.OsmStructure t=
            endpointConnectedTunnel(
                n,self,allBuriedTunnels);
        if(t==null)return -1;
        return tunnelCrownDepthBlocks(t);}

    /** Blocks from ground down to this tunnel's floor. World Studio's preview uses it too. */
    static int tunnelFloorOffsetFor(
            OsmStructureIndex.OsmStructure t){
        TunnelShape ts=resolvedTunnelShape(t);
        return tunnelCrownDepthBlocks(t)
            +TunnelGeometry.boreHeightFor(ts);}

    private static int undergroundLevelFloorOffset(
            double osmLevel){
        if(osmLevel>=0.0)return 0;
        double clamped=Math.max(OsmLayerRules.MIN_LAYER-0.5,osmLevel);
        int lvl1Floor=TunnelGeometry.BASE_DEPTH
            +TunnelGeometry.BORE_HEIGHT_COMPACT; // 12
        if(clamped>-1.0)
            return Math.max(3,
                (int)Math.round(-clamped*lvl1Floor));
        return lvl1Floor+(int)Math.round(
            (-clamped-1.0)*TunnelGeometry.LEVEL_STRIDE);}

    /** Buried way that the unified tunnel pass builds. Rooms, platforms and walls below ground are not built. */
    static boolean isTunnelWay(
            OsmStructureIndex.OsmStructure s){
        return switch(s.type){
            case CANAL_TUNNEL -> true;
            case ROAD,FOOTWAY,CYCLEWAY,RAILWAY ->
                s.tunnel||s.underground;
            default -> false;
        };}

    static boolean isStepsWay(
            OsmStructureIndex.OsmStructure s){
        return s!=null&&s.subType!=null
            &&"steps".equalsIgnoreCase(s.subType.trim());}

    private OsmStructureIndex.OsmStructure
            asPromotedSubwayStairs(
                OsmStructureIndex.OsmStructure s){
        OsmStructureIndex.OsmStructure copy=
            new OsmStructureIndex.OsmStructure(
                s.type,s.subType,s.name,s.nodes,
                s.isArea,s.osmId,s.material,s.levels,
                s.height,s.roofShape,s.roofMaterial,
                s.surface,s.lanes,s.isOneWay,
                s.minHeight,s.roofHeight,
                s.roofDirection,s.colour,s.roofColour,
                s.isPart,s.parentOsmId,s.layer,
                true,s.isRailBridge,s.bridgeStructure,
                s.startYear,s.endYear);
        copy.innerRings=s.innerRings;
        copy.explicitWidth=s.explicitWidth;
        copy.underground=true;
        copy.buildingPassage=false;
        copy.hasValidLayerContext=true;
        copy.indoorUpperLevel=false;
        copy.tunnelShape=TunnelShape.SUBWAY_STAIRS;
        copy.levelTag=s.levelTag;
        copy.inclineTag=s.inclineTag;
        copy.escalator=s.escalator;
        copy.handrailMode=s.handrailMode;
        return copy;}

    private static boolean hasWay(
            List<OsmStructureIndex.OsmStructure> ways,
            long osmId){
        for(OsmStructureIndex.OsmStructure w:ways)
            if(w.osmId==osmId)return true;
        return false;}

    /**
     * True when this end of a stair without underground tags goes down: it is joined to a buried
     * path, ends inside one and joins nothing on the street, or a street path leads on from it into
     * the passage. A tunnel that only runs below a street stair does not count.
     */
    private boolean leadsBelow(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure stair,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays,
            List<OsmStructureIndex.OsmStructure>
                allBuried){
        return endpointConnectedTunnel(
                n,stair,allBuried)!=null
            &&!stairEndWays(n,stair,
                touchesMatchingSurfaceWay(
                    n,stair,surfaceWays),
                allBuried,surfaceWays).isEmpty();}

    void promoteUntaggedTunnelEntranceStairs(
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> surfaceWays,
            List<OsmStructureIndex.OsmStructure> stepWays,
            List<OsmStructureIndex.OsmStructure> roadTunnels,
            List<OsmStructureIndex.OsmStructure> allBuried){
        if(allBuried.isEmpty()||roads.isEmpty())return;
        List<OsmStructureIndex.OsmStructure> toPromote=
            null;
        for(OsmStructureIndex.OsmStructure r:roads){
            if(!isStepsWay(r)||r.tunnel||r.underground)
                continue;
            if(leadsBelow(r.startNode(),r,
                    surfaceWays,allBuried)
                ||leadsBelow(r.endNode(),r,
                    surfaceWays,allBuried)){
                if(toPromote==null)
                    toPromote=new ArrayList<>();
                toPromote.add(r);}}
        if(toPromote==null)return;
        for(OsmStructureIndex.OsmStructure r:toPromote){
            roads.remove(r);
            surfaceWays.remove(r);
            if(stepWays!=null)stepWays.remove(r);
            OsmStructureIndex.OsmStructure prom=
                asPromotedSubwayStairs(r);
            if(roadTunnels!=null)roadTunnels.add(prom);
            allBuried.add(prom);}}

    private boolean touchesMatchingSurfaceWay(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure self,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays){
        if(n==null||surfaceWays==null)return false;
        boolean selfRail=self.type==OsmStructureIndex
            .StructureType.RAILWAY;
        boolean selfFoot=self.type==OsmStructureIndex
                .StructureType.FOOTWAY
            ||self.type==OsmStructureIndex
                .StructureType.CYCLEWAY;
        final double EPS=4e-6;
        for(OsmStructureIndex.OsmStructure w:surfaceWays){
            if(w.osmId==self.osmId
                    ||w.tunnel||w.underground)continue;
            if(selfRail){
                boolean ok=w.type==OsmStructureIndex
                        .StructureType.RAILWAY
                    ||(w.type==OsmStructureIndex
                        .StructureType.BRIDGE
                        &&w.isRailBridge);
                if(!ok)continue;
            }else if(!selfFoot){
                boolean ok=w.type==OsmStructureIndex
                        .StructureType.ROAD
                    ||(w.type==OsmStructureIndex
                        .StructureType.BRIDGE
                        &&!w.isRailBridge);
                if(!ok)continue;
            }else{
                boolean ok=w.type==OsmStructureIndex
                        .StructureType.FOOTWAY
                    ||w.type==OsmStructureIndex
                        .StructureType.CYCLEWAY
                    ||w.type==OsmStructureIndex
                        .StructureType.ROAD;
                if(!ok)continue;
            }
            if(n.lat<w.minLat-EPS||n.lat>w.maxLat+EPS
                ||n.lon<w.minLon-EPS||n.lon>w.maxLon+EPS)
                continue;
            for(OsmStructureIndex.OsmNode wn:w.nodes)
                if(sameNode(wn,n,EPS))
                    return true;}
        return false;}

    private double tunnelInnerHalfWidth(
            OsmStructureIndex.OsmStructure s){
        if(s.type==OsmStructureIndex
                .StructureType.CANAL_TUNNEL)
            return s.explicitWidth>0
                ?Math.max(2.2,Math.min(
                    s.explicitWidth/2.0,6.0))
                :3.0;
        if(s.type==OsmStructureIndex
                .StructureType.RAILWAY)
            return s.tunnelShape==TunnelShape.SUBWAY_TUBE
                ?2.8:3.0;
        if(s.type==OsmStructureIndex
                .StructureType.FOOTWAY
            ||s.type==OsmStructureIndex
                .StructureType.CYCLEWAY){
            double def=s.tunnelShape
                ==TunnelShape.SUBWAY_STAIRS?1.4:1.8;
            return Math.max(1.3,
                (s.explicitWidth>0
                    ?Math.min(s.explicitWidth/2.0,4.5)
                    :def)*config.roadWidthScale);}
        return Math.max(2.5,Math.min(
            roadHWFor(s)*config.roadWidthScale,8.0));}

    /**
     * Places one column of any underground tunnel, subway tube, canal tunnel,
     * portal approach ramp, or sloped subway entrance staircase.
     *
     * @return true when this column carved an open-to-sky portal ramp or
     *         stairwell mouth (so later surface road/park passes skip it).
     */
    private boolean placeUnifiedTunnel(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,
            int tunnelSurfY,
            boolean waterAbove,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure>
                allBuriedTunnels,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays,
            boolean buildingAbove){
        TunnelShape shape=s.tunnelShape!=null
            &&s.tunnelShape!=TunnelShape.NONE
            ?s.tunnelShape
            :(s.type==OsmStructureIndex
                .StructureType.RAILWAY
                ?TunnelShape.SUBWAY_TUBE
                :TunnelShape.ARCHED_ROAD);
        double innerHW=tunnelInnerHalfWidth(s);
        double collar=TunnelGeometry
            .wallCollarWidthFor(waterAbove
                &&shape!=TunnelShape.CANAL_TUNNEL
                ?TunnelShape.UNDERWATER_TUBE:shape);

        if(shape==TunnelShape.SUBWAY_STAIRS){
            return placeSubwayStairsWay(
                chunk,pos,bx,bz,tunnelSurfY,waterAbove,
                s,innerHW,collar,lat,lon,
                allBuriedTunnels,surfaceWays);
        }

        double dist=s.distanceToLine(lat,lon);
        if(dist>innerHW+collar+0.15)return false;

        double[] chord=tunnelChordProfile(s);
        double totalLen=chord[2];
        double dfnStart=distAlongLine(lat,lon,s,true);
        double dfnEnd=distAlongLine(lat,lon,s,false);
        double frac=totalLen>0.01
            ?Math.max(0.0,Math.min(1.0,
                dfnStart/totalLen)):0.5;
        int chordY=(int)Math.round(
            chord[0]+(chord[1]-chord[0])*frac);
        int refSurfY=TunnelGeometry
            .computeReferenceSurfaceY(
                tunnelSurfY,chordY);

        int effLevel=OsmLayerRules.effectiveTunnelLevel(
            s.layer,s.levelTag);
        int baseDepth=tunnelCrownDepthBlocks(s);

        if(s.osmId!=0&&tunnelShapeLogged.add(s.osmId))
            LOGGER.info("TUNNEL SHAPE: {} '{}' -> {} "
                +"(layer={}, level={}, effLvl={}, "
                +"depth={}b, len={}m)",
                s.osmId,s.name!=null?s.name:"?",
                shape,s.layer,s.levelTag,effLevel,
                baseDepth,(int)Math.round(totalLen));

        int aStart=endpointTunnelDepth(
            s.startNode(),s,allBuriedTunnels);
        int aEnd=endpointTunnelDepth(
            s.endNode(),s,allBuriedTunnels);
        int axial=(int)Math.round(dfnStart);

        // Depth interpolation on underground branch connectors
        int localDepth=baseDepth;
        if(s.layer==0&&s.levelTag==null
                &&aStart>0&&aEnd>0&&aStart!=aEnd){
            localDepth=(int)Math.round(
                aStart+(aEnd-aStart)*frac);
        }

        // Surface portal ramp at genuine dry-land portals
        int portalRise=0;
        boolean allowOpenPortal=false;
        // An open mouth is a headwall standing ON the surface. A short passage that never says
        // how deep it runs (tunnel=yes with no layer, no level, no location=underground - e.g.
        // way/980220977, a Copenhagen footway under a street) must be layer 0, i.e. buried:
        // with a mouth it poked one block up through the street, which is the reported
        // "still renders above ground". Such a passage keeps its bore and gets no headwall.
        boolean shortUntaggedPassage = !hasOwnVerticalContext(s)
            && totalLen<AT_GRADE_PASSAGE_PORTAL_MIN_LEN;
        if(!waterAbove&&totalLen>=18.0
                &&!buildingAbove
                &&shape!=TunnelShape.CANAL_TUNNEL
                &&!shortUntaggedPassage){
            boolean pStart=aStart<0
                &&touchesMatchingSurfaceWay(
                    s.startNode(),s,surfaceWays);
            boolean pEnd=aEnd<0
                &&touchesMatchingSurfaceWay(
                    s.endNode(),s,surfaceWays);
            if(pStart||pEnd){
                double dPortal=Math.min(
                    pStart?dfnStart:Double.MAX_VALUE,
                    pEnd?dfnEnd:Double.MAX_VALUE);
                int boreH=TunnelGeometry
                    .boreHeightFor(shape);
                int totalClimb=localDepth+boreH;
                double rampLenM=Math.min(
                    Math.max(totalLen*0.42,8.0),
                    totalClimb*2.0);
                if(dPortal<rampLenM){
                    portalRise=(int)Math.round(
                        totalClimb
                        *(1.0-dPortal/rampLenM));
                    allowOpenPortal=true;}}}

        int tTopY=refSurfY-localDepth+portalRise;
        if(!allowOpenPortal){
            tTopY=applyCrossLayerClearance(
                tTopY,localDepth,s,lat,lon,
                tunnelSurfY,allBuriedTunnels);
        }
        boolean isRail=s.type==OsmStructureIndex
            .StructureType.RAILWAY;
        boolean isCycle=s.type==OsmStructureIndex
            .StructureType.CYCLEWAY;
        boolean isFoot=s.type==OsmStructureIndex
                .StructureType.FOOTWAY
            ||isCycle;
        BlockState roadFloor=isFoot?STONE_BRICK
            :roadSurf(s.subType,s.surface);
        boolean drawMarkings=!isRail&&!isFoot
            &&config.buildingDetail>=2
            &&isMain(s.subType)
            &&markingsExistNow();
        double signedDist=
            signedDistanceToNearestSegmentMeters(
                s,lat,lon);

        TunnelGeometry.placeBuriedOrPortalColumn(
            osmTunnelWriter(chunk,pos,bx,bz),
            shape,isRail,isCycle,dist,signedDist,
            innerHW,axial,refSurfY,tTopY,
            waterAbove,allowOpenPortal,
            roadFloor,drawMarkings);

        return allowOpenPortal&&!waterAbove
            &&tTopY>=refSurfY-2&&dist<=innerHW+1.2;}

    /**
     * Smooth 1-Lipschitz cross-layer clearance at crossings (e.g. Ulmbergtunnel
     * {@code layer=-2} passing beneath a {@code layer=-1} hillside walkway whose
     * independent portal {@code chordY} sits higher on the slope): ensures a deeper
     * layer's crown stays at least 2 blocks beneath any shallower layer's floor,
     * ramping smoothly at <= 1 block per horizontal meter away from the crossing.
     */
    private int applyCrossLayerClearance(
            int tTopY,
            int selfDepthBlocks,
            OsmStructureIndex.OsmStructure self,
            double lat,double lon,
            int tunnelSurfY,
            List<OsmStructureIndex.OsmStructure>
                allBuriedTunnels){
        if(selfDepthBlocks<=TunnelGeometry.BASE_DEPTH
                ||allBuriedTunnels==null
                ||allBuriedTunnels.isEmpty())
            return tTopY;
        final double degPad=0.00035; // ~38m fast bbox reject
        final double rampMeters=8.0;
        int clampedTop=tTopY;
        for(OsmStructureIndex.OsmStructure other
                :allBuriedTunnels){
            if(other==self||other.tunnelShape
                    ==TunnelShape.SUBWAY_STAIRS)
                continue;
            int oDepth=tunnelCrownDepthBlocks(other);
            // Less than one floor apart (level=-5.8 beside -6): one cannot pass over the
            // other, so both stay at the depth of their own tags.
            if(selfDepthBlocks-oDepth
                    <TunnelGeometry.LEVEL_STRIDE)continue;
            if(lat<other.minLat-degPad
                    ||lat>other.maxLat+degPad
                    ||lon<other.minLon-degPad
                    ||lon>other.maxLon+degPad)
                continue;
            double otherOuter=
                tunnelInnerHalfWidth(other)+1.25;
            double dOther=other.distanceToLine(lat,lon);
            double gapM=Math.max(0.0,dOther-otherOuter);
            if(gapM>rampMeters)continue;

            TunnelShape oShape=resolvedTunnelShape(other);
            double[] oChord=tunnelChordProfile(other);
            double oLen=oChord[2];
            double oDfn=distAlongLine(
                lat,lon,other,true);
            double oFrac=oLen>0.01
                ?Math.max(0.0,Math.min(1.0,oDfn/oLen))
                :0.5;
            int oChordY=(int)Math.round(
                oChord[0]+(oChord[1]-oChord[0])*oFrac);
            int oRefY=TunnelGeometry
                .computeReferenceSurfaceY(
                    tunnelSurfY,oChordY);
            int oTopY=Math.min(
                oRefY-2,oRefY-oDepth);
            int oFloorY=oTopY
                -TunnelGeometry.boreHeightFor(oShape);

            clampedTop=clampCrossLayerCrownY(
                clampedTop,oFloorY,gapM);}
        return clampedTop;}

    /**
     * Pure 1-Lipschitz clearance clamp: keeps a deeper tunnel's crown at least
     * 2 blocks below a shallower tunnel's floor ({@code shallowerFloorY - 2}),
     * relaxing smoothly at 1 block per horizontal meter away from the crossing.
     */
    public static int clampCrossLayerCrownY(
            int tTopY,int shallowerFloorY,double gapMeters){
        if(gapMeters>8.0)return tTopY;
        int maxAllowed=(shallowerFloorY-2)
            +(int)Math.floor(Math.max(0.0,gapMeters));
        return Math.min(tTopY,maxAllowed);}

    private void placeBuriedTunnelsSingleColumn(
            LevelChunk chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            boolean waterCol,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure>
                allBuriedTunnels,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays){
        List<OsmStructureIndex.OsmStructure> enabled=
            new ArrayList<>();
        for(OsmStructureIndex.OsmStructure t
                :allBuriedTunnels){
            if(t.type==OsmStructureIndex
                    .StructureType.RAILWAY){
                if(config.railways)enabled.add(t);
            }else if(t.type==OsmStructureIndex
                    .StructureType.CANAL_TUNNEL){
                enabled.add(t);
            }else if(config.roads){
                enabled.add(t);}}
        if(enabled.isEmpty())return;
        if(enabled.size()>1){
            enabled.sort(Comparator
                .comparingInt(this::tunnelSortPriority)
                .thenComparingLong(a->a.osmId));}
        int datumY=smoothedSingleTunnelDatumY(
            chunk,pos,bx,bz,surfaceY);
        BitSet colCarved=new BitSet(512);
        activeColumnCarvedBore.set(colCarved);
        try{
            for(OsmStructureIndex.OsmStructure t:enabled){
                activeStructure.set(t);
                placeUnifiedTunnel(chunk,pos,bx,bz,
                    datumY,waterCol,t,lat,lon,
                    allBuriedTunnels,surfaceWays,
                    buildingCoversPoint(lat,lon));}
        }finally{
            activeColumnCarvedBore.remove();}}

    // ================================================================
    // SINGLE BLOCK API
    // ================================================================

    /**
     * Canonical pass ordering for live single-block / async structure placement
     * (StructureTickHandler), matching generateStructuresFromList pass precedence:
     *  0: Piers & Bridges
     *  1: Buried Tunnels
     *  2: Building outer hulls
     *  3: Building parts sorted ascending by (minHeightBlocks, totalTopBlocks, osmId)
     *  4: Surface Roads, Footways & Cycleways
     *  5: Surface Railways
     *  6: Ground-cover areas (parks, gardens, parking, forests, meadows, runways)
     *  7: Built basins, landmarks, platforms & barriers (pools, fountains/monuments/statues, walls, fences)
     *  8: Trees & Tree rows
     *  9: Street lamps & Node furniture (switches, benches, bus stops, bollards)
     */
    public void sortStructuresForPlacement(List<OsmStructureIndex.OsmStructure> list) {
        if (list == null || list.size() <= 1) return;
        list.sort(Comparator
            .comparingInt(OsmStructureGenerator::singleBlockPassRank)
            .thenComparingInt((OsmStructureIndex.OsmStructure s) ->
                s.type == OsmStructureIndex.StructureType.BUILDING_PART
                    ? s.minHeightBlocks() : 0)
            .thenComparingInt((OsmStructureIndex.OsmStructure s) ->
                s.type == OsmStructureIndex.StructureType.BUILDING_PART
                    ? (resolveWallHeight(s) + s.roofHeightBlocks()) : 0)
            .thenComparingLong(s -> s.osmId));
    }

    private static int singleBlockPassRank(OsmStructureIndex.OsmStructure s) {
        if (s.tunnel || s.underground
                || s.type == OsmStructureIndex.StructureType.CANAL_TUNNEL) {
            return 1;
        }
        return switch (s.type) {
            case PIER, BRIDGE -> 0;
            case BUILDING -> 2;
            case BUILDING_PART -> 3;
            case ROAD, FOOTWAY, CYCLEWAY -> 4;
            case RAILWAY -> 5;
            case GARDEN, PARK, FARMLAND, FOREST, MEADOW, PARKING,
                 SAND, ROCK, RUNWAY, APRON -> 6;
            case POOL, TOWER, PLATFORM, WALL, FENCE, BARRIER, HEDGE, PYLON -> 7;
            case TREE_ROW, TREE -> 8;
            case STREET_LAMP, NODE_FEATURE -> 9;
            default -> 7;
        };
    }

    /**
     * A placement list split by use. Built once per batch: splitting the list again
     * for every column would repeat the stair and tunnel search thousands of times.
     */
    static final class Split {
        final List<OsmStructureIndex.OsmStructure>
            roads=new ArrayList<>(),
            bridges=new ArrayList<>(),
            railways=new ArrayList<>(),
            allBuriedTunnels=new ArrayList<>(),
            surfaceWays=new ArrayList<>(),
            aboveGroundBuildings=new ArrayList<>();
    }

    Split split(List<OsmStructureIndex.OsmStructure> allStructures){
        Split out=new Split();
        List<OsmStructureIndex.OsmStructure>
            roads=out.roads,bridges=out.bridges,
            railways=out.railways,
            allBuriedTunnels=out.allBuriedTunnels,
            surfaceWays=out.surfaceWays,
            aboveGroundBuildings=out.aboveGroundBuildings;
        for(OsmStructureIndex.OsmStructure r:
                allStructures)
            switch(r.type){
                case ROAD,FOOTWAY,CYCLEWAY->{
                    if(r.indoorUpperLevel)break;
                    if(r.tunnel||r.underground)
                        allBuriedTunnels.add(r);
                    else{
                        roads.add(r);
                        surfaceWays.add(r);}}
                case BRIDGE->{
                    bridges.add(r);
                    surfaceWays.add(r);}
                case RAILWAY->{
                    if(r.indoorUpperLevel)break;
                    if(r.tunnel||r.underground)
                        allBuriedTunnels.add(r);
                    else{
                        railways.add(r);
                        surfaceWays.add(r);}}
                case CANAL_TUNNEL->
                    allBuriedTunnels.add(r);
                case BUILDING,BUILDING_PART->{
                    if(!r.underground)
                        aboveGroundBuildings.add(r);}
                default->{}
            }
        promoteUntaggedTunnelEntranceStairs(
            roads,surfaceWays,null,null,
            allBuriedTunnels);
        return out;}

    public void placeSingleBlock(LevelChunk chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure>
            allStructures){
        placeSingleBlock(chunk,pos,bx,bz,surfaceY,
            s,lat,lon,split(allStructures));}

    void placeSingleBlock(LevelChunk chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            Split all){
        // Never draw an unbuilt underground feature on the street above it.
        if(s.underground&&!isTunnelWay(s))return;
        activeStructure.set(s);
        int groundY=findSolidGround(chunk,pos,
            bx,bz,surfaceY);
        int bridgeY=findWaterSurface(chunk,pos,
            bx,bz,Math.max(surfaceY,groundY));
        boolean waterCol=bridgeY>groundY;
        List<OsmStructureIndex.OsmStructure>
            roads=all.roads,
            bridges=all.bridges,
            railways=all.railways,
            allBuriedTunnels=all.allBuriedTunnels,
            surfaceWays=all.surfaceWays,
            aboveGroundBuildings=all.aboveGroundBuildings;
        activeChunkBuildings.set(aboveGroundBuildings);
        activeChunkRailways.set(railways);
        // Which buildings stand clear of the street (see standsAboveStreet).
        activeStreetBridges.set(bridges);
        activeRaisedOffsets.get().clear();
        try{
        int rampY=rampY(bx,bz,groundY);
        if(coveredByBridge(s,bx,bz,rampY))return;
        OsmBridgeBuilder.Chunk nearBridges=activeChunkBridges.get();
        if(nearBridges!=null&&nearBridges.owns(s))return;
        switch(s.type){
            case BUILDING->{
                boolean hasCoveringPart=false;
                for(OsmStructureIndex.OsmStructure bp
                        :aboveGroundBuildings){
                    if(bp.type==OsmStructureIndex
                            .StructureType.BUILDING_PART
                            &&!(s.height>0&&bp.minHeight>=s.height)
                            &&bp.containsPoint(lat,lon)){
                        hasCoveringPart=true;break;}}
                // a pier looks like a wall that already stands here
                OsmBridgeBuilder.Chunk spans=activeChunkBridges.get();
                boolean pier=spans!=null&&spans.underside(bx&15,bz&15)!=Integer.MAX_VALUE;
                if(config.buildings
                        &&!hasCoveringPart
                        &&fitsUnderBridge(s,bx,bz,groundY)
                        &&(pier||!hasBuildingAbove(chunk,pos,
                            bx,bz,groundY))
                        &&placeBuilding(chunk,pos,bx,bz,
                            groundY,s,lat,lon,roads,
                            bridges))
                    joinBridge(chunk,pos,bx,bz,groundY,s);}
            case BUILDING_PART->{
                boolean hasGroundPartOrHull=false;
                if(s.minHeightBlocks()>0){
                    for(OsmStructureIndex.OsmStructure other
                            :aboveGroundBuildings){
                        if(other==s)continue;
                        if(other.minHeightBlocks()==0
                                &&other.containsPoint(lat,lon)){
                            hasGroundPartOrHull=true;break;}}}
                if(config.buildings
                        &&fitsUnderBridge(s,bx,bz,groundY)
                        &&placeBuildingPart(chunk,pos,bx,bz,
                            groundY,s,lat,lon,roads,
                            bridges,hasGroundPartOrHull))
                    joinBridge(chunk,pos,bx,bz,groundY,s);}
            case BRIDGE->{
                // all bridges of the column at once, from the whole list
                OsmBridgeBuilder.Chunk spans=activeChunkBridges.get();
                if(config.bridges&&spans!=null&&spans.any())
                    placeBridges(chunk,pos,spans,bx,bz,groundY,5);}
            case ROAD->{
                if(config.roads&&!s.indoorUpperLevel){
                    if(s.tunnel||s.underground)
                        placeBuriedTunnelsSingleColumn(
                            chunk,pos,bx,bz,surfaceY,
                            waterCol,lat,lon,
                            allBuriedTunnels,surfaceWays);
                    else if(!waterCol)
                        placeRoadNearest(chunk,
                            pos,bx,bz,rampY,roads,
                            bridges,lat,lon);}}
            case FOOTWAY,CYCLEWAY->{
                if(config.roads&&!s.indoorUpperLevel){
                    // the entrance stairs found above are in this list as buried copies
                    boolean promotedStair=isStepsWay(s)
                        &&hasWay(allBuriedTunnels,s.osmId);
                    if(s.tunnel||s.underground
                            ||promotedStair)
                        placeBuriedTunnelsSingleColumn(
                            chunk,pos,bx,bz,surfaceY,
                            waterCol,lat,lon,
                            allBuriedTunnels,surfaceWays);
                    else if(!waterCol&&isStepsWay(s))
                        placeSurfaceSteps(chunk,pos,
                            bx,bz,-1,-1,null,s,
                            bridges,surfaceWays,
                            lat,lon);
                    else if(!waterCol&&!bridgeBlocks(bx,bz,rampY)){
                        placeFootway(chunk,pos,
                            bx,bz,rampY,s,bridges,
                            lat,lon);
                        if(s.distanceToLine(lat,lon)<=config.roadWidthScale)
                            placeRampLip(chunk,pos,bx,bz,rampY);}}}
            case RAILWAY->{
                if(config.railways&&!s.indoorUpperLevel){
                    if(s.tunnel||s.underground)
                        placeBuriedTunnelsSingleColumn(
                            chunk,pos,bx,bz,surfaceY,
                            waterCol,lat,lon,
                            allBuriedTunnels,surfaceWays);
                    else if(!waterCol)
                        placeRailway(chunk,pos,bx,bz,
                            rampY,s,bridges,
                            allBuriedTunnels,surfaceWays,
                            waterCol,lat,lon);}}
            case CANAL_TUNNEL->{
                placeBuriedTunnelsSingleColumn(
                    chunk,pos,bx,bz,surfaceY,
                    waterCol,lat,lon,
                    allBuriedTunnels,surfaceWays);}
            // same shapes as in a whole chunk: a city wall is no garden wall
            case WALL,FENCE,BARRIER,HEDGE->
                processNonBuilding(chunk,pos,bx,bz,
                    groundY,s,lat,lon,roads,bridges,
                    railways);
            case GARDEN,PARK->{
                if(config.gardens
                        &&s.containsPoint(lat,lon))
                    placePark(chunk,pos,bx,bz,groundY,s,
                        lat,lon,roads,bridges);}
            case FARMLAND->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeFarmland(chunk,pos,bx,bz,
                        groundY,s,lat,lon,roads,bridges);}
            case FOREST->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeForest(chunk,pos,bx,bz,groundY,s,
                        lat,lon,roads,bridges);}
            case MEADOW->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeMeadow(chunk,pos,bx,bz,
                        groundY,s);}
            case PARKING->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeParking(chunk,pos,bx,bz,
                        groundY,s);}
            case STREET_LAMP->{
                if(config.streetLights)
                    placeStreetLamp(chunk,pos,bx,bz,
                        rampY,s,lat,lon);}
            case NODE_FEATURE->{// Node props are not street lights: keep them when streetLights is off.

                                    placeNodeFeature(chunk,pos,bx,bz,
                        rampY,s,lat,lon,roads,
                        railways);}
            case SAND->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeSand(chunk,pos,bx,bz,
                        groundY,s);}
            case ROCK->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeRock(chunk,pos,bx,bz,
                        groundY);}
            case TREE_ROW->{
                if(config.landuse)
                    placeTreeRow(chunk,pos,bx,bz,
                        groundY,s,lat,lon,
                        roads,bridges);}
            case TREE->{
                if(config.landuse)
                    placeSingleTree(chunk,pos,bx,bz,
                        groundY,s,lat,lon,
                        roads,bridges);}
            case PIER->{
                if(config.bridges)
                    placePier(chunk,pos,bx,bz,
                        groundY,bridgeY,s,lat,lon);}
            case TOWER->{
                if(config.buildings)
                    placeTower(chunk,pos,bx,bz,
                        groundY,s,lat,lon);}
            case PYLON->{
                if("power_line".equals(s.subType))
                    placePowerLineWire(chunk,pos,bx,bz,
                        groundY,s,lat,lon);
                else
                    placePylon(chunk,pos,bx,bz,
                        groundY,s,lat,lon);}
            case SUBSTATION->{
                if(config.buildings)
                    placeSubstation(chunk,pos,bx,bz,
                        groundY,s,lat,lon);}
            case TRANSFORMER->{
                placeTransformer(chunk,pos,bx,bz,
                    groundY,s,lat,lon);}
            case RUNWAY->{
                if(config.landuse)
                    placeRunway(chunk,pos,bx,bz,
                        groundY,s,lat,lon);}
            case APRON->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeApron(chunk,pos,bx,bz,
                        groundY);}
            case POOL->{
                if(config.gardens)
                    placePool(chunk,pos,bx,bz,
                        groundY,s,lat,lon);}
            case PLATFORM->{
                if(config.railways)
                    placePlatform(chunk,pos,bx,bz,
                        groundY,s,lat,lon);}
            default->{}
        }
        }finally{
            activeChunkBuildings.remove();
            activeChunkRailways.remove();
            activeChunkSubstations.remove();
            activeChunkWays.remove();
            activeStreetBridges.remove();
            activeRaisedOffsets.remove();}}

    // ================================================================
    // NON-BUILDING
    // ================================================================

    private void processNonBuilding(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges,
            List<OsmStructureIndex.OsmStructure>
            railways){
        if(s.underground||s.indoorUpperLevel)return;
        if(coveredByBridge(s,bx,bz,sy))return;
        OsmBridgeBuilder.Chunk spans=activeChunkBridges.get();
        if(spans!=null&&spans.owns(s))return;
        switch(s.type){
            case WALL->{
                if(config.walls){
                    String ws=s.subType!=null?s.subType:"wall";
                    if("city_wall".equals(ws))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,STONE_BRICK,4);
                    else if("retaining_wall".equals(ws)||"cliff".equals(ws))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,COBBLESTONE,3);
                    else
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,STONE_WALL,2);}}
            case FENCE,BARRIER->{
                if(config.walls){
                    String bs=s.subType!=null?s.subType:"fence";
                    if("guard_rail".equals(bs)||"handrail".equals(bs))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,IRON_BARS,2);
                    else if("jersey_barrier".equals(bs))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,STONE_WALL,1);
                    else if("pipeline".equals(bs))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,POLISHED_ANDESITE,2);
                    else
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,OAK_FENCE,1);}}
            case HEDGE->{
                if(config.walls)
                    placeLinearBarrier(chunk,pos,bx,bz,
                        sy,s,lat,lon,OAK_LEAVES,2);}
            case GARDEN,PARK->{
                if(config.gardens
                        &&s.containsPoint(lat,lon))
                    placePark(chunk,pos,bx,bz,sy,s,
                        lat,lon,roads,bridges);}
            case FARMLAND->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeFarmland(chunk,pos,bx,bz,sy,s,
                        lat,lon,roads,bridges);}
            case FOREST->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeForest(chunk,pos,bx,bz,sy,s,
                        lat,lon,roads,bridges);}
            case MEADOW->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeMeadow(chunk,pos,bx,bz,sy,s);}
            case PARKING->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeParking(chunk,pos,bx,bz,sy,s);}
            case STREET_LAMP->{
                if(config.streetLights)
                    placeStreetLamp(chunk,pos,bx,bz,sy,
                        s,lat,lon);}
            case NODE_FEATURE->{
                // Node props (bench, shelter, kiosk, hut, fountain, mast, ...) are not street
                // lights: they must not disappear when streetLights is switched off.
                placeNodeFeature(chunk,pos,bx,bz,sy,
                    s,lat,lon,roads,railways);}
            case SAND->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeSand(chunk,pos,bx,bz,sy,s);}
            case ROCK->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeRock(chunk,pos,bx,bz,sy);}
            case TREE_ROW->{
                if(config.landuse)
                    placeTreeRow(chunk,pos,bx,bz,sy,
                        s,lat,lon,roads,bridges);}
            case TREE->{
                if(config.landuse)
                    placeSingleTree(chunk,pos,bx,bz,sy,
                        s,lat,lon,roads,bridges);}
            case PIER->{
                if(config.bridges)
                    placePier(chunk,pos,bx,bz,sy,
                        findWaterSurface(chunk,pos,
                            bx,bz,sy),
                        s,lat,lon);}
            case TOWER->{
                if(config.buildings)
                    placeTower(chunk,pos,bx,bz,sy,
                        s,lat,lon);}
            case PYLON->{
                if("power_line".equals(s.subType))
                    placePowerLineWire(chunk,pos,bx,bz,
                        sy,s,lat,lon);
                else
                    placePylon(chunk,pos,bx,bz,sy,
                        s,lat,lon);}
            case SUBSTATION->{
                if(config.buildings)
                    placeSubstation(chunk,pos,bx,bz,
                        sy,s,lat,lon);}
            case TRANSFORMER->{
                placeTransformer(chunk,pos,bx,bz,sy,
                    s,lat,lon);}
            case RUNWAY->{
                if(config.landuse)
                    placeRunway(chunk,pos,bx,bz,sy,
                        s,lat,lon);}
            case APRON->{
                if(config.landuse
                        &&s.containsPoint(lat,lon))
                    placeApron(chunk,pos,bx,bz,sy);}
            case POOL->{
                if(config.gardens)
                    placePool(chunk,pos,bx,bz,sy,
                        s,lat,lon);}
            case PLATFORM->{
                if(config.railways)
                    placePlatform(chunk,pos,bx,bz,sy,
                        s,lat,lon);}
            default->{}
        }}

    // ================================================================
    // GEOMETRY HELPERS
    // ================================================================

    private double edgeDistMeters(double lat,double lon,
            OsmStructureIndex.OsmStructure s){
        double min=Double.MAX_VALUE;
        for(int i=0;i<s.nodes.length;i++){
            int j=(i+1)%s.nodes.length;
            double d=OsmStructureIndex.OsmStructure
                .ptSegDist(lat,lon,
                    s.nodes[i].lat,s.nodes[i].lon,
                    s.nodes[j].lat,s.nodes[j].lon)
                *111320.0;
            if(d<min)min=d;}
        return min;}

    private double cornerDistMeters(double lat,
            double lon,
            OsmStructureIndex.OsmStructure s){
        double min=Double.MAX_VALUE;
        for(OsmStructureIndex.OsmNode n:s.nodes){
            double dL=(lat-n.lat)*111320.0;
            double dN=(lon-n.lon)*111320.0
                *Math.cos(Math.toRadians(lat));
            double d=Math.sqrt(dL*dL+dN*dN);
            if(d<min)min=d;}
        return min;}

    private boolean isWindowPosition(double lat,
            double lon,
            OsmStructureIndex.OsmStructure s,
            double edgeDist,int bh){
        if(edgeDist>WALL_THICKNESS_M)return false;
        int ce=findClosestEdge(lat,lon,s);
        if(ce<0)return false;
        double t=edgeParameter(lat,lon,s,ce);
        double len=edgeLengthMeters(s,ce);
        double posM=t*len;
        if(posM<1.0||posM>len-1.0)return false;
        return(posM%WINDOW_SPACING_M)>1.0
            &&(posM%WINDOW_SPACING_M)<2.5;}

    private int findClosestEdge(double lat,double lon,
            OsmStructureIndex.OsmStructure s){
        int c=-1;double min=Double.MAX_VALUE;
        for(int i=0;i<s.nodes.length;i++){
            int j=(i+1)%s.nodes.length;
            double d=OsmStructureIndex.OsmStructure
                .ptSegDist(lat,lon,
                    s.nodes[i].lat,s.nodes[i].lon,
                    s.nodes[j].lat,s.nodes[j].lon);
            if(d<min){min=d;c=i;}}
        return c;}

    private int findLongestEdge(
            OsmStructureIndex.OsmStructure s){
        int b=0;double ml=0;
        for(int i=0;i<s.nodes.length;i++){
            double l=edgeLengthMeters(s,i);
            if(l>ml){ml=l;b=i;}}
        return b;}

    private double edgeParameter(double lat,double lon,
            OsmStructureIndex.OsmStructure s,int ei){
        int j=(ei+1)%s.nodes.length;
        double dL=s.nodes[j].lat-s.nodes[ei].lat;
        double dN=s.nodes[j].lon-s.nodes[ei].lon;
        double l2=dL*dL+dN*dN;
        if(l2<1e-14)return 0.5;
        return Math.max(0,Math.min(1,
            ((lat-s.nodes[ei].lat)*dL
            +(lon-s.nodes[ei].lon)*dN)/l2));}

    private double edgeLengthMeters(
            OsmStructureIndex.OsmStructure s,int ei){
        int j=(ei+1)%s.nodes.length;
        double dL=(s.nodes[j].lat-s.nodes[ei].lat)
            *111320.0;
        double dN=(s.nodes[j].lon-s.nodes[ei].lon)
            *111320.0
            *Math.cos(Math.toRadians(s.nodes[ei].lat));
        return Math.sqrt(dL*dL+dN*dN);}

    private int findDoorEdge(
            OsmStructureIndex.OsmStructure building,
            List<OsmStructureIndex.OsmStructure> roads,
            int bh){
        if(building.nodes.length<3)return 0;
        int bestEdge=-1;
        double bestDist=Double.MAX_VALUE;
        for(int i=0;i<building.nodes.length;i++){
            int j=(i+1)%building.nodes.length;
            double midLat=
                (building.nodes[i].lat
                +building.nodes[j].lat)/2.0;
            double midLon=
                (building.nodes[i].lon
                +building.nodes[j].lon)/2.0;
            for(OsmStructureIndex.OsmStructure road:
                    roads){
                if(road.tunnel||road.underground)
                    continue;
                double dist=road.distanceToLine(
                    midLat,midLon);
                if(dist<bestDist){
                    bestDist=dist;bestEdge=i;}}}
        if(bestEdge>=0&&bestDist<50.0)return bestEdge;
        return findLongestEdge(building);}

    private boolean isDoorPosition(double lat,
            double lon,
            OsmStructureIndex.OsmStructure s,
            int edgeIdx){
        return Math.abs(edgeParameter(lat,lon,s,edgeIdx)
            -0.5)<1.15/Math.max(1.0,
                edgeLengthMeters(s,edgeIdx));}

    private boolean isNearCardinalEdge(
            OsmStructureIndex.OsmStructure s,
            int edgeIdx) {
        if (s.nodes == null || s.nodes.length < 2) return true;
        int i = Math.floorMod(edgeIdx, s.nodes.length);
        int j = (i + 1) % s.nodes.length;
        double dx, dz;
        if (tdf != null) {
            double[] p0 = tdf.fromGeo(s.nodes[i].lat, s.nodes[i].lon);
            double[] p1 = tdf.fromGeo(s.nodes[j].lat, s.nodes[j].lon);
            if (p0 != null && p1 != null && Double.isFinite(p0[0]) && Double.isFinite(p1[0])) {
                dx = p1[0] - p0[0];
                dz = p1[1] - p0[1];
            } else {
                dx = (s.nodes[j].lon - s.nodes[i].lon) * Math.cos(Math.toRadians(s.nodes[i].lat));
                dz = -(s.nodes[j].lat - s.nodes[i].lat);
            }
        } else {
            dx = (s.nodes[j].lon - s.nodes[i].lon) * Math.cos(Math.toRadians(s.nodes[i].lat));
            dz = -(s.nodes[j].lat - s.nodes[i].lat);
        }
        double len = Math.hypot(dx, dz);
        if (len < 1e-6) return true;
        return Math.max(Math.abs(dx), Math.abs(dz)) / len >= 0.90;
    }

    private Direction doorInwardFacing(
            OsmStructureIndex.OsmStructure s,
            int edgeIdx) {
        if (s.nodes == null || s.nodes.length < 3) return Direction.NORTH;
        int i = Math.floorMod(edgeIdx, s.nodes.length);
        int j = (i + 1) % s.nodes.length;
        double cLat = 0.0, cLon = 0.0;
        int cnt = 0;
        for (OsmStructureIndex.OsmNode n : s.nodes) {
            cLat += n.lat;
            cLon += n.lon;
            cnt++;
        }
        cLat /= Math.max(1, cnt);
        cLon /= Math.max(1, cnt);
        double x0, z0, x1, z1, xc, zc;
        if (tdf != null) {
            double[] p0 = tdf.fromGeo(s.nodes[i].lat, s.nodes[i].lon);
            double[] p1 = tdf.fromGeo(s.nodes[j].lat, s.nodes[j].lon);
            double[] pc = tdf.fromGeo(cLat, cLon);
            if (p0 != null && p1 != null && pc != null
                    && Double.isFinite(p0[0]) && Double.isFinite(p1[0]) && Double.isFinite(pc[0])) {
                x0 = p0[0]; z0 = p0[1];
                x1 = p1[0]; z1 = p1[1];
                xc = pc[0]; zc = pc[1];
            } else {
                double cs = Math.cos(Math.toRadians(cLat)) * 111320.0;
                x0 = s.nodes[i].lon * cs; z0 = -s.nodes[i].lat * 111320.0;
                x1 = s.nodes[j].lon * cs; z1 = -s.nodes[j].lat * 111320.0;
                xc = cLon * cs;           zc = -cLat * 111320.0;
            }
        } else {
            double cs = Math.cos(Math.toRadians(cLat)) * 111320.0;
            x0 = s.nodes[i].lon * cs; z0 = -s.nodes[i].lat * 111320.0;
            x1 = s.nodes[j].lon * cs; z1 = -s.nodes[j].lat * 111320.0;
            xc = cLon * cs;           zc = -cLat * 111320.0;
        }
        double ex = x1 - x0, ez = z1 - z0;
        double mx = 0.5 * (x0 + x1), mz = 0.5 * (z0 + z1);
        double nx = -ez, nz = ex;
        if (nx * (xc - mx) + nz * (zc - mz) < 0.0) {
            nx = -nx;
            nz = -nz;
        }
        if (Math.abs(nx) >= Math.abs(nz)) {
            return nx >= 0.0 ? Direction.EAST : Direction.WEST;
        }
        return nz >= 0.0 ? Direction.SOUTH : Direction.NORTH;
    }

    /**
     * Computes and caches a uniform, chunk-invariant {@code [flatGroundY, doorEdge]}
     * for building {@code s} so multi-chunk hillside buildings never shear floor slabs,
     * windows, roofs, or stairwells across columns or 16x16 chunk borders.
     */
    private int[] getOrComputeBuildingPlanY(
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> chunkRoads,
            int bh,
            int fallbackSurfaceY) {
        if (s == null || s.nodes == null || s.nodes.length < 3) {
            return new int[]{fallbackSurfaceY, 0};
        }
        long key = structureCacheKey(s);
        if (key != 0L) {
            int[] cached = buildingPlanYCache.get(key);
            if (cached != null) return cached;
        }
        double cLat = (s.minLat + s.maxLat) * 0.5;
        double cLon = (s.minLon + s.maxLon) * 0.5;
        List<OsmStructureIndex.OsmStructure> mergedRoads = new ArrayList<>();
        if (chunkRoads != null) mergedRoads.addAll(chunkRoads);
        if (this.index != null) {
            try {
                for (OsmStructureIndex.OsmStructure cand : this.index.getStructuresForChunk(
                        cLat - 0.0005, cLat + 0.0005, cLon - 0.0005, cLon + 0.0005, this.config)) {
                    if (cand != null && !cand.tunnel && !cand.underground
                            && (cand.type == OsmStructureIndex.StructureType.ROAD
                                || cand.type == OsmStructureIndex.StructureType.FOOTWAY
                                || cand.type == OsmStructureIndex.StructureType.CYCLEWAY)) {
                        mergedRoads.add(cand);
                    }
                }
            } catch (Exception ignored) {}
        }
        int doorEdge = findDoorEdge(s, mergedRoads, bh);
        if (tdf == null) {
            return new int[]{fallbackSurfaceY, doorEdge};
        }
        int[] samples = new int[s.nodes.length + 2];
        int count = 0;
        for (OsmStructureIndex.OsmNode n : s.nodes) {
            double elev = tdf.getElevationInterpolated(n.lat, n.lon);
            if (Double.isFinite(elev) && elev > -49.5) {
                samples[count++] = TerraDensityFunctions.elevMetersToSurfaceY(elev, true);
            }
        }
        double cElev = tdf.getElevationInterpolated(cLat, cLon);
        if (Double.isFinite(cElev) && cElev > -49.5) {
            samples[count++] = TerraDensityFunctions.elevMetersToSurfaceY(cElev, true);
        }
        int doorSampleY = Integer.MIN_VALUE;
        if (s.entranceNodes != null && s.entranceNodes.length > 0) {
            double eElev = tdf.getElevationInterpolated(
                s.entranceNodes[0].lat, s.entranceNodes[0].lon);
            if (Double.isFinite(eElev) && eElev > -49.5) {
                doorSampleY = TerraDensityFunctions.elevMetersToSurfaceY(eElev, true);
                samples[count++] = doorSampleY;
            }
        }
        if (doorSampleY == Integer.MIN_VALUE && doorEdge >= 0 && doorEdge < s.nodes.length) {
            int j = (doorEdge + 1) % s.nodes.length;
            double mLat = 0.5 * (s.nodes[doorEdge].lat + s.nodes[j].lat);
            double mLon = 0.5 * (s.nodes[doorEdge].lon + s.nodes[j].lon);
            double dElev = tdf.getElevationInterpolated(mLat, mLon);
            if (Double.isFinite(dElev) && dElev > -49.5) {
                doorSampleY = TerraDensityFunctions.elevMetersToSurfaceY(dElev, true);
                samples[count++] = doorSampleY;
            }
        }
        if (count == 0) {
            return new int[]{fallbackSurfaceY, doorEdge};
        }
        java.util.Arrays.sort(samples, 0, count);
        int minY = samples[0];
        int medY = samples[count / 2];
        int targetY = (doorSampleY != Integer.MIN_VALUE) ? doorSampleY : medY;
        int flatY = Math.max(minY, Math.min(targetY, minY + 8));
        int[] res = new int[]{flatY, doorEdge};
        if (key != 0L) {
            if (buildingPlanYCache.size() > 16384) buildingPlanYCache.clear();
            buildingPlanYCache.put(key, res);
        }
        return res;
    }

    private int hashOsmId(long id){
        int h=(int)(id^(id>>>32));
        h=((h>>16)^h)*0x45d9f3b;
        h=((h>>16)^h)*0x45d9f3b;
        return(h^(h>>16))&0x7FFFFFFF;}

    private double distAlongLine(double lat,double lon,
            OsmStructureIndex.OsmStructure s,
            boolean fromStart){
        if(s.nodes.length<2)return 0;
        int nc=s.nodes.length;double td=0;
        if(fromStart){
            for(int i=0;i<nc-1;i++){
                double sl=haversineMeters(
                    s.nodes[i].lat,s.nodes[i].lon,
                    s.nodes[i+1].lat,s.nodes[i+1].lon);
                double ds=OsmStructureIndex.OsmStructure
                    .ptSegDist(lat,lon,
                        s.nodes[i].lat,s.nodes[i].lon,
                        s.nodes[i+1].lat,
                        s.nodes[i+1].lon)*111320.0;
                if(ds<20.0)return td
                    +projectOntoSegment(lat,lon,
                        s.nodes[i].lat,s.nodes[i].lon,
                        s.nodes[i+1].lat,
                        s.nodes[i+1].lon)*sl;
                td+=sl;}
        }else{
            for(int i=nc-1;i>0;i--){
                double sl=haversineMeters(
                    s.nodes[i].lat,s.nodes[i].lon,
                    s.nodes[i-1].lat,s.nodes[i-1].lon);
                double ds=OsmStructureIndex.OsmStructure
                    .ptSegDist(lat,lon,
                        s.nodes[i].lat,s.nodes[i].lon,
                        s.nodes[i-1].lat,
                        s.nodes[i-1].lon)*111320.0;
                if(ds<20.0)return td
                    +projectOntoSegment(lat,lon,
                        s.nodes[i].lat,s.nodes[i].lon,
                        s.nodes[i-1].lat,
                        s.nodes[i-1].lon)*sl;
                td+=sl;}}
        return td;}

    private double projectOntoSegment(double px,
            double py,double ax,double ay,
            double bx2,double by){
        double dx=bx2-ax,dy=by-ay;
        double l2=dx*dx+dy*dy;
        return l2<1e-14?0:Math.max(0,Math.min(1,
            ((px-ax)*dx+(py-ay)*dy)/l2));}

    private double haversineMeters(double lat1,
            double lon1,double lat2,double lon2){
        double dLat=Math.toRadians(lat2-lat1);
        double dLon=Math.toRadians(lon2-lon1);
        double a=Math.sin(dLat/2)*Math.sin(dLat/2)
            +Math.cos(Math.toRadians(lat1))
            *Math.cos(Math.toRadians(lat2))
            *Math.sin(dLon/2)*Math.sin(dLon/2);
        return 6371000.0*2*Math.atan2(
            Math.sqrt(a),Math.sqrt(1-a));}

    // ================================================================
    // ROAD HELPERS
    // ================================================================

    private double roadHW(String s,int l){
        double w=switch(s!=null?s:""){
            case "motorway","trunk"->7.0;
            case "motorway_link","trunk_link"->5.0;
            case "primary"->5.0;
            case "primary_link"->4.0;
            case "secondary"->4.5;
            case "tertiary"->3.5;
            case "residential","living_street"->3.0;
            case "service"->2.5;
            case "unclassified"->2.5;
            case "track"->2.0;
            default->3.0;};
        if(l>2)w=Math.max(w,l*1.8);
        return w;}

    /**
     * Half-width for a structure, honouring an explicit width=* tag
     * when the mapper provided one; falls back to the per-type guess.
     */
    private double roadHWFor(
            OsmStructureIndex.OsmStructure s){
        if(s.explicitWidth>0)
            return Math.min(s.explicitWidth/2.0,30.0);
        return roadHW(s.subType,s.lanes);}

    private boolean isMain(String s){
        return s!=null&&(s.equals("motorway")
            ||s.equals("trunk")
            ||s.equals("primary")
            ||s.equals("secondary"));}

    private boolean hasSW(String s){
        return s!=null&&(s.equals("residential")
            ||s.equals("living_street")
            ||s.equals("primary")
            ||s.equals("secondary")
            ||s.equals("tertiary"));}

    // ================================================================
    // FLOOR-TO-FLOOR STAIRS ENGINE (4-BLOCK AIR CLEARANCE)
    // ================================================================

    /**
     * Pure block selector for twin-lane dog-leg switchback stairs inside multi-storey
     * buildings ({@code FLOOR_HEIGHT = 5}):
     * <ul>
     *   <li>{@code laneA} carries even flights ({@code f = 0, 2, 4, ...}) ascending {@code nA -> nB}.</li>
     *   <li>{@code laneB} carries odd flights ({@code f = 1, 3, 5, ...}) ascending {@code nB -> nA}.</li>
     *   <li>Each flight places 5 directional {@link StairBlock} treads ({@code s = 1..5}) backed at
     *       {@code stepY - 1} and clears 4 full blocks of open air ({@code stepY + 1 .. stepY + 4}).</li>
     * </ul>
     */
    public static BlockState interiorStairwellBlock(
            int y, int levels, boolean laneA, int k,
            BlockState floorBlk, BlockState backingBlk,
            BlockState stairAB, BlockState stairBA) {
        if (y < 0 || levels <= 0) return AIR;
        int firstFlight = laneA ? 0 : 1;
        int stepOffset = laneA ? (k + 1) : (5 - k);
        BlockState stairState = laneA ? stairAB : stairBA;
        for (int f = firstFlight; f <= levels - 2; f += 2) {
            int stepY = f * FLOOR_HEIGHT + stepOffset;
            int backY = stepY - 1;
            if (y == stepY) return stairState;
            if (y == backY) return y == 0 ? floorBlk : backingBlk;
            if (y >= stepY + 1 && y <= stepY + TunnelGeometry.STAIR_AIR_CLEARANCE) {
                return AIR;
            }
        }
        // Stair levels cap the flights, not the part's vertical envelope. Keep the
        // regular interior floor grid above the last stair flight so a taller
        // building:part is not hollowed out at those levels.
        return (y % FLOOR_HEIGHT == 0) ? floorBlk : AIR;
    }

    /**
     * Converts a geographic uphill vector {@code (latFrom, lonFrom) -> (latTo, lonTo)} into the
     * exact Minecraft horizontal {@link Direction} (accounting for ModifiedAirocean face rotation
     * when {@code tdf.fromGeo} is available, with standard equirectangular fallback for unit tests).
     */
    public Direction worldDirectionFromGeo(
            double latFrom, double lonFrom,
            double latTo, double lonTo) {
        double dx, dz;
        double[] p0 = tdf != null ? tdf.fromGeo(latFrom, lonFrom) : null;
        double[] p1 = tdf != null ? tdf.fromGeo(latTo, lonTo) : null;
        if (p0 != null && p1 != null
                && Double.isFinite(p0[0]) && Double.isFinite(p0[1])
                && Double.isFinite(p1[0]) && Double.isFinite(p1[1])) {
            dx = p1[0] - p0[0];
            dz = p1[1] - p0[1];
        } else {
            double cosLat = Math.max(0.2,
                Math.cos(Math.toRadians((latFrom + latTo) * 0.5)));
            dx = (lonTo - lonFrom) * cosLat;
            dz = -(latTo - latFrom);
        }
        if (Math.abs(dx) < 1e-12 && Math.abs(dz) < 1e-12) {
            return Direction.NORTH;
        }
        if (Math.abs(dx) >= Math.abs(dz)) {
            return dx >= 0.0 ? Direction.EAST : Direction.WEST;
        }
        return dz >= 0.0 ? Direction.SOUTH : Direction.NORTH;
    }

    public static BlockState stepStairState(
            BlockState stepBase, Direction uphillFacing) {
        Block blk;
        if (stepBase == OAK_PLANKS) blk = Blocks.OAK_STAIRS;
        else if (stepBase == SPRUCE_PLANKS) blk = Blocks.SPRUCE_STAIRS;
        else if (stepBase == BIRCH_PLANKS) blk = Blocks.BIRCH_STAIRS;
        else if (stepBase == DARK_OAK_PLANKS) blk = Blocks.DARK_OAK_STAIRS;
        else if (stepBase == BRICK) blk = Blocks.BRICK_STAIRS;
        else if (stepBase == STONE_BRICK) blk = Blocks.STONE_BRICK_STAIRS;
        else if (stepBase == COBBLESTONE) blk = Blocks.COBBLESTONE_STAIRS;
        else if (stepBase == POLISHED_ANDESITE) blk = Blocks.POLISHED_ANDESITE_STAIRS;
        else if (stepBase == POLISHED_DIORITE) blk = Blocks.POLISHED_DIORITE_STAIRS;
        else if (stepBase == QUARTZ || stepBase == SMOOTH_QUARTZ) blk = Blocks.SMOOTH_QUARTZ_STAIRS;
        else if (stepBase == SANDSTONE) blk = Blocks.SANDSTONE_STAIRS;
        else if (stepBase == RED_SANDSTONE) blk = Blocks.RED_SANDSTONE_STAIRS;
        else blk = Blocks.STONE_STAIRS;
        return TunnelGeometry.makeStairState(blk, uphillFacing);
    }

    /**
     * Computes and caches a chunk-independent, axis-aligned integer block stairwell plan
     * {@code [x0, z0, axis, laneWidth]} for building {@code s} so that:
     * <ul>
     *   <li>Every {@link StairBlock} aligns strictly with Minecraft's cardinal grid even on
     *       diagonal street footprints (eliminating diagonal lane shearing);</li>
     *   <li>Both lanes ({@code laneA} even flights + {@code laneB} odd flights) and both end
     *       landings ({@code k = -1} and {@code k = 5}) are verified strictly inside the building
     *       interior away from exterior and courtyard walls.</li>
     * </ul>
     */
    private int[] getOrComputeBuildingStairPlan(
            OsmStructureIndex.OsmStructure s, int levels) {
        if (tdf == null || s == null || s.nodes == null || s.nodes.length < 3
                || levels < MIN_LEVELS_FOR_STAIRS) {
            return NO_BUILDING_STAIR_PLAN;
        }
        long baseKey = structureCacheKey(s);
        long key = baseKey != 0L
            ? (baseKey * 31L + levels)
            : (((long) System.identityHashCode(s) << 8) ^ levels);
        int[] cached = buildingStairPlanCache.get(key);
        if (cached != null) return cached;
        if (buildingStairPlanCache.size() > 8192) {
            buildingStairPlanCache.clear();
        }
        int[] computed = computeBuildingStairPlan(s, levels);
        buildingStairPlanCache.put(key, computed);
        return computed;
    }

    private int[] computeBuildingStairPlan(
            OsmStructureIndex.OsmStructure s, int levels) {
        int minBx = Integer.MAX_VALUE, maxBx = Integer.MIN_VALUE;
        int minBz = Integer.MAX_VALUE, maxBz = Integer.MIN_VALUE;
        long sumX = 0L, sumZ = 0L;
        int validVerts = 0;
        for (OsmStructureIndex.OsmNode n : s.nodes) {
            double[] p = tdf.fromGeo(n.lat, n.lon);
            if (p == null || !Double.isFinite(p[0]) || !Double.isFinite(p[1])) continue;
            int px = (int) Math.round(p[0]);
            int pz = (int) Math.round(p[1]);
            if (px < minBx) minBx = px;
            if (px > maxBx) maxBx = px;
            if (pz < minBz) minBz = pz;
            if (pz > maxBz) maxBz = pz;
            sumX += px;
            sumZ += pz;
            validVerts++;
        }
        if (validVerts < 3 || maxBx - minBx < 4 || maxBz - minBz < 4) {
            return NO_BUILDING_STAIR_PLAN;
        }
        int centX = (int) Math.round((double) sumX / validVerts);
        int centZ = (int) Math.round((double) sumZ / validVerts);
        int spanX = maxBx - minBx;
        int spanZ = maxBz - minBz;
        if (spanX > 512 || spanZ > 512) {
            // Bound search window around centroid on huge complexes
            minBx = Math.max(minBx, centX - 64);
            maxBx = Math.min(maxBx, centX + 64);
            minBz = Math.max(minBz, centZ - 64);
            maxBz = Math.min(maxBz, centZ + 64);
            spanX = maxBx - minBx;
            spanZ = maxBz - minBz;
        }

        java.util.Map<Long, Boolean> cellMemo = new java.util.HashMap<>();
        int stepX = Math.max(1, spanX / 14);
        int stepZ = Math.max(1, spanZ / 14);
        List<int[]> candidates = new ArrayList<>();
        candidates.add(new int[]{centX, centZ});
        for (int gz = minBz + 1; gz <= maxBz - 1; gz += stepZ) {
            for (int gx = minBx + 1; gx <= maxBx - 1; gx += stepX) {
                candidates.add(new int[]{gx, gz});
            }
        }
        candidates.sort(Comparator.comparingLong(a -> {
            long dx = (long) a[0] - centX;
            long dz = (long) a[1] - centZ;
            return dx * dx + dz * dz;
        }));

        int preferAxis = (spanX >= spanZ) ? 0 : 1;
        int[] axes = new int[]{preferAxis, 1 - preferAxis};
        for (int laneW : new int[]{2, 1}) {
            int totalW = (levels >= 3) ? laneW * 2 : laneW;
            for (int[] c : candidates) {
                for (int axis : axes) {
                    int x0 = (axis == 0) ? (c[0] - 2) : (c[0] - totalW / 2);
                    int z0 = (axis == 0) ? (c[1] - totalW / 2) : (c[1] - 2);
                    if (fitsInteriorStairBox(s, x0, z0, axis, totalW, cellMemo)) {
                        return new int[]{x0, z0, axis, laneW};
                    }
                }
            }
        }
        return NO_BUILDING_STAIR_PLAN;
    }

    private boolean fitsInteriorStairBox(
            OsmStructureIndex.OsmStructure s,
            int x0, int z0, int axis, int totalW,
            java.util.Map<Long, Boolean> cellMemo) {
        // Require k in [-1..5] (5 stair steps + 1-block interior landing on each end)
        // and w in [0..totalW-1] to all be strictly interior away from outer & courtyard walls.
        for (int k = -1; k <= 5; k++) {
            for (int w = 0; w < totalW; w++) {
                int bx = (axis == 0) ? (x0 + k) : (x0 + w);
                int bz = (axis == 0) ? (z0 + w) : (z0 + k);
                if (!isInteriorStairCell(s, bx, bz, cellMemo)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean isInteriorStairCell(
            OsmStructureIndex.OsmStructure s,
            int bx, int bz,
            java.util.Map<Long, Boolean> cellMemo) {
        long key = (((long) bx) << 32) ^ (bz & 0xffffffffL);
        Boolean cached = cellMemo.get(key);
        if (cached != null) return cached;
        double[] geo = tdf.toGeo(bx, bz);
        if (geo == null || Double.isNaN(geo[0]) || Double.isNaN(geo[1])) {
            cellMemo.put(key, Boolean.FALSE);
            return false;
        }
        double lon = geo[0], lat = geo[1];
        if (!s.containsPoint(lat, lon) || edgeDistMeters(lat, lon, s) < WALL_THICKNESS_M + 0.12) {
            cellMemo.put(key, Boolean.FALSE);
            return false;
        }
        if (s.innerRings != null) {
            for (OsmStructureIndex.OsmNode[] ring : s.innerRings) {
                if (ring == null || ring.length < 2) continue;
                for (int i = 0; i < ring.length; i++) {
                    int j = (i + 1) % ring.length;
                    double d = OsmStructureIndex.OsmStructure.ptSegDist(
                        lat, lon, ring[i].lat, ring[i].lon, ring[j].lat, ring[j].lon) * 111320.0;
                    if (d < WALL_THICKNESS_M + 0.12) {
                        cellMemo.put(key, Boolean.FALSE);
                        return false;
                    }
                }
            }
        }
        cellMemo.put(key, Boolean.TRUE);
        return true;
    }

    /**
     * Projects {@code (lat, lon)} onto an ordered polyline {@code pts} (oriented bottom -> top),
     * returning {@code [perpDistM, sAlongM, totalLenM, segIdx, signedDistM]}.
     */
    private static double[] projectOntoPolyline(
            OsmStructureIndex.OsmNode[] pts,
            double lat, double lon) {
        if (pts == null || pts.length < 2) {
            return new double[]{Double.MAX_VALUE, 0.0, 0.0, 0.0, Double.MAX_VALUE};
        }
        double cosLat = Math.max(0.2, Math.cos(Math.toRadians(lat)));
        double minD = Double.MAX_VALUE;
        double bestSignedD = Double.MAX_VALUE;
        double bestS = 0.0;
        int bestSeg = 0;
        double accum = 0.0;
        for (int i = 0; i < pts.length - 1; i++) {
            double ax = pts[i].lon * cosLat * 111320.0;
            double ay = pts[i].lat * 111320.0;
            double bx = pts[i + 1].lon * cosLat * 111320.0;
            double by = pts[i + 1].lat * 111320.0;
            double px = lon * cosLat * 111320.0;
            double py = lat * 111320.0;
            double vx = bx - ax, vy = by - ay;
            double segLenSq = vx * vx + vy * vy;
            double segLen = Math.sqrt(segLenSq);
            double t = segLenSq > 1e-9
                ? Math.max(0.0, Math.min(1.0,
                    ((px - ax) * vx + (py - ay) * vy) / segLenSq))
                : 0.0;
            double qx = ax + t * vx, qy = ay + t * vy;
            double d = Math.hypot(px - qx, py - qy);
            if (d < minD) {
                minD = d;
                double cross = vx * (py - ay) - vy * (px - ax);
                bestSignedD = (cross >= 0.0 ? 1.0 : -1.0) * d;
                bestS = accum + t * segLen;
                bestSeg = i;
            }
            accum += segLen;
        }
        return new double[]{minD, bestS, accum, bestSeg, bestSignedD};
    }

    private static OsmStructureIndex.OsmNode[] orientAndExtendPolyline(
            OsmStructureIndex.OsmNode[] nodes,
            boolean startIsBottom,
            double extendStartM,
            double extendEndM) {
        int n = nodes.length;
        OsmStructureIndex.OsmNode[] base = new OsmStructureIndex.OsmNode[n];
        if (startIsBottom) {
            System.arraycopy(nodes, 0, base, 0, n);
        } else {
            for (int i = 0; i < n; i++) base[i] = nodes[n - 1 - i];
        }
        if (n < 2 || (extendStartM <= 0.05 && extendEndM <= 0.05)) {
            return base;
        }
        OsmStructureIndex.OsmNode[] out = base.clone();
        if (extendStartM > 0.05) {
            OsmStructureIndex.OsmNode a = out[0], b = out[1];
            double cos = Math.max(0.2, Math.cos(Math.toRadians(a.lat)));
            double dLatM = (a.lat - b.lat) * 111320.0;
            double dLonM = (a.lon - b.lon) * cos * 111320.0;
            double len = Math.hypot(dLatM, dLonM);
            if (len > 1e-4) {
                out[0] = new OsmStructureIndex.OsmNode(
                    a.lat + (dLatM / len) * extendStartM / 111320.0,
                    a.lon + (dLonM / len) * extendStartM / (111320.0 * cos));
            }
        }
        if (extendEndM > 0.05) {
            OsmStructureIndex.OsmNode a = out[n - 2], b = out[n - 1];
            double cos = Math.max(0.2, Math.cos(Math.toRadians(b.lat)));
            double dLatM = (b.lat - a.lat) * 111320.0;
            double dLonM = (b.lon - a.lon) * cos * 111320.0;
            double len = Math.hypot(dLatM, dLonM);
            if (len > 1e-4) {
                out[n - 1] = new OsmStructureIndex.OsmNode(
                    b.lat + (dLatM / len) * extendEndM / 111320.0,
                    b.lon + (dLonM / len) * extendEndM / (111320.0 * cos));
            }
        }
        return out;
    }

    private double boreExitDistanceM(
            OsmStructureIndex.OsmNode[] pts,
            boolean fromStart,
            OsmStructureIndex.OsmStructure connectedTunnel,
            double rawLen) {
        if (connectedTunnel == null || pts.length < 2 || rawLen < 0.5) {
            return 0.0;
        }
        double hw = tunnelInnerHalfWidth(connectedTunnel);
        double maxProbe = Math.min(3.4, rawLen * 0.65);
        double exitM = 0.0;
        for (double d = 0.25; d <= maxProbe; d += 0.25) {
            double target = fromStart ? d : (rawLen - d);
            double[] ll = pointAtDistanceAlong(pts, target);
            if (connectedTunnel.distanceToLine(ll[0], ll[1]) <= hw + 0.05) {
                exitM = d;
            } else {
                break;
            }
        }
        return exitM;
    }

    private static double[] pointAtDistanceAlong(
            OsmStructureIndex.OsmNode[] pts, double sTarget) {
        double rem = Math.max(0.0, sTarget);
        for (int i = 0; i < pts.length - 1; i++) {
            double cos = Math.max(0.2, Math.cos(Math.toRadians(pts[i].lat)));
            double dLatM = (pts[i + 1].lat - pts[i].lat) * 111320.0;
            double dLonM = (pts[i + 1].lon - pts[i].lon) * cos * 111320.0;
            double seg = Math.hypot(dLatM, dLonM);
            if (rem <= seg || i == pts.length - 2) {
                double t = seg > 1e-6 ? Math.min(1.0, rem / seg) : 0.0;
                return new double[]{
                    pts[i].lat + t * (pts[i + 1].lat - pts[i].lat),
                    pts[i].lon + t * (pts[i + 1].lon - pts[i].lon)
                };
            }
            rem -= seg;
        }
        OsmStructureIndex.OsmNode last = pts[pts.length - 1];
        return new double[]{last.lat, last.lon};
    }

    private int tunnelSurfYAtNode(
            OsmStructureIndex.OsmStructure tun,
            OsmStructureIndex.OsmNode node,
            int fallbackY) {
        if (tun == null || node == null || tun.nodes == null || tun.nodes.length < 2) {
            return fallbackY;
        }
        double[] tc = tunnelChordProfile(tun);
        double tLen = Math.max(0.5, tc[2]);
        double[] pr = projectOntoPolyline(tun.nodes, node.lat, node.lon);
        double frac = Math.max(0.0, Math.min(1.0, pr[1] / tLen));
        return (int) Math.round(tc[0] + (tc[1] - tc[0]) * frac);
    }

    private double segmentDiagFactor(
            OsmStructureIndex.OsmNode a,
            OsmStructureIndex.OsmNode b) {
        if (a == null || b == null) return 0.0;
        double dx, dz;
        if (tdf != null) {
            double[] p0 = tdf.fromGeo(a.lat, a.lon);
            double[] p1 = tdf.fromGeo(b.lat, b.lon);
            if (p0 != null && p1 != null && Double.isFinite(p0[0]) && Double.isFinite(p1[0])) {
                dx = p1[0] - p0[0];
                dz = p1[1] - p0[1];
            } else {
                dx = (b.lon - a.lon) * Math.cos(Math.toRadians(a.lat));
                dz = -(b.lat - a.lat);
            }
        } else {
            dx = (b.lon - a.lon) * Math.cos(Math.toRadians(a.lat));
            dz = -(b.lat - a.lat);
        }
        double len = Math.hypot(dx, dz);
        if (len < 1e-6) return 0.0;
        return Math.min(1.0, 2.0 * Math.min(Math.abs(dx) / len, Math.abs(dz) / len));
    }

    private boolean isForwardStepBlockedBySideWall(
            OsmStructureIndex.OsmNode[] pts,
            int bx, int bz,
            Direction uphillDir,
            double stairInnerHW) {
        if (tdf == null || uphillDir == null) return false;
        int nx = bx + uphillDir.getStepX();
        int nz = bz + uphillDir.getStepZ();
        double[] nGeo = tdf.toGeo(nx, nz);
        if (nGeo == null || !Double.isFinite(nGeo[0]) || !Double.isFinite(nGeo[1])) return false;
        double nextDist = projectOntoPolyline(pts, nGeo[1], nGeo[0])[0];
        return nextDist > stairInnerHW - 0.02;
    }

    SubwayStairPlan resolveSubwayStairPlan(
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> allBuriedTunnels,
            List<OsmStructureIndex.OsmStructure> surfaceWays) {
        long key = structureCacheKey(s);
        if (key != 0L) {
            SubwayStairPlan cached = subwayStairPlanCache.get(key);
            if (cached != null) return cached;
        }

        // Union chunk-local lists with OsmStructureIndex memory cache around both
        // endpoints so adjacent 16x16 chunks never disagree on tBot / tTop / lowOff / highOff!
        List<OsmStructureIndex.OsmStructure> endpointTunnels = new ArrayList<>();
        if (allBuriedTunnels != null) endpointTunnels.addAll(allBuriedTunnels);
        List<OsmStructureIndex.OsmStructure> endpointSurface = new ArrayList<>();
        if (surfaceWays != null) endpointSurface.addAll(surfaceWays);

        boolean indexReady = false;
        if (this.index != null) {
            try {
                OsmStructureIndex.OsmNode sn = s.startNode();
                OsmStructureIndex.OsmNode en = s.endNode();
                double mnLa = Math.min(sn.lat, en.lat) - 0.0006;
                double mxLa = Math.max(sn.lat, en.lat) + 0.0006;
                double mnLo = Math.min(sn.lon, en.lon) - 0.0008;
                double mxLo = Math.max(sn.lon, en.lon) + 0.0008;
                indexReady = this.index.areTilesLoaded(mnLa, mxLa, mnLo, mxLo);
                Set<Long> seenIds = new java.util.HashSet<>();
                for (OsmStructureIndex.OsmStructure ex : endpointTunnels) {
                    if (ex != null && ex.osmId != 0L) seenIds.add(ex.osmId);
                }
                for (OsmStructureIndex.OsmStructure ex : endpointSurface) {
                    if (ex != null && ex.osmId != 0L) seenIds.add(ex.osmId);
                }
                for (OsmStructureIndex.OsmStructure cand : this.index.getStructuresForChunk(
                        mnLa, mxLa, mnLo, mxLo, this.config)) {
                    if (cand == null || cand.indoorUpperLevel) continue;
                    if (cand.osmId != 0L && !seenIds.add(cand.osmId)) continue;
                    boolean buried = cand.tunnel || cand.underground
                        || cand.type == OsmStructureIndex.StructureType.CANAL_TUNNEL;
                    if (buried) {
                        if (cand.type == OsmStructureIndex.StructureType.ROAD
                                || cand.type == OsmStructureIndex.StructureType.FOOTWAY
                                || cand.type == OsmStructureIndex.StructureType.CYCLEWAY
                                || cand.type == OsmStructureIndex.StructureType.RAILWAY
                                || cand.type == OsmStructureIndex.StructureType.CANAL_TUNNEL) {
                            endpointTunnels.add(cand);
                        }
                    } else if (cand.type != OsmStructureIndex.StructureType.BRIDGE
                            && (cand.type == OsmStructureIndex.StructureType.ROAD
                                || cand.type == OsmStructureIndex.StructureType.FOOTWAY
                                || cand.type == OsmStructureIndex.StructureType.CYCLEWAY
                                || cand.type == OsmStructureIndex.StructureType.RAILWAY)) {
                        endpointSurface.add(cand);
                    }
                }
            } catch (Exception ignored) {}
        }

        double[] lb = OsmLayerRules.levelBoundsForDepth(s.layer, s.levelTag);
        boolean sSurf = touchesMatchingSurfaceWay(s.startNode(), s, endpointSurface);
        boolean eSurf = touchesMatchingSurfaceWay(s.endNode(), s, endpointSurface);
        int inclinePref = 0;
        if (s.inclineTag != null) {
            String inc = s.inclineTag.trim();
            if ("up".equalsIgnoreCase(inc)) inclinePref = 1;
            else if ("down".equalsIgnoreCase(inc)) inclinePref = -1;
        }

        List<OsmStructureIndex.OsmStructure> sTuns = stairEndWays(
            s.startNode(), s, sSurf, endpointTunnels, endpointSurface);
        List<OsmStructureIndex.OsmStructure> eTuns = stairEndWays(
            s.endNode(), s, eSurf, endpointTunnels, endpointSurface);

        OsmStructureIndex.OsmStructure tStart;
        OsmStructureIndex.OsmStructure tEnd;
        int startOff, endOff;

        if (lb != null && lb[0] < 0.0 && lb[1] > lb[0]) {
            int tagLow = undergroundLevelFloorOffset(lb[0]);
            int tagHigh = lb[1] < 0.0 ? undergroundLevelFloorOffset(lb[1]) : 0;
            if (tagLow <= tagHigh) tagLow = tagHigh + 1;

            OsmStructureIndex.OsmStructure tsLow = nearestFloor(sTuns, tagLow);
            OsmStructureIndex.OsmStructure teLow = nearestFloor(eTuns, tagLow);
            OsmStructureIndex.OsmStructure tsHigh = tagHigh > 0 ? nearestFloor(sTuns, tagHigh) : null;
            OsmStructureIndex.OsmStructure teHigh = tagHigh > 0 ? nearestFloor(eTuns, tagHigh) : null;

            int errStartLow = (tsLow != null ? Math.min(8, Math.abs(tunnelFloorOffsetFor(tsLow) - tagLow)) : 6)
                + (tagHigh == 0 ? (eSurf ? 0 : 4)
                    : (teHigh != null ? Math.min(8, Math.abs(tunnelFloorOffsetFor(teHigh) - tagHigh)) : 6));
            int errEndLow = (teLow != null ? Math.min(8, Math.abs(tunnelFloorOffsetFor(teLow) - tagLow)) : 6)
                + (tagHigh == 0 ? (sSurf ? 0 : 4)
                    : (tsHigh != null ? Math.min(8, Math.abs(tunnelFloorOffsetFor(tsHigh) - tagHigh)) : 6));

            boolean startIsBot;
            if (errStartLow != errEndLow) {
                startIsBot = errStartLow < errEndLow;
            } else if (inclinePref != 0) {
                startIsBot = inclinePref > 0;
            } else if (sSurf != eSurf) {
                startIsBot = eSurf;
            } else {
                startIsBot = tsLow != null || teLow == null;
            }

            OsmStructureIndex.OsmStructure candBot = startIsBot ? tsLow : teLow;
            OsmStructureIndex.OsmStructure candTop = startIsBot ? teHigh : tsHigh;
            OsmStructureIndex.OsmNode nBot = startIsBot ? s.startNode() : s.endNode();
            OsmStructureIndex.OsmNode nTop = startIsBot ? s.endNode() : s.startNode();
            int resolvedLow = tagLow;
            if (candBot != null && (sharesNode(nBot, candBot)
                    || Math.abs(tunnelFloorOffsetFor(candBot) - tagLow) <= 4)) {
                resolvedLow = tunnelFloorOffsetFor(candBot);
            } else {
                candBot = null;
            }
            int resolvedHigh = tagHigh;
            if (tagHigh > 0) {
                if (candTop != null && (sharesNode(nTop, candTop)
                        || Math.abs(tunnelFloorOffsetFor(candTop) - tagHigh) <= 4)) {
                    resolvedHigh = tunnelFloorOffsetFor(candTop);
                } else {
                    candTop = null;
                }
            } else {
                candTop = null;
            }
            if (resolvedLow <= resolvedHigh && (candBot == null || candTop == null)) {
                resolvedLow = resolvedHigh + 1;
            }
            tStart = startIsBot ? candBot : candTop;
            tEnd = startIsBot ? candTop : candBot;
            startOff = startIsBot ? resolvedLow : resolvedHigh;
            endOff = startIsBot ? resolvedHigh : resolvedLow;
        } else {
            int ownOff = stairOwnFloor(s);
            if (!sTuns.isEmpty() && !eTuns.isEmpty()
                    && tunnelFloorOffsetFor(nearestFloor(sTuns, ownOff))
                        == tunnelFloorOffsetFor(nearestFloor(eTuns, ownOff))) {
                // Same passage at both ends, but one end only lies close to it: that end goes elsewhere.
                boolean sJoined = sharesNode(s.startNode(), sTuns.get(0));
                boolean eJoined = sharesNode(s.endNode(), eTuns.get(0));
                if (!eJoined && (sJoined || inclinePref >= 0)) eTuns = List.of();
                else if (!sJoined) sTuns = List.of();
            }
            if (!sTuns.isEmpty() && !eTuns.isEmpty()) {
                OsmStructureIndex.OsmStructure bestS = sTuns.get(0);
                OsmStructureIndex.OsmStructure bestE = eTuns.get(0);
                int bestDiff = -1;
                for (OsmStructureIndex.OsmStructure st : sTuns) {
                    int so = tunnelFloorOffsetFor(st);
                    for (OsmStructureIndex.OsmStructure et : eTuns) {
                        int eo = tunnelFloorOffsetFor(et);
                        int diff = Math.abs(so - eo);
                        if (diff > bestDiff) {
                            bestDiff = diff;
                            bestS = st;
                            bestE = et;
                        }
                    }
                }
                int so = tunnelFloorOffsetFor(bestS);
                int eo = tunnelFloorOffsetFor(bestE);
                if (so != eo) {
                    tStart = bestS;
                    tEnd = bestE;
                    startOff = so;
                    endOff = eo;
                } else {
                    // Both ends join passages at one depth: the way between them is level.
                    int high = (sSurf || eSurf) ? 0 : so;
                    boolean startIsBot = sSurf && !eSurf ? false
                        : (eSurf && !sSurf ? true : inclinePref >= 0);
                    tStart = startIsBot || high > 0 ? bestS : null;
                    tEnd = startIsBot && high == 0 ? null : bestE;
                    startOff = startIsBot ? so : high;
                    endOff = startIsBot ? high : so;
                }
            } else if (!sTuns.isEmpty() || !eTuns.isEmpty()) {
                boolean startHasTun = !sTuns.isEmpty();
                OsmStructureIndex.OsmStructure tun = nearestFloor(startHasTun ? sTuns : eTuns, ownOff);
                int tunOff = tunnelFloorOffsetFor(tun);
                tStart = startHasTun ? tun : null;
                tEnd = startHasTun ? null : tun;
                int other = (startHasTun ? eSurf : sSurf) ? 0
                    : looseStairFloor(startHasTun ? s.endNode() : s.startNode(), s, tun, endpointTunnels);
                startOff = startHasTun ? tunOff : other;
                endOff = startHasTun ? other : tunOff;
            } else {
                boolean startIsBot = sSurf && !eSurf ? false
                    : (eSurf && !sSurf ? true : (inclinePref > 0));
                OsmStructureIndex.OsmNode nTop = startIsBot ? s.endNode() : s.startNode();
                int high = sSurf || eSurf ? 0 : looseStairFloor(nTop, s, null, endpointTunnels);
                tStart = null;
                tEnd = null;
                startOff = startIsBot ? ownOff : high;
                endOff = startIsBot ? high : ownOff;
            }
        }

        boolean startIsBottom = startOff >= endOff;
        int lowOff = Math.max(startOff, endOff);
        int highOff = Math.min(startOff, endOff);
        OsmStructureIndex.OsmStructure tBot = startIsBottom ? tStart : tEnd;
        OsmStructureIndex.OsmStructure tTop = startIsBottom ? tEnd : tStart;

        SubwayStairPlan plan = new SubwayStairPlan(tBot, tTop, lowOff, highOff, startIsBottom);
        if (key != 0L && (indexReady || (tBot != null && (highOff == 0 || tTop != null)))) {
            if (subwayStairPlanCache.size() > 8192) subwayStairPlanCache.clear();
            subwayStairPlanCache.put(key, plan);
        }
        return plan;
    }

    /** How far a flight's climb may reach into the passage at each end; more would leave a 2-block step. */
    private static final double STAIR_EDGE_M = 0.8;

    private boolean placeSubwayStairsWay(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx, int bz,
            int tunnelSurfY,
            boolean waterAbove,
            OsmStructureIndex.OsmStructure s,
            double innerHW,
            double collar,
            double lat, double lon,
            List<OsmStructureIndex.OsmStructure> allBuriedTunnels,
            List<OsmStructureIndex.OsmStructure> surfaceWays) {
        if (s.nodes == null || s.nodes.length < 2) return false;
        // A stairwell mouth is carved open to the sky. Where a building covers the column that
        // carve deletes the building, which is why the guard used to skip these stairs entirely -
        // and then they were invisible inside their own building (Marienplatz 11). The index now
        // tells us when the stair is inside a building, so such a stair is built as an INTERIOR
        // stairwell: the flight is kept, but nothing is carved through the building's shell and
        // the upper end stops at the building's floor instead of cutting a hole to the sky.
        // NOTE (open, D2): the index now flags the stair as insideBuilding, but the placement path
        // below is still the street-stair mouth excavator. Wired to it directly, an interior stair
        // carved 215 air blocks through Marienplatz 11 instead of 100, so the guard stays until a
        // dedicated interior stairwell renderer exists. Do not flip this without re-measuring.
        if (STAIR_GUARD_ON && buildingCoversPoint(lat, lon)) return false;
        boolean interior = s.insideBuilding && false;

        SubwayStairPlan plan = resolveSubwayStairPlan(s, allBuriedTunnels, surfaceWays);
        OsmStructureIndex.OsmStructure tBot = plan.tBot();
        OsmStructureIndex.OsmStructure tTop = plan.tTop();
        int lowOff = plan.lowOff();
        int highOff = plan.highOff();
        boolean startIsBottom = plan.startIsBot();
        double[] chord = tunnelChordProfile(s);
        boolean levelLink = lowOff == highOff;
        if (levelLink && startIsBottom != (chord[0] <= chord[1])) {
            startIsBottom = !startIsBottom;
            OsmStructureIndex.OsmStructure swap = tBot;
            tBot = tTop;
            tTop = swap;
        }

        OsmStructureIndex.OsmNode[] rawPts = orientAndExtendPolyline(
            s.nodes, startIsBottom, 0.0, 0.0);
        double rawLen = Math.max(0.5, chord[2]);
        double botClearM = boreExitDistanceM(rawPts, true, tBot, rawLen);
        double topClearM = boreExitDistanceM(rawPts, false, tTop, rawLen);

        // Lock fixed endpoint elevations (bottomY, topY) across the entire flight
        // so surface terrain slope never adds +1 onto +1 to create +2 step cliffs!
        OsmStructureIndex.OsmNode botNode = startIsBottom ? s.startNode() : s.endNode();
        OsmStructureIndex.OsmNode topNode = startIsBottom ? s.endNode() : s.startNode();
        int botChordY = (int) Math.round(startIsBottom ? chord[0] : chord[1]);
        int topChordY = (int) Math.round(startIsBottom ? chord[1] : chord[0]);

        double[] rawProjForDrop = projectOntoPolyline(rawPts, lat, lon);
        double localFrac = rawLen > 0.01
            ? Math.max(0.0, Math.min(1.0,
                (startIsBottom ? rawProjForDrop[1] : (rawLen - rawProjForDrop[1])) / rawLen))
            : 0.5;
        int chordY = (int) Math.round(chord[0] + (chord[1] - chord[0]) * localFrac);
        int refSurfY = TunnelGeometry.computeReferenceSurfaceY(tunnelSurfY, chordY);
        int localRiverDrop = Math.max(0, chordY - refSurfY);

        int botDatumY = (tBot != null ? tunnelSurfYAtNode(tBot, botNode, botChordY) : botChordY)
            - localRiverDrop;
        int topDatumY = (tTop != null ? tunnelSurfYAtNode(tTop, topNode, topChordY) : topChordY)
            - localRiverDrop;
        int bottomY = botDatumY - lowOff;
        int topY = Math.max(bottomY + (levelLink ? 0 : 1), topDatumY - highOff);
        if (interior) {
            // the flight may not rise above the floor of the building it is in: that is where the
            // building's own slab is, and the old code carved through it
            topY = Math.min(topY, refSurfY);
        }
        int actualRise = topY - bottomY;

        // A flight needs one block of run per block of rise. Its first step may stand right at the
        // edge of the lower passage and its last right at the edge of the upper one, which saves up
        // to STAIR_EDGE_M at each end.
        // Only stairs that are shorter than that use an out-and-back U-turn stairwell + parallel
        // return gallery sized to the full actualRise (up to 48m, within OVERLAP_MARGIN): the loop
        // leaves the stair's own place on the map and can cut through the passages around it.
        double run = rawLen - botClearM - topClearM;
        boolean useReturnGallery = (highOff > 0 && actualRise >= 3
            && run < actualRise - 2.0 * STAIR_EDGE_M);
        double edgeM = highOff > 0 && !useReturnGallery
            ? Math.max(0.0, Math.min(STAIR_EDGE_M, (actualRise - run) / 2.0))
            : 0.0;
        double extendBotM = useReturnGallery
            ? Math.min(48.0, 2.4 + actualRise + 4.4)
            : 0.0;
        double extendTopM = (!useReturnGallery && highOff == 0 && (rawLen - botClearM) < actualRise + 1.5)
            ? Math.min(40.0, (actualRise + 1.5) - (rawLen - botClearM))
            : 0.0;

        OsmStructureIndex.OsmNode[] pts = (extendBotM > 0.05 || extendTopM > 0.05)
            ? orientAndExtendPolyline(s.nodes, startIsBottom, extendBotM, extendTopM)
            : rawPts;

        double[] proj = projectOntoPolyline(pts, lat, lon);
        double dist = proj[0];
        double signedDist = proj[4];
        int segIdx = Math.min(pts.length - 2, Math.max(0, (int) proj[3]));
        double diagFactor = segmentDiagFactor(pts[segIdx], pts[segIdx + 1]);
        double stairInnerHW = innerHW + 0.90 * diagFactor;

        if (!useReturnGallery) {
            if (dist > stairInnerHW + collar + 0.15) return false;
        } else {
            if (signedDist < -(stairInnerHW + collar + 0.15)
                    || signedDist > (stairInnerHW + 3.95)) {
                return false;
            }
        }

        double sAlong = proj[1];
        double effLen = Math.max(1.0, proj[2]);

        if (s.osmId != 0 && tunnelShapeLogged.add(s.osmId)) {
            LOGGER.info("TUNNEL SHAPE: {} '{}' -> SUBWAY_STAIRS "
                + "(layer={}, level={}, lowOff={}b, highOff={}b, rise={}b, rawLen={}m, effLen={}m, escalator={})",
                s.osmId, s.name != null ? s.name : "?",
                s.layer, s.levelTag, lowOff, highOff, actualRise,
                (int) Math.round(rawLen), (int) Math.round(effLen), s.escalator);
        }

        if (useReturnGallery) {
            // Probe exact distance from s = extendBotM toward 0 where pts exits tBot's bore
            double botExitExtM = 0.0;
            if (tBot != null) {
                double hwBot = tunnelInnerHalfWidth(tBot);
                for (double d = 0.25; d <= 3.8; d += 0.25) {
                    double[] ll = pointAtDistanceAlong(pts, Math.max(0.0, extendBotM - d));
                    if (tBot.distanceToLine(ll[0], ll[1]) <= hwBot + 0.05) {
                        botExitExtM = d;
                    } else {
                        break;
                    }
                }
            }
            double sTurnEnd = 2.4;
            double sClimbStart = Math.max(sTurnEnd + 1.0, extendBotM - botExitExtM);
            double topCrossEnd = tTop != null
                ? (effLen - Math.max(0.0, topClearM - 0.65))
                : effLen;
            double topCrossStart = Math.max(sClimbStart + 0.85, topCrossEnd - 2.6);

            // 1. Far turnaround landing (sAlong <= sTurnEnd) or top crossover into tTop:
            //    open full-width landing at topY across both lanes.
            if (sAlong <= sTurnEnd || (sAlong >= topCrossStart && sAlong <= topCrossEnd)) {
                TunnelGeometry.placeSubwayReturnGalleryColumn(
                    osmTunnelWriter(chunk, pos, bx, bz),
                    signedDist, stairInnerHW, (int) Math.round(sAlong),
                    refSurfY, topY, true, s.escalator, waterAbove);
                return false;
            }

            // 2. Parallel side return gallery at topY (strictly above tBot's bore)
            if (signedDist > stairInnerHW && sAlong <= topCrossEnd) {
                TunnelGeometry.placeSubwayReturnGalleryColumn(
                    osmTunnelWriter(chunk, pos, bx, bz),
                    signedDist, stairInnerHW, (int) Math.round(sAlong),
                    refSurfY, topY, false, s.escalator, waterAbove);
            }

            // 3. Main ascending <=1:1 stair flight from sClimbStart (bottomY) -> sTurnEnd (topY),
            //    extending 0.65m into tBot's wall collar at bottomY so the doorway punches cleanly!
            if (dist <= stairInnerHW + collar + 0.15 && sAlong <= sClimbStart + 0.65) {
                double climbLen = Math.max(1.0, sClimbStart - sTurnEnd);
                double u = Math.max(0.0, Math.min(1.0, (sClimbStart - sAlong) / climbLen));
                double exactY = bottomY + actualRise * u;
                double stepDelta = Math.min(1.0, (double) actualRise / climbLen);
                int lowInt = (int) Math.floor(Math.max(bottomY, exactY - 0.5 * stepDelta) + 1e-6);
                int highInt = (int) Math.floor(Math.min(topY, exactY + 0.5 * stepDelta) + 1e-6);
                boolean directionalStair = highInt > lowInt;
                int stepFloorY = directionalStair ? highInt : lowInt;

                Direction uphillDir = worldDirectionFromGeo(
                    pts[segIdx + 1].lat, pts[segIdx + 1].lon,
                    pts[segIdx].lat, pts[segIdx].lon);
                if (directionalStair && diagFactor > 0.15 && dist <= stairInnerHW
                        && isForwardStepBlockedBySideWall(pts, bx, bz, uphillDir, stairInnerHW)) {
                    directionalStair = false;
                    stepFloorY = lowInt;
                }

                TunnelGeometry.placeSubwayStairsColumn(
                    osmTunnelWriter(chunk, pos, bx, bz),
                    dist, stairInnerHW, (int) Math.round(sAlong),
                    refSurfY, stepFloorY, waterAbove,
                    uphillDir, directionalStair, s.escalator, false);
            }
            return false;
        }

        // Standard inline staircase: keep connected bores clear
        if (tBot != null && sAlong < botClearM - 0.35) {
            return false;
        }
        if (tTop != null && sAlong > (effLen - topClearM + 0.35)) {
            return false;
        }

        double climbStart = botClearM - edgeM;
        double climbEnd = Math.max(climbStart + 1.0, effLen - topClearM + edgeM);
        double climbLen = Math.max(1.0, climbEnd - climbStart);
        double u = Math.max(0.0, Math.min(1.0, (sAlong - climbStart) / climbLen));
        double exactY = bottomY + actualRise * u;
        double stepDelta = Math.min(1.0, (double) actualRise / climbLen);
        int lowInt = (int) Math.floor(Math.max(bottomY, exactY - 0.5 * stepDelta) + 1e-6);
        int highInt = (int) Math.floor(Math.min(topY, exactY + 0.5 * stepDelta) + 1e-6);
        boolean directionalStair = highInt > lowInt;
        int stepFloorY = directionalStair ? highInt : lowInt;

        Direction uphillDir = worldDirectionFromGeo(
            pts[segIdx].lat, pts[segIdx].lon,
            pts[segIdx + 1].lat, pts[segIdx + 1].lon);
        if (directionalStair && diagFactor > 0.15 && dist <= stairInnerHW
                && isForwardStepBlockedBySideWall(pts, bx, bz, uphillDir, stairInnerHW)) {
            directionalStair = false;
            stepFloorY = lowInt;
        }

        TunnelGeometry.placeSubwayStairsColumn(
            osmTunnelWriter(chunk, pos, bx, bz),
            dist, stairInnerHW, (int) Math.round(sAlong),
            refSurfY, stepFloorY, waterAbove,
            uphillDir, directionalStair, s.escalator, false);

        return !waterAbove && stepFloorY <= refSurfY
            && stepFloorY + TunnelGeometry.STAIR_AIR_CLEARANCE + 1 >= refSurfY;
    }

    /**
     * Places above-ground {@code highway=steps} across both surface/elevated regimes,
     * always enforcing 4 full blocks of open air clearance ({@code stepY + 1 .. stepY + 4}):
     * <ol>
     *   <li>Multi-level stairs &amp; escalators ({@code level=0;1}, {@code level=1;2}, etc.);</li>
     *   <li>Outdoor sloped hillside / plaza / monument steps.</li>
     * </ol>
     */
    private void placeSurfaceSteps(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx, int bz,
            int lx, int lz,
            int[][] solidYs,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> bridges,
            List<OsmStructureIndex.OsmStructure> surfaceWays,
            double lat, double lon) {
        if (s.tunnel || s.underground || s.indoorUpperLevel) return;
        if (s.nodes == null || s.nodes.length < 2) return;
        OsmBridgeBuilder.Chunk spans = activeChunkBridges.get();
        if (spans != null && spans.owns(s)) return;

        int sy = (solidYs != null && lx >= 0 && lx < 16 && lz >= 0 && lz < 16)
            ? solidYs[lx][lz]
            : rampY(bx, bz, findSolidGround(chunk, pos, bx, bz, tdf.classify(bx, bz).surfaceY));
        int maxY = chunk.getMaxBuildHeight() - 2;
        int minY = chunk.getMinBuildHeight() + 2;

        double baseHW = s.explicitWidth > 0
            ? Math.max(1.1, Math.min(s.explicitWidth / 2.0, 4.0))
            : (s.escalator ? 1.2 : 1.3);
        double hw = baseHW * config.roadWidthScale;

        double[] lb = OsmLayerRules.parseLevelBounds(s.levelTag);
        boolean hasLevelSpan = lb != null && (lb[1] - lb[0]) >= 0.45 && lb[1] > 0.0;

        // ── Regime 1: Multi-Level Floor-to-Floor Stairs (stairs up to a bridge: OsmBridgeBuilder) ──
        if (hasLevelSpan) {
            int startRise, endRise;
            {
                int lowRise = Math.max(0, (int) Math.round(lb[0] * FLOOR_HEIGHT));
                int highRise = Math.max(lowRise + 2, (int) Math.round(lb[1] * FLOOR_HEIGHT));
                boolean sSurf = lowRise == 0
                    && touchesMatchingSurfaceWay(s.startNode(), s, surfaceWays);
                boolean eSurf = lowRise == 0
                    && touchesMatchingSurfaceWay(s.endNode(), s, surfaceWays);
                boolean startIsBottom;
                if (sSurf && !eSurf) startIsBottom = true;
                else if (eSurf && !sSurf) startIsBottom = false;
                else if (s.inclineTag != null
                        && "down".equalsIgnoreCase(s.inclineTag.trim())) {
                    startIsBottom = false;
                } else {
                    startIsBottom = true;
                }
                startRise = startIsBottom ? lowRise : highRise;
                endRise = startIsBottom ? highRise : lowRise;
            }

            boolean startIsBottom = startRise <= endRise;
            int lowRise = Math.min(startRise, endRise);
            int highRise = Math.max(startRise, endRise);
            int verticalRise = Math.max(1, highRise - lowRise);
            double rawLen = Math.max(0.5, bridgeTotalLength(s));

            // Keep elevated bridge/upper-floor node pinned; extend bottom ground run if short
            double extBot = (lowRise == 0 && rawLen < verticalRise)
                ? Math.min(12.0, verticalRise - rawLen)
                : 0.0;
            OsmStructureIndex.OsmNode[] pts = orientAndExtendPolyline(
                s.nodes, startIsBottom, extBot, 0.0);
            double[] proj = projectOntoPolyline(pts, lat, lon);
            double dist = proj[0];
            if (dist > hw + 0.85) return;

            double sAlong = proj[1];
            double effLen = Math.max(1.0, proj[2]);
            int segIdx = Math.min(pts.length - 2, Math.max(0, (int) proj[3]));
            double u = Math.max(0.0, Math.min(1.0, sAlong / effLen));

            int bottomY = sy + lowRise;
            int topY = sy + highRise;
            double exactY = bottomY + (topY - bottomY) * u;
            double stepDelta = Math.min(1.0, (double) verticalRise / effLen);
            int lowInt = (int) Math.floor(Math.max(bottomY, exactY - 0.5 * stepDelta) + 1e-6);
            int highInt = (int) Math.floor(Math.min(topY, exactY + 0.5 * stepDelta) + 1e-6);
            boolean directionalStair = highInt > lowInt;
            int stepY = Math.min(maxY, directionalStair ? highInt : lowInt);

            if (dist > hw) {
                if (s.handrailMode >= 0 && stepY + 1 <= maxY) {
                    if (stepY >= minY) {
                        pos.set(bx, stepY, bz);
                        setOwned(chunk, pos, s.escalator ? POLISHED_ANDESITE : STONE_BRICK, false);
                    }
                    pos.set(bx, stepY + 1, bz);
                    setOwned(chunk, pos,
                        s.escalator
                            ? Blocks.IRON_BARS.defaultBlockState()
                            : Blocks.STONE_BRICK_WALL.defaultBlockState(),
                        false);
                }
                return;
            }

            // Stringer + periodic support piers when outdoors
            if (stepY - 1 >= minY) {
                pos.set(bx, stepY - 1, bz);
                setOwned(chunk, pos, s.escalator ? POLISHED_ANDESITE : STONE_BRICK, false);
            }
            if (!hasLevelSpan && stepY - 2 > sy && dist < 0.7
                    && Math.floorMod((int) Math.round(sAlong), 5) == 0) {
                for (int py = sy + 1; py <= stepY - 2; py++) {
                    pos.set(bx, py, bz);
                    setOwned(chunk, pos, STONE_BRICK, false);
                }
            }

            Direction uphillDir = worldDirectionFromGeo(
                pts[segIdx].lat, pts[segIdx].lon,
                pts[segIdx + 1].lat, pts[segIdx + 1].lon);
            BlockState baseMat = selectOutdoorStepBase(s);
            BlockState tread = directionalStair
                ? (s.escalator
                    ? TunnelGeometry.makeStairState(Blocks.POLISHED_ANDESITE_STAIRS, uphillDir)
                    : stepStairState(baseMat, uphillDir))
                : (s.escalator ? POLISHED_ANDESITE : baseMat);
            pos.set(bx, stepY, bz);
            setOwned(chunk, pos, tread, false);

            // 4 full blocks of open air clearance above every step (punches upper floor slabs cleanly)
            for (int y = stepY + 1;
                    y <= Math.min(maxY, stepY + TunnelGeometry.STAIR_AIR_CLEARANCE);
                    y++) {
                pos.set(bx, y, bz);
                BlockState cur = chunk.getBlockState(pos);
                if (!cur.isAir() && !isWaterBlock(cur)) {
                    setOwned(chunk, pos, AIR, false);
                }
            }
            return;
        }

        // ── Regime 2: Outdoor Hillside / Park / Monument Steps ──
        double limit = s.tunnelShape == TunnelShape.AVALANCHE_GALLERY ? hw + 1.1 : hw + 0.8;
        double[] rawProj = projectOntoPolyline(s.nodes, lat, lon);
        double dist = rawProj[0];
        if (dist > limit) return;
        if (!s.buildingPassage
                && (isInsideAboveGroundBuilding(lat, lon)
                || hasBuildingAbove(chunk, pos, bx, bz, sy))) {
            return;
        }

        OsmStructureIndex.OsmNode n0 = s.startNode();
        OsmStructureIndex.OsmNode n1 = s.endNode();
        double e0 = tdf != null ? tdf.getElevationInterpolated(n0.lat, n0.lon) : sy;
        double e1 = tdf != null ? tdf.getElevationInterpolated(n1.lat, n1.lon) : sy;
        boolean startIsLow;
        if (Math.abs(e1 - e0) >= 0.75) {
            startIsLow = e0 <= e1;
        } else if (s.inclineTag != null && "down".equalsIgnoreCase(s.inclineTag.trim())) {
            startIsLow = false;
        } else {
            startIsLow = true;
        }
        int segIdx = Math.min(s.nodes.length - 2, Math.max(0, (int) rawProj[3]));
        OsmStructureIndex.OsmNode fromN = startIsLow ? s.nodes[segIdx] : s.nodes[segIdx + 1];
        OsmStructureIndex.OsmNode toN = startIsLow ? s.nodes[segIdx + 1] : s.nodes[segIdx];
        Direction uphillDir = worldDirectionFromGeo(fromN.lat, fromN.lon, toN.lat, toN.lon);

        if (dist > hw) {
            boolean wantRail = s.handrailMode > 0
                || (s.handrailMode == 0 && Math.abs(e1 - e0) >= 2.5);
            if (wantRail && sy + 1 <= maxY && dist <= hw + 0.8) {
                BlockState baseMat = selectOutdoorStepBase(s);
                BlockState rail = (baseMat == OAK_PLANKS || baseMat == SPRUCE_PLANKS)
                    ? Blocks.OAK_FENCE.defaultBlockState()
                    : Blocks.STONE_BRICK_WALL.defaultBlockState();
                pos.set(bx, sy + 1, bz);
                if (chunk.getBlockState(pos).isAir()) {
                    setOwned(chunk, pos, rail, false);
                }
            }
            return;
        }

        // Check downhill neighbour ground Y so every +1 terrain rise becomes a smooth StairBlock
        int downLx = lx - uphillDir.getStepX();
        int downLz = lz - uphillDir.getStepZ();
        int downY;
        if (solidYs != null && downLx >= 0 && downLx < 16 && downLz >= 0 && downLz < 16) {
            downY = solidYs[downLx][downLz];
        } else if (tdf != null) {
            downY = tdf.classify(bx - uphillDir.getStepX(), bz - uphillDir.getStepZ()).surfaceY;
        } else {
            downY = sy;
        }

        BlockState baseMat = selectOutdoorStepBase(s);
        if (sy > downY) {
            if (sy - 1 >= minY) {
                pos.set(bx, sy - 1, bz);
                setOwned(chunk, pos, baseMat, false);
            }
            pos.set(bx, sy, bz);
            setOwned(chunk, pos, stepStairState(baseMat, uphillDir), false);
        } else {
            pos.set(bx, sy, bz);
            setOwned(chunk, pos, baseMat, false);
        }

        if (s.buildingPassage && s.tunnelShape != TunnelShape.AVALANCHE_GALLERY) {
            carveBuildingPassage(chunk, pos, bx, bz, sy, dist, hw, bridges, lat, lon);
        } else {
            // 4 full blocks of open air clearance above outdoor steps
            clearSafe(chunk, pos, bx, bz, sy, TunnelGeometry.STAIR_AIR_CLEARANCE);
        }
        applyAvalancheGalleryIfNeeded(chunk, pos, bx, bz, sy, s, lat, lon, hw, false);
    }

    private static BlockState selectOutdoorStepBase(
            OsmStructureIndex.OsmStructure s) {
        String raw = s.surface != null ? s.surface : s.material;
        if (raw != null) {
            return switch (raw.trim().toLowerCase()) {
                case "wood", "timber" -> OAK_PLANKS;
                case "brick", "bricks" -> BRICK;
                case "cobblestone", "sett", "unhewn_cobblestone" -> COBBLESTONE;
                case "asphalt", "concrete" -> POLISHED_ANDESITE;
                case "sandstone" -> SANDSTONE;
                case "granite", "marble" -> SMOOTH_QUARTZ;
                default -> STONE_BRICK;
            };
        }
        return STONE_BRICK;
    }

    private void placeFootway(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> bridges,
            double lat,double lon){
        if(s.tunnel||s.underground||s.indoorUpperLevel)
            return;
        double baseHW=s.buildingPassage
            ?Math.max(1.5,s.explicitWidth>0
                ?Math.min(s.explicitWidth/2.0,4.0):1.5)
            :1.0;
        double hw=baseHW*config.roadWidthScale;
        double limit=s.tunnelShape
            ==TunnelShape.AVALANCHE_GALLERY?hw+1.1:hw;
        double dist=s.distanceToLine(lat,lon);
        if(dist>limit)return;
        if(!s.buildingPassage
                &&(isInsideAboveGroundBuilding(lat,lon)
                ||hasBuildingAbove(chunk,pos,bx,bz,sy)))
            return;
        if(dist<=hw){
            BlockState footOverride = OsmBlockMappingRegistry.resolveTagOverride(
                OsmBlockMappingRegistry.ROLE_FOOTWAY_SURFACE, s.rawTags);
            BlockState sf;
            if(footOverride!=null)
                sf=footOverride;
            else if(s.type==OsmStructureIndex
                    .StructureType.CYCLEWAY)
                sf=RED_CONCRETE;
            else if(s.surface!=null)
                sf=switch(s.surface.toLowerCase()){
                    case "asphalt"->ROAD_SMOOTH;
                    case "paving_stones"->STONE_BRICK;
                    case "gravel"->ROAD_GRAVEL;
                    default->ROAD_DIRT;};
            else sf=s.buildingPassage
                ?STONE_BRICK:ROAD_DIRT;
            pos.set(bx,sy,bz);
            setOwned(chunk, pos,sf,false);
            if(s.buildingPassage
                    &&s.tunnelShape
                    !=TunnelShape.AVALANCHE_GALLERY)
                carveBuildingPassage(chunk,pos,bx,bz,sy,
                    dist,hw,bridges,lat,lon);
            else clearSafe(chunk,pos,bx,bz,sy,1);}
        applyAvalancheGalleryIfNeeded(
            chunk,pos,bx,bz,sy,s,lat,lon,hw,false);}

    private void placeLinearBarrier(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            BlockState blk,int h){
        if(s.underground||s.indoorUpperLevel)return;
        if(s.distanceToLine(lat,lon)>0.8)return;
        if(isInsideAboveGroundBuilding(lat,lon)
                ||hasBuildingAbove(chunk,pos,bx,bz,sy))
            return;
        for(int y=1;y<=h;y++){
            pos.set(bx,sy+y,bz);
            setOwned(chunk, pos,blk,false);}}

    // ================================================================
    // LAND USE + TREE CORRIDOR PROTECTION
    // ================================================================

    private boolean countsForTreeTransportCheck(
            OsmStructureIndex.OsmStructure s){
        if(s==null||s.tunnel||s.underground)return false;
        return s.type==OsmStructureIndex
                .StructureType.ROAD
            ||s.type==OsmStructureIndex
                .StructureType.BRIDGE;}

    private double transportHalfWidthForTrees(
            OsmStructureIndex.OsmStructure s){
        if(s==null)return 0.0;
        if(s.type==OsmStructureIndex
                .StructureType.BRIDGE){
            if(s.isRailBridge)return 2.5;
            return roadHW(
                s.subType!=null
                ?s.subType:"secondary",s.lanes)
                *config.roadWidthScale;}
        if(s.type==OsmStructureIndex
                .StructureType.ROAD)
            return roadHW(s.subType,s.lanes)
                *config.roadWidthScale;
        return 0.0;}

    private double nearestSegmentAngleDeg(
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s==null||s.nodes==null
                ||s.nodes.length<2)return 0.0;
        int best=0;double min=Double.MAX_VALUE;
        for(int i=0;i<s.nodes.length-1;i++){
            double d=OsmStructureIndex.OsmStructure
                .ptSegDist(lat,lon,
                    s.nodes[i].lat,s.nodes[i].lon,
                    s.nodes[i+1].lat,s.nodes[i+1].lon)
                *111320.0;
            if(d<min){min=d;best=i;}}
        OsmStructureIndex.OsmNode a=s.nodes[best];
        OsmStructureIndex.OsmNode b=s.nodes[best+1];
        double meanLat=(a.lat+b.lat)*0.5;
        double dx=(b.lon-a.lon)*111320.0
            *Math.cos(Math.toRadians(meanLat));
        double dz=(b.lat-a.lat)*111320.0;
        double ang=Math.toDegrees(Math.atan2(dz,dx));
        while(ang<0.0)ang+=180.0;
        while(ang>=180.0)ang-=180.0;
        return ang;}

    private double signedDistanceToNearestSegmentMeters(
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s==null||s.nodes==null
                ||s.nodes.length<2)
            return Double.MAX_VALUE;
        int best=0;double min=Double.MAX_VALUE;
        for(int i=0;i<s.nodes.length-1;i++){
            double d=OsmStructureIndex.OsmStructure
                .ptSegDist(lat,lon,
                    s.nodes[i].lat,s.nodes[i].lon,
                    s.nodes[i+1].lat,s.nodes[i+1].lon)
                *111320.0;
            if(d<min){min=d;best=i;}}
        OsmStructureIndex.OsmNode a=s.nodes[best];
        OsmStructureIndex.OsmNode b=s.nodes[best+1];
        double meanLat=(a.lat+b.lat)*0.5;
        double vx=(b.lon-a.lon)*111320.0
            *Math.cos(Math.toRadians(meanLat));
        double vz=(b.lat-a.lat)*111320.0;
        double px=(lon-a.lon)*111320.0
            *Math.cos(Math.toRadians(meanLat));
        double pz=(lat-a.lat)*111320.0;
        double len=Math.sqrt(vx*vx+vz*vz);
        if(len<1e-9)return 0.0;
        return(vx*pz-vz*px)/len;}

    private boolean isTooCloseToTransportForTree(
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        for(OsmStructureIndex.OsmStructure r:roads){
            if(!countsForTreeTransportCheck(r))continue;
            double hw=transportHalfWidthForTrees(r);
            if(r.distanceToLine(lat,lon)
                    <=hw+TREE_TRANSPORT_CLEARANCE_M)
                return true;}
        for(OsmStructureIndex.OsmStructure b:bridges){
            if(!countsForTreeTransportCheck(b))continue;
            double hw=transportHalfWidthForTrees(b);
            if(b.distanceToLine(lat,lon)
                    <=hw+TREE_TRANSPORT_CLEARANCE_M)
                return true;}
        return false;}

    private boolean isBetweenParallelTransportWays(
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        List<OsmStructureIndex.OsmStructure>
            nearby=new ArrayList<>();
        for(OsmStructureIndex.OsmStructure r:roads){
            if(!countsForTreeTransportCheck(r))continue;
            double hw=transportHalfWidthForTrees(r);
            if(r.distanceToLine(lat,lon)
                    <=hw+TREE_CORRIDOR_BUFFER_M)
                nearby.add(r);}
        for(OsmStructureIndex.OsmStructure b:bridges){
            if(!countsForTreeTransportCheck(b))continue;
            double hw=transportHalfWidthForTrees(b);
            if(b.distanceToLine(lat,lon)
                    <=hw+TREE_CORRIDOR_BUFFER_M)
                nearby.add(b);}
        if(nearby.size()<2)return false;
        for(int i=0;i<nearby.size();i++){
            OsmStructureIndex.OsmStructure a=
                nearby.get(i);
            double angA=nearestSegmentAngleDeg(
                a,lat,lon);
            double sdA=
                signedDistanceToNearestSegmentMeters(
                    a,lat,lon);
            for(int j=i+1;j<nearby.size();j++){
                OsmStructureIndex.OsmStructure b=
                    nearby.get(j);
                if(a.osmId!=0&&b.osmId!=0
                        &&a.osmId==b.osmId)continue;
                double angB=nearestSegmentAngleDeg(
                    b,lat,lon);
                double rawDiff=Math.abs(angA-angB);
                if(rawDiff>180.0)rawDiff=360.0-rawDiff;
                double parallelDiff=Math.min(
                    rawDiff,180.0-rawDiff);
                if(parallelDiff>
                        PARALLEL_ANGLE_TOLERANCE_DEG)
                    continue;
                double sdB=
                    signedDistanceToNearestSegmentMeters(
                        b,lat,lon);
                if(rawDiff>90.0)sdB=-sdB;
                boolean between=
                    (sdA<0.0&&sdB>0.0)
                    ||(sdA>0.0&&sdB<0.0)
                    ||Math.abs(sdA)<0.75
                    ||Math.abs(sdB)<0.75;
                if(between)return true;}}
        return false;}

    private boolean shouldBlockTreeAt(double lat,
            double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        return isTooCloseToTransportForTree(
                lat,lon,roads,bridges)
            ||isBetweenParallelTransportWays(
                lat,lon,roads,bridges);}

    private void placePark(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        if(isInsideAboveGroundBuilding(lat,lon)
                ||hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        if(c.getBlockState(p).isAir())return;
        String sub=(s!=null&&s.subType!=null)?s.subType:"park";
        // Carto Description rule:
        // - pitch / fairway / green / track: clean mowed sports turf, zero trees or random patterns.
        // - marketplace: clean paved square.
        if("marketplace".equals(sub)){
            BlockState pave=(s.surface!=null&&!s.surface.isEmpty())
                ?roadSurf("pedestrian",s.surface):STONE_BRICK;
            setOwned(c,p,pave,false);
            clearSafe(c,p,bx,bz,sy,1);
            return;
        }
        setOwned(c, p,GRASS_BLOCK,false);
        if("pitch".equals(sub)){
            clearSafe(c,p,bx,bz,sy,2);
            return;
        }
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(s!=null&&s.type==OsmStructureIndex.StructureType.GARDEN){
            int gk=h%18;
            if(gk<4){
                p.set(bx,sy+1,bz);
                setOwned(c,p,pickF(h),false);
            }else if(gk<7){
                p.set(bx,sy+1,bz);
                setOwned(c,p,SHORT_GRASS,false);
            }else if(gk==7){
                placeSpeciesTree(c,p,bx,bz,sy,h,lat,lon,roads,bridges,"broadleaved");
            }
            return;
        }
        int pk=h%40;
        if(pk<2){
            p.set(bx,sy+1,bz);
            setOwned(c, p,pickF(h),false);}
        else if(pk<7){
            p.set(bx,sy+1,bz);
            setOwned(c, p,SHORT_GRASS,false);}
        else if(pk==8)
            placeSpeciesTree(c,p,bx,bz,sy,h,lat,lon,
                roads,bridges,"mixed");}

    private void placeFarmland(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges){
        if(isInsideAboveGroundBuilding(lat,lon)
                ||hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        if(c.getBlockState(p).isAir())return;
        String sub=(s!=null&&s.subType!=null)?s.subType:"farmland";
        int h=TerraDensityFunctions.blockHash(bx,bz);
        switch(sub){
            case "orchard"->{
                // Carto Description: "planted trees or shrubs maintained for food production"
                setOwned(c,p,GRASS_BLOCK,false);
                if(Math.floorMod(bx,5)==2&&Math.floorMod(bz,5)==2){
                    placeOrchardTree(c,p,bx,bz,sy,h,lat,lon,roads,bridges);
                }else if(h%7==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,SHORT_GRASS,false);
                }
            }
            case "vineyard"->{
                // Carto Description: "a piece of land where grapes are grown"
                setOwned(c,p,GRASS_BLOCK,false);
                if(Math.floorMod(bz,3)==0&&!shouldBlockTreeAt(lat,lon,roads,bridges)){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,Math.floorMod(bx,4)==0?OAK_FENCE:OAK_LEAVES,false);
                }
            }
            case "plant_nursery"->{
                // Carto Description: "live plants and trees grown for sale"
                setOwned(c,p,Blocks.PODZOL.defaultBlockState(),false);
                if(h%5==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,OAK_LEAVES,false);
                }else if(h%7==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,pickF(h),false);
                }
            }
            case "farmyard"->{
                // Carto Description: "area of land with farm buildings (barnyard, courtyard)"
                setOwned(c,p,Blocks.COARSE_DIRT.defaultBlockState(),false);
                clearSafe(c,p,bx,bz,sy,1);
            }
            default->{
                // Carto Description: "tillage (arable land used for growing crops)"
                setOwned(c,p,FARMLAND_BLOCK,false);
                int polySeed=s!=null?hashOsmId(s.osmId):0;
                BlockState crop=switch(Math.floorMod(polySeed,3)){
                    case 0->WHEAT_BLOCK;
                    case 1->Blocks.CARROTS.defaultBlockState();
                    default->Blocks.POTATOES.defaultBlockState();
                };
                if(h%6!=0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,crop,false);
                }
            }
        }}

    private void placeForest(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        if(isInsideAboveGroundBuilding(lat,lon)
                ||hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        if(c.getBlockState(p).isAir())return;
        String leafType=(s!=null&&s.rawTags!=null)?s.rawTags.get("leaf_type"):null;
        if(leafType==null||leafType.isBlank()){
            double temp=sampleClimateTemp(lat,lon);
            leafType=temp<5.5?"needleleaved":(temp<11.0?"mixed":"broadleaved");
        }
        int h=TerraDensityFunctions.blockHash(bx,bz);
        boolean conifer="needleleaved".equalsIgnoreCase(leafType);
        setOwned(c, p,(conifer&&h%5==0)?Blocks.PODZOL.defaultBlockState():GRASS_BLOCK,false);
        if(h%7==0)placeSpeciesTree(c,p,bx,bz,sy,h,lat,lon,
            roads,bridges,leafType);
        else if(h%4==0){
            p.set(bx,sy+1,bz);
            setOwned(c, p,conifer?Blocks.FERN.defaultBlockState():SHORT_GRASS,false);}}

    private void placeMeadow(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s){
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        if(c.getBlockState(p).isAir())return;
        String sub=(s!=null&&s.subType!=null)?s.subType:"meadow";
        int h=TerraDensityFunctions.blockHash(bx,bz);
        switch(sub){
            case "scrub","heath"->{
                // Carto Description: "uncultivated land covered with bushes, shrubs or stunted trees"
                setOwned(c,p,h%6==0?Blocks.COARSE_DIRT.defaultBlockState():GRASS_BLOCK,false);
                if(h%9==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,"heath".equals(sub)?SPRUCE_LEAVES:OAK_LEAVES,false);
                }else if(h%5==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,SHORT_GRASS,false);
                }
            }
            case "flowerbed"->{
                // Carto Description: "area designated for flowers"
                setOwned(c,p,GRASS_BLOCK,false);
                if(h%3!=0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,pickF(h),false);
                }
            }
            case "cemetery","grave_yard"->{
                // Carto Description: "place for burials"
                setOwned(c,p,GRASS_BLOCK,false);
                if(Math.floorMod(bx,4)==1&&Math.floorMod(bz,5)==2&&h%3!=0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,STONE_WALL,false);
                }
            }
            default->{
                setOwned(c,p,GRASS_BLOCK,false);
                if(h%5==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,SHORT_GRASS,false);
                }else if("meadow".equals(sub)&&h%16==0){
                    p.set(bx,sy+1,bz);
                    setOwned(c,p,pickF(h),false);
                }
            }
        }}

    private void placeParking(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s){
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        BlockState surf=(s!=null&&s.surface!=null&&!s.surface.isEmpty())
            ?roadSurf("service",s.surface):PARKING_BLOCK;
        p.set(bx,sy,bz);
        // Clean solid parking surface matching Carto Description — zero h%8 white polka-dots!
        setOwned(c, p,surf,false);
        clearSafe(c,p,bx,bz,sy,1);}

    private void placeStreetLamp(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.nodes.length==0)return;
        double dL=(lat-s.nodes[0].lat)*111320.0;
        double dN=(lon-s.nodes[0].lon)*111320.0
            *Math.cos(Math.toRadians(lat));
        if(Math.sqrt(dL*dL+dN*dN)>1.0)return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        int my=c.getMaxBuildHeight()-2;
        // Era-aware street lighting:
        //   before 1800 — no street lamps at all
        //   1800-1880   — gas lamps: short oak post + lantern
        //   after 1880  — electric: iron pole + sea lantern
        int lampYear=net.buildtheearth.terraplusplus
            .generator.historical.TerraTimeManager
            .isTimeEnabled()
            ?net.buildtheearth.terraplusplus.generator
                .historical.TerraTimeManager
                .getCurrentYear()
            :9999;
        if(lampYear<1800)return;
        if(lampYear<1880){
            for(int y=1;y<=2&&sy+y<=my;y++){
                p.set(bx,sy+y,bz);
                setOwned(c, p,OAK_FENCE,false);}
            if(sy+3<=my){
                p.set(bx,sy+3,bz);
                setOwned(c, p,LANTERN,false);}
            return;}
        for(int y=1;y<=4&&sy+y<=my;y++){
            p.set(bx,sy+y,bz);
            setOwned(c, p,IRON_BARS,false);}
        if(sy+5<=my){
            p.set(bx,sy+5,bz);
            setOwned(c, p,SEA_LANTERN,false);}}

    private BuildingStyle applyTagMappingOverrides(
            BuildingStyle base,
            OsmStructureIndex.OsmStructure s) {
        if (s == null || s.rawTags == null || s.rawTags.isEmpty()) return base;
        BlockState wall = OsmBlockMappingRegistry.resolveTagOverride(
            OsmBlockMappingRegistry.ROLE_BUILDING_WALL, s.rawTags);
        BlockState roof = OsmBlockMappingRegistry.resolveTagOverride(
            OsmBlockMappingRegistry.ROLE_BUILDING_ROOF, s.rawTags);
        BlockState floor = OsmBlockMappingRegistry.resolveTagOverride(
            OsmBlockMappingRegistry.ROLE_BUILDING_FLOOR, s.rawTags);
        BlockState found = OsmBlockMappingRegistry.resolveTagOverride(
            OsmBlockMappingRegistry.ROLE_BUILDING_FOUNDATION, s.rawTags);
        if (wall == null && roof == null && floor == null && found == null) return base;
        return new BuildingStyle(
            wall != null ? wall : base.wall(),
            base.wallAccent(),
            base.cornerPillar(),
            floor != null ? floor : base.floor(),
            base.ceiling(),
            roof != null ? roof : base.roof(),
            base.windowBlock(),
            base.doorLower(),
            base.doorUpper(),
            found != null ? found : base.foundation(),
            base.interiorLight(),
            base.stepBlock(),
            base.roofType());
    }

    private boolean isMappedEntranceDoor(
            double lat, double lon,
            OsmStructureIndex.OsmStructure s) {
        if (s == null || s.entranceNodes == null || s.entranceNodes.length == 0) return false;
        double cos = Math.cos(Math.toRadians(lat));
        for (OsmStructureIndex.OsmNode e : s.entranceNodes) {
            double dLat = (lat - e.lat) * 111320.0;
            double dLon = (lon - e.lon) * 111320.0 * cos;
            if (dLat * dLat + dLon * dLon <= 1.56) { // <= 1.25m from OSM entrance=* node
                return true;
            }
        }
        return false;
    }

    private double[] wayUnitTangentWorld(
            OsmStructureIndex.OsmStructure way,
            double lat, double lon) {
        if (way == null || way.nodes == null || way.nodes.length < 2) {
            return new double[]{1.0, 0.0};
        }
        int bestSeg = 0;
        double bestD2 = Double.MAX_VALUE;
        double cos = Math.cos(Math.toRadians(lat));
        double qx = lon * 111320.0 * cos;
        double qz = -lat * 111320.0;
        for (int i = 0; i < way.nodes.length - 1; i++) {
            double ax = way.nodes[i].lon * 111320.0 * cos;
            double az = -way.nodes[i].lat * 111320.0;
            double bx = way.nodes[i + 1].lon * 111320.0 * cos;
            double bz = -way.nodes[i + 1].lat * 111320.0;
            double vx = bx - ax, vz = bz - az;
            double len2 = vx * vx + vz * vz;
            double t = len2 > 1e-9 ? Math.max(0.0, Math.min(1.0, ((qx - ax) * vx + (qz - az) * vz) / len2)) : 0.0;
            double dx = qx - (ax + t * vx), dz = qz - (az + t * vz);
            double d2 = dx * dx + dz * dz;
            if (d2 < bestD2) {
                bestD2 = d2;
                bestSeg = i;
            }
        }
        OsmStructureIndex.OsmNode n0 = way.nodes[bestSeg];
        OsmStructureIndex.OsmNode n1 = way.nodes[bestSeg + 1];
        double dx, dz;
        if (tdf != null) {
            double[] p0 = tdf.fromGeo(n0.lat, n0.lon);
            double[] p1 = tdf.fromGeo(n1.lat, n1.lon);
            if (p0 != null && p1 != null && Double.isFinite(p0[0]) && Double.isFinite(p1[0])) {
                dx = p1[0] - p0[0];
                dz = p1[1] - p0[1];
            } else {
                dx = (n1.lon - n0.lon) * 111320.0 * cos;
                dz = -(n1.lat - n0.lat) * 111320.0;
            }
        } else {
            dx = (n1.lon - n0.lon) * 111320.0 * cos;
            dz = -(n1.lat - n0.lat) * 111320.0;
        }
        double len = Math.hypot(dx, dz);
        return len > 1e-6 ? new double[]{dx / len, dz / len} : new double[]{1.0, 0.0};
    }

    private boolean isClearRoadsideCurbCandidate(
            int candBx, int candBz,
            double fallbackRefLat, double fallbackRefLon,
            double rawX, double rawZ,
            List<OsmStructureIndex.OsmStructure> roads) {
        double cLat, cLon;
        if (tdf != null) {
            double[] geo = tdf.toGeo(candBx, candBz);
            if (geo == null || Double.isNaN(geo[0]) || Double.isNaN(geo[1])) return false;
            cLon = geo[0];
            cLat = geo[1];
        } else {
            double cos = Math.max(0.1, Math.cos(Math.toRadians(fallbackRefLat)));
            cLon = fallbackRefLon + ((candBx + 0.5) - rawX) / (111320.0 * cos);
            cLat = fallbackRefLat - ((candBz + 0.5) - rawZ) / 111320.0;
        }
        if (isInsideAboveGroundBuilding(cLat, cLon) && !isOnlyInsideStationOrCanopy(cLat, cLon)) {
            return false;
        }
        if (roads != null) {
            for (OsmStructureIndex.OsmStructure r : roads) {
                if (r.tunnel || r.underground || r.indoorUpperLevel) continue;
                if (r.type != OsmStructureIndex.StructureType.ROAD) continue;
                double hw = roadHWFor(r) * config.roadWidthScale;
                if (r.distanceToLine(cLat, cLon) <= hw - 0.30) {
                    return false;
                }
            }
        }
        return true;
    }

    private int[] resolveCurbsideAnchor(
            OsmStructureIndex.OsmNode n,
            double rawX, double rawZ,
            List<OsmStructureIndex.OsmStructure> roads) {
        int baseBx = (int) Math.floor(rawX);
        int baseBz = (int) Math.floor(rawZ);
        if (roads == null || roads.isEmpty()) return new int[]{baseBx, baseBz};

        OsmStructureIndex.OsmStructure primaryRoad = null;
        OsmStructureIndex.OsmStructure crossingRoad = null;
        double bestDist = Double.MAX_VALUE;
        for (OsmStructureIndex.OsmStructure r : roads) {
            if (r.tunnel || r.underground || r.indoorUpperLevel) continue;
            if (r.type != OsmStructureIndex.StructureType.ROAD) continue;
            double hw = roadHWFor(r) * config.roadWidthScale;
            double d = r.distanceToLine(n.lat, n.lon);
            if (d <= hw - 0.25) {
                if (d < bestDist) {
                    crossingRoad = primaryRoad;
                    primaryRoad = r;
                    bestDist = d;
                } else if (crossingRoad == null) {
                    crossingRoad = r;
                }
            }
        }
        if (primaryRoad == null) {
            return new int[]{baseBx, baseBz};
        }

        double hw0 = roadHWFor(primaryRoad) * config.roadWidthScale;
        double hw1 = crossingRoad != null ? roadHWFor(crossingRoad) * config.roadWidthScale : hw0;
        double[] tan = wayUnitTangentWorld(primaryRoad, n.lat, n.lon);
        double tx = tan[0], tz = tan[1];
        double nx = -tz, nz = tx;

        double side1 = hw0 + 1.25;
        double along1 = hw1 + 1.25;
        double side2 = hw0 + 2.35;
        double along2 = hw1 + 2.35;
        double[][] offsets = new double[][]{
            { nx * side1,  nz * side1},
            {-nx * side1, -nz * side1},
            { tx * along1 + nx * side1,  tz * along1 + nz * side1},
            {-tx * along1 + nx * side1, -tz * along1 + nz * side1},
            { tx * along1 - nx * side1,  tz * along1 - nz * side1},
            {-tx * along1 - nx * side1, -tz * along1 - nz * side1},
            { tx * along2 + nx * side2,  tz * along2 + nz * side2},
            {-tx * along2 + nx * side2, -tz * along2 + nz * side2},
            { tx * along2 - nx * side2,  tz * along2 - nz * side2},
            {-tx * along2 - nx * side2, -tz * along2 - nz * side2}
        };
        for (double[] off : offsets) {
            int cBx = (int) Math.floor(rawX + off[0]);
            int cBz = (int) Math.floor(rawZ + off[1]);
            if (isClearRoadsideCurbCandidate(cBx, cBz, n.lat, n.lon, rawX, rawZ, roads)) {
                return new int[]{cBx, cBz};
            }
        }
        return new int[]{
            (int) Math.floor(rawX + nx * side1),
            (int) Math.floor(rawZ + nz * side1)
        };
    }

    private Direction parseExplicitOsmDirection(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) return null;
        String raw = tags.get("direction");
        if (raw == null || raw.isBlank()) return null;
        String norm = raw.trim().toUpperCase(java.util.Locale.ROOT);
        switch (norm) {
            case "N", "NORTH", "NNE", "NNW": return Direction.NORTH;
            case "E", "EAST", "ENE", "ESE", "NE", "SE": return Direction.EAST;
            case "S", "SOUTH", "SSE", "SSW": return Direction.SOUTH;
            case "W", "WEST", "WNW", "WSW", "NW", "SW": return Direction.WEST;
            default: break;
        }
        try {
            double deg = Double.parseDouble(norm);
            double wrapped = ((deg % 360.0) + 360.0) % 360.0;
            if (wrapped >= 315.0 || wrapped < 45.0) return Direction.NORTH;
            if (wrapped < 135.0) return Direction.EAST;
            if (wrapped < 225.0) return Direction.SOUTH;
            return Direction.WEST;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Direction resolveNodeWayFacing(
            OsmStructureIndex.OsmStructure nodeStruct,
            double lat, double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> railways,
            boolean useRailways) {
        Direction explicit = parseExplicitOsmDirection(nodeStruct.rawTags);
        if (explicit != null) return explicit;

        List<OsmStructureIndex.OsmStructure> pool = useRailways ? railways : roads;
        if (pool == null || pool.isEmpty()) return null;

        OsmStructureIndex.OsmStructure nearest = null;
        double bestDist = 18.0;
        for (OsmStructureIndex.OsmStructure w : pool) {
            if (w == null || w.tunnel || w.underground || w.indoorUpperLevel || w.nodes == null || w.nodes.length < 2) {
                continue;
            }
            double d = w.distanceToLine(lat, lon);
            if (d < bestDist) {
                bestDist = d;
                nearest = w;
            }
        }
        if (nearest == null) return null;

        double cos = Math.cos(Math.toRadians(lat));
        double qx, qz;
        boolean useTdf = false;
        if (tdf != null) {
            double[] qxy = tdf.fromGeo(lat, lon);
            if (qxy != null && Double.isFinite(qxy[0]) && Double.isFinite(qxy[1])) {
                qx = qxy[0];
                qz = qxy[1];
                useTdf = true;
            } else {
                qx = lon * 111320.0 * cos;
                qz = -lat * 111320.0;
            }
        } else {
            qx = lon * 111320.0 * cos;
            qz = -lat * 111320.0;
        }
        double bestVx = 0.0, bestVz = 0.0, bestSegD2 = Double.MAX_VALUE;
        for (int i = 0; i < nearest.nodes.length - 1; i++) {
            double ax, az, bx2, bz2;
            if (useTdf) {
                double[] p0 = tdf.fromGeo(nearest.nodes[i].lat, nearest.nodes[i].lon);
                double[] p1 = tdf.fromGeo(nearest.nodes[i + 1].lat, nearest.nodes[i + 1].lon);
                if (p0 != null && p1 != null && Double.isFinite(p0[0]) && Double.isFinite(p1[0])) {
                    ax = p0[0]; az = p0[1];
                    bx2 = p1[0]; bz2 = p1[1];
                } else {
                    ax = nearest.nodes[i].lon * 111320.0 * cos;
                    az = -nearest.nodes[i].lat * 111320.0;
                    bx2 = nearest.nodes[i + 1].lon * 111320.0 * cos;
                    bz2 = -nearest.nodes[i + 1].lat * 111320.0;
                }
            } else {
                ax = nearest.nodes[i].lon * 111320.0 * cos;
                az = -nearest.nodes[i].lat * 111320.0;
                bx2 = nearest.nodes[i + 1].lon * 111320.0 * cos;
                bz2 = -nearest.nodes[i + 1].lat * 111320.0;
            }
            double sx = bx2 - ax, sz = bz2 - az;
            double len2 = sx * sx + sz * sz;
            double t = len2 > 1e-9 ? Math.max(0.0, Math.min(1.0, ((qx - ax) * sx + (qz - az) * sz) / len2)) : 0.0;
            double px = ax + t * sx, pz = az + t * sz;
            double vx = px - qx, vz = pz - qz;
            double d2 = vx * vx + vz * vz;
            if (d2 < bestSegD2) {
                bestSegD2 = d2;
                bestVx = vx;
                bestVz = vz;
            }
        }
        if (bestSegD2 < 0.16) {
            double[] tan = wayUnitTangentWorld(nearest, lat, lon);
            bestVx = -tan[1];
            bestVz = tan[0];
        }
        if (Math.abs(bestVx) >= Math.abs(bestVz)) {
            return bestVx >= 0.0 ? Direction.EAST : Direction.WEST;
        }
        return bestVz >= 0.0 ? Direction.SOUTH : Direction.NORTH;
    }

    private BlockState orientNodeBlockState(BlockState st, Direction facingTowardWay) {
        if (st == null || facingTowardWay == null) return st;
        if (st.getBlock() instanceof StairBlock) {
            // Minecraft StairBlock.FACING is the raised backrest side; opposite faces the path!
            return st.setValue(StairBlock.FACING, facingTowardWay.getOpposite());
        }
        if (st.hasProperty(net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING)) {
            return st.setValue(net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING, facingTowardWay);
        }
        return st;
    }

    /** Trace switch for node-prefab placement: -Dterra.nodeDebug=true prints why a prop was dropped. */
    private static final boolean NODE_DBG = Boolean.getBoolean("terra.nodeDebug");
    private static void nd(String why, Object tags) {
        if (NODE_DBG) System.out.println("NODEDBG " + why + " " + tags);
    }

    private void placeNodeFeature(
            ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx, int bz, int sy,
            OsmStructureIndex.OsmStructure s,
            double lat, double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> railways) {
        if (s == null || s.nodes == null || s.nodes.length == 0) return;
        OsmBlockMappingRegistry.NodePrefabRule rule =
            OsmBlockMappingRegistry.resolveNodePrefab(s.rawTags);
        if (rule == null) { nd("no-rule", s.rawTags); return; }

        // Exact 1x1 block anchor (with smart curb-sliding for traffic signals on road centerlines
        // and ballast-shoulder offset for rail switches so rail tracks remain unbroken).
        OsmStructureIndex.OsmNode n = s.nodes[0];
        double rawX, rawZ;
        boolean hasTdf = false;
        if (tdf != null) {
            double[] xy = tdf.fromGeo(n.lat, n.lon);
            if (xy != null && Double.isFinite(xy[0]) && Double.isFinite(xy[1])) {
                rawX = xy[0];
                rawZ = xy[1];
                hasTdf = true;
            } else {
                rawX = (bx + 0.5) - (lon - n.lon) * 111320.0 * Math.cos(Math.toRadians(lat));
                rawZ = (bz + 0.5) + (lat - n.lat) * 111320.0;
            }
        } else {
            rawX = (bx + 0.5) - (lon - n.lon) * 111320.0 * Math.cos(Math.toRadians(lat));
            rawZ = (bz + 0.5) + (lat - n.lat) * 111320.0;
        }

        int targetBx = (int) Math.floor(rawX);
        int targetBz = (int) Math.floor(rawZ);
        if (rule.snapToRoadsideCurb()) {
            int[] curb = resolveCurbsideAnchor(n, rawX, rawZ, roads);
            targetBx = curb[0];
            targetBz = curb[1];
        } else if ("rail_switch".equalsIgnoreCase(rule.subType()) && railways != null) {
            for (OsmStructureIndex.OsmStructure rw : railways) {
                if (rw.tunnel || rw.underground) continue;
                if (rw.distanceToLine(n.lat, n.lon) < 0.85) {
                    double[] tan = wayUnitTangentWorld(rw, n.lat, n.lon);
                    targetBx = (int) Math.floor(rawX - tan[1] * 1.35);
                    targetBz = (int) Math.floor(rawZ + tan[0] * 1.35);
                    break;
                }
            }
        }

        // Orientation is resolved from the NODE (not the column) so every column of a
        // multi-block prefab agrees on which way "front" points.
        Direction wayFacing = rule.autoOrientToWay()
            ? resolveNodeWayFacing(s, n.lat, n.lon, roads, railways, rule.allowOnRailway())
            : null;

        // A footprint prefab is written column by column: each chunk that a cell falls in
        // writes that cell only, so a 3x3 shelter spanning a chunk border is never clipped.
        int gx = 0, gz = 0;
        if (rule.hasGrid()) {
            int[] cell = prefabCellAt(bx - targetBx, bz - targetBz, wayFacing,
                    rule.cols(), rule.rows());
            if (cell == null) { nd("outside-footprint", s.rawTags); return; }
            gx = cell[0];
            gz = cell[1];
        } else if (hasTdf || rule.snapToRoadsideCurb() || "rail_switch".equalsIgnoreCase(rule.subType())) {
            if (bx != targetBx || bz != targetBz) return;   // not the anchor column
        } else {
            double dL = (lat - n.lat) * 111320.0;
            double dN = (lon - n.lon) * 111320.0 * Math.cos(Math.toRadians(lat));
            if (dL * dL + dN * dN > 0.56) return;           // not the anchor column
        }
        // Geo-space vetoes use the node position, so they cannot differ per column.
        final double gLat = n.lat, gLon = n.lon;

        boolean allowInStationOrCanopy = rule.allowOnRailway()
            || "subway_entrance_marker".equalsIgnoreCase(rule.subType())
            || isOnlyInsideStationOrCanopy(gLat, gLon);
        if (allowInStationOrCanopy) {
            if (isBlockedBySolidBuildingAt(c, p, bx, bz, sy, gLat, gLon)) { nd("inside-building", s.rawTags); return; }
        } else {
            if (isInsideAboveGroundBuilding(gLat, gLon) || hasBuildingAbove(c, p, bx, bz, sy)) { nd("building-above", s.rawTags); return; }
        }

        if (rule.avoidRoadCarriageway() && !rule.snapToRoadsideCurb() && roads != null) {
            for (OsmStructureIndex.OsmStructure r : roads) {
                if (r.tunnel || r.underground || r.indoorUpperLevel) continue;
                if (r.type != OsmStructureIndex.StructureType.ROAD) continue;
                double hw = roadHWFor(r) * config.roadWidthScale;
                if (r.distanceToLine(gLat, gLon) <= hw - 0.35) {
                    nd("on-carriageway", s.rawTags);
                    return;
                }
            }
        }
        if (!rule.allowOnRailway() && railways != null) {
            for (OsmStructureIndex.OsmStructure r : railways) {
                if (r.tunnel || r.underground) continue;
                if (r.distanceToLine(gLat, gLon) <= 1.2) { nd("on-railway", s.rawTags); return; }
            }
        }
        List<BlockState> stack = rule.verticalStates();
        if (stack.isEmpty() && !rule.hasGrid()) { nd("empty-prefab", s.rawTags); return; }

        int baseY = sy + 1;
        if (!rule.allowOnRailway()) {
            p.set(bx, sy + 1, bz);
            BlockState atSy1 = c.getBlockState(p);
            if (atSy1 == PLATFORM_SURFACE
                    || (isOnlyInsideStationOrCanopy(gLat, gLon) && isBuildingBlock(atSy1))) {
                baseY = sy + 2;
            }
        }

        if (rule.hasGrid()) {
            // ONE base height for the whole footprint, taken from the anchor's elevation only.
            // Otherwise every chunk writes its own cells at its own ground height, and the
            // prefab comes apart on a slope: floor, walls and roof no longer line up.
            if (tdf != null) {
                double anchorElev = tdf.getElevationInterpolated(n.lat, n.lon);
                if (Double.isFinite(anchorElev) && anchorElev > -49.5)
                    baseY = TerraDensityFunctions.elevMetersToSurfaceY(anchorElev, true) + 1;
            }
        }

        if (rule.groundPadState() != null && baseY - 1 >= c.getMinBuildHeight()) {
            p.set(bx, baseY - 1, bz);
            setOwned(c, p, rule.groundPadState(), false);
        }
        int my = c.getMaxBuildHeight() - 2;

        if (rule.hasGrid()) {
            BlockState[][][] grid = rule.grid();
            for (int ly = 0; ly < grid.length; ly++) {
                int y = baseY + ly;
                if (y > my) break;
                BlockState st = grid[ly][gz][gx];
                if (st == null) continue;          // empty cell = doorway / open side
                p.set(bx, y, bz);
                setOwned(c, p, orientNodeBlockState(st, wayFacing), false);
            }
            if (NODE_DBG) System.out.println("NODEDBG grid-write " + s.rawTags
                    + " cell=" + gx + "," + gz + " baseY=" + baseY + " facing=" + wayFacing
                    + " roads=" + (roads == null ? -1 : roads.size())
                    + " chunk=" + c.getPos().x + "," + c.getPos().z);
            return;
        }

        for (int i = 0; i < stack.size(); i++) {
            int y = baseY + i;
            if (y > my) break;
            p.set(bx, y, bz);
            setOwned(c, p, orientNodeBlockState(stack.get(i), wayFacing), false);
        }
    }

    /**
     * Maps a world block offset from the prefab anchor to a cell of the canonical grid
     * (row 0 = north / min z, column 0 = west / min x). The grid is centred on the anchor and
     * rotated so its front row faces {@code facing}. Returns {@code null} when the offset falls
     * outside the footprint.
     */
    private static int[] prefabCellAt(int relX, int relZ, Direction facing,
                                      int cols, int rows) {
        if (cols <= 0 || rows <= 0) return null;
        int dx, dz;
        if (facing == null) { dx = relX; dz = relZ; }
        else switch (facing) {
            case EAST  -> { dx =  relZ; dz = -relX; }
            case SOUTH -> { dx = -relX; dz = -relZ; }
            case WEST  -> { dx = -relZ; dz =  relX; }
            default    -> { dx =  relX; dz =  relZ; }   // NORTH
        }
        int cx = (cols - 1) / 2, cz = (rows - 1) / 2;
        int gx = dx + cx, gz = dz + cz;
        if (gx < 0 || gx >= cols || gz < 0 || gz >= rows) return null;
        return new int[]{gx, gz};
    }

    // ================================================================
    // EXTENDED COVERAGE PLACEMENT
    // (natural / man_made / aeroway / power / leisure extras)
    // ================================================================

    /**
     * power=line|minor_line|cable: one cable block per column at the line's tagged height
     * (8 m when untagged). The towers and poles are separate OSM nodes and get their own
     * placePylon, so the wire needs nothing under it.
     */
    /** Half the spacing between the two conductor bundles of a double circuit, in metres. */
    private static final double LINE_SIDE_M = 2.0;
    /** Spacing of the two shield wires, in metres. */
    private static final double EARTH_SIDE_M = 1.0;
    /** Four crossarms of three is as much as a tower renders without becoming a blob. */
    private static final int MAX_PHASE_CONDUCTORS = 12;

    /**
     * Mast height in blocks by voltage class. Every tower used to be 22 blocks whatever it
     * carried; a 220 kV tower is 30-40 m in reality, and the conductors have to hang on whatever
     * height the tower actually gets.
     */
    /** Set once: -Dterra.wire.legacy=true drops the tower anchoring (measurement switch, see there). */
    private static final boolean LEGACY_WIRE = Boolean.getBoolean("terra.wire.legacy");

    /** Highest a mapped {@code height=*} may make a tower: the tallest real towers are ~150 m. */
    private static final int MAX_TAGGED_TOWER_H = 150;

    private static int pylonHeightFor(int voltage,String powerTag){
        if("minor_line".equalsIgnoreCase(powerTag))return 8;
        if(voltage>=220000)return 30;
        if(voltage>=100000)return 24;
        if(voltage>=33000)return 18;
        if(voltage>0)return 12;
        return 22;}

    /** Highest voltage among the power lines of this chunk that run through the given node. */
    private int powerVoltageThroughNode(OsmStructureIndex.OsmStructure node){
        if(node==null||node.nodes==null||node.nodes.length==0)return 0;
        OsmStructureIndex.OsmNode self=node.nodes[0];
        int best=0;
        for(OsmStructureIndex.OsmStructure o:activeChunkAll.get()){
            if(o==null||o.nodes==null||o.nodes.length<2)continue;
            if(o.type!=OsmStructureIndex.StructureType.PYLON)continue;
            if(o.subType==null||!o.subType.contains("line"))continue;
            for(OsmStructureIndex.OsmNode n:o.nodes){
                boolean same=n.nodeId!=0L&&self.nodeId!=0L
                    ?n.nodeId==self.nodeId
                    :(Math.abs(n.lat-self.lat)<1e-6&&Math.abs(n.lon-self.lon)<1e-6);
                if(!same)continue;
                best=Math.max(best,rawTagInt(o,"voltage"));
                break;}}
        return best;}

    /** How deep a conductor dips mid-span, as a share of the span (a 250 m span hangs ~5 blocks). */
    private static final double SAG_RATIO = 0.022;

    /**
     * Sag of the conductor at this point in blocks: 0 at a tower node, deepest in the middle of
     * the span. way/790629969 has 40 towers and 9.7 km, so without this the wire is a ruled line
     * 5 blocks above the middle of every span.
     */
    private int powerSpanSagBlocks(OsmStructureIndex.OsmStructure s,double lat,double lon){
        if(s.nodes==null||s.nodes.length<3)return 0;
        double d=distAlongLine(lat,lon,s,true);
        if(d<0)return 0;
        double acc=0;
        for(int i=0;i<s.nodes.length-1;i++){
            double seg=haversineMeters(s.nodes[i].lat,s.nodes[i].lon,
                s.nodes[i+1].lat,s.nodes[i+1].lon);
            if(seg<=0.5)continue;
            if(d<=acc+seg){
                double f=(d-acc)/seg;
                return (int)Math.round(SAG_RATIO*seg*4.0*f*(1.0-f));}
            acc+=seg;}
        return 0;}

    private static int rawTagInt(OsmStructureIndex.OsmStructure s,String key){
        if(s==null||s.rawTags==null)return -1;
        String v=s.rawTags.get(key);
        if(v==null||v.isBlank())return -1;
        try{return (int)Math.round(Double.parseDouble(v.trim().replace(',','.')));}
        catch(NumberFormatException e){return -1;}}

    /**
     * Conductors of an overhead line, one cable column per metre each.
     * <p>{@code cables}, {@code circuits} and {@code voltage} decide the layout instead of the
     * old single line: a 132 kV double circuit (way/243231103, {@code cables=6}) gets two bundles
     * of three phase conductors hung at +-{@link #LINE_SIDE_M} m plus its shield wire(s) on top,
     * which is what Node 2507787351 / 2507787348 carry. Lines that say nothing fall back to a
     * voltage-class default (>=100 kV three phases, >=33 kV three, below that two).
     */
    /** Terrain-following anchor of the way itself at a given distance along it. */
    private int anchorAtAlong(OsmStructureIndex.OsmStructure s,double along,int gy,int topH){
        double acc=0;
        for(int i=0;i<s.nodes.length-1;i++){
            double seg=haversineMeters(s.nodes[i].lat,s.nodes[i].lon,
                s.nodes[i+1].lat,s.nodes[i+1].lon);
            if(seg<=0.5)continue;
            if(along<=acc+seg||i==s.nodes.length-2){
                double f=Math.max(0,Math.min(1,(along-acc)/seg));
                int baseA=towerBaseY(s.nodes[i],gy);
                int baseB=towerBaseY(s.nodes[i+1],gy);
                return(int)Math.round(baseA+(baseB-baseA)*f)+topH;}
            acc+=seg;}
        return gy+topH;}

    /**
     * Peak height of one of the towers attached to a line: ground under that tower lifted by its own
     * height=*, or by the line's tower class when the tower carries no height. Read from the terrain
     * sampler, so it is the same value in every chunk order.
     */
    private int towerPeakY(OsmStructureIndex.OsmStructure s,int i,int gy,int classH){
        int h=s.towerHeightM!=null&&i<s.towerHeightM.length?s.towerHeightM[i]:0;
        // No height on the tower: use the class of the lines THROUGH THAT TOWER (resolved in the
        // tile parse), with the same call placePylon makes - pylonHeightFor(voltage, null) - so the
        // wire and the tower cannot end up one class apart.
        int tv=s.towerVoltage!=null&&i<s.towerVoltage.length?s.towerVoltage[i]:0;
        int topH=h>0?Math.max(6,Math.min(MAX_TAGGED_TOWER_H,h))
            :(tv>0?pylonHeightFor(tv,null):classH);
        return towerBaseY(s.towerNodes[i],gy)+topH;}

    /** Surface block Y at a tower node: TDF elevation converted the same way the heightmap is. */
    private int towerBaseY(OsmStructureIndex.OsmNode n,int fallback){
        if(n==null)return fallback;
        double elev=tdf.getElevationInterpolated(n.lat,n.lon);
        if(Double.isNaN(elev)||elev<=-49.5)return fallback;
        int y=TerraDensityFunctions.elevMetersToSurfaceY(elev,true);
        if(y<TerraDensityFunctions.MIN_Y+2||y>TerraDensityFunctions.MAX_Y-2)return fallback;
        return y;}

    /**
     * Draw a jumper from a tower's crossarm to the nearest conductor when the span runs wide of the
     * tower. Idempotent: it does nothing when the crossarm already carries a phase.
     */
    private void attachTowerStubs(ChunkAccess c,OsmStructureIndex.OsmStructure s,int gy,int classH){
        if(s.towerNodes==null||s.towerNodes.length==0||s.towerNodes.length!=s.towerAlongM.length)return;
        int cx0=c.getPos().getMinBlockX(),cz0=c.getPos().getMinBlockZ();
        for(int i=0;i<s.towerNodes.length;i++){
            OsmStructureIndex.OsmNode tn=s.towerNodes[i];
            if(tn==null)continue;
            double[] q=tdf.fromGeo(tn.lat,tn.lon);
            if(q==null||!Double.isFinite(q[0])||!Double.isFinite(q[1]))continue;
            int tx=(int)Math.round(q[0]),tz=(int)Math.round(q[1]);
            if(tx<cx0||tx>cx0+15||tz<cz0||tz>cz0+15)continue;
            int armY=towerPeakY(s,i,gy,classH)-1;
            boolean reached=false;
            for(int dx=-2;dx<=2&&!reached;dx++)
                for(int dz=-2;dz<=2&&!reached;dz++)
                    for(int dy=-2;dy<=1&&!reached;dy++)
                        if(isChainAt(c,tx+dx,armY+dy,tz+dz))reached=true;
            if(reached)continue;
            int bestD=Integer.MAX_VALUE,bx2=0,by2=0,bz2=0;
            for(int dx=-6;dx<=6;dx++)
                for(int dz=-6;dz<=6;dz++)
                    for(int dy=-4;dy<=2;dy++){
                        int x=tx+dx,y=armY+dy,z=tz+dz;
                        if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
                        if(!isChainAt(c,x,y,z))continue;
                        int d=dx*dx+dz*dz+dy*dy;
                        if(d<bestD){bestD=d;bx2=x;by2=y;bz2=z;}}
            if(bestD==Integer.MAX_VALUE)continue;
            int n=Math.max(Math.abs(bx2-tx),Math.max(Math.abs(by2-armY),Math.abs(bz2-tz)));
            if(n<1||n>8)continue;
            for(int k=0;k<=n;k++){
                int x=tx+(int)Math.round((bx2-tx)*(double)k/n);
                int y=armY+(int)Math.round((by2-armY)*(double)k/n);
                int z=tz+(int)Math.round((bz2-tz)*(double)k/n);
                if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
                BlockPos q2=new BlockPos(x,y,z);
                if(!c.getBlockState(q2).isAir())continue;
                c.setBlockState(q2,Blocks.CHAIN.defaultBlockState(),false);}}
    }

    private boolean isChainAt(ChunkAccess c,int x,int y,int z){
        return c.getBlockState(new BlockPos(x,y,z)).is(Blocks.CHAIN);}

    /** Rebuild the foreign-tower list for a chunk, keyed on the chunk so it is built once. */
    private List<int[]> foreignTowers(ChunkAccess c, int gy) {
        Integer key = c.getPos().hashCode();
        if (key.equals(chunkForeignTowerKey.get())) {
            List<int[]> cached = chunkForeignTowers.get();
            if (cached != null) return cached;
        }
        List<int[]> out = new ArrayList<>();
        for (OsmStructureIndex.OsmStructure o : activeChunkAll.get()) {
            if (o == null) continue;
            long id = o.osmId;
            if (o.towerNodes != null && o.towerNodes.length > 0) {
                // a line: every tower standing on it, at the peak the wire code will give it
                int cls = o.towerVoltage != null && o.towerVoltage.length > 0 && o.towerVoltage[0] > 0
                    ? o.towerVoltage[0] : 110000;
                for (int i = 0; i < o.towerNodes.length; i++) {
                    addForeignTower(out, o.towerNodes[i], towerPeakY(o, i, gy,
                        pylonHeightFor(cls, null)), id);
                }
            } else if (o.type == OsmStructureIndex.StructureType.PYLON && o.nodes != null && o.nodes.length > 0
                    && (o.subType == null || !o.subType.contains("line"))) {
                // a mapped power=tower node, built on its own
                int h = towerHeightFor(o, o.towerNodeVoltage > 0 ? o.towerNodeVoltage : 110000);
                for (OsmStructureIndex.OsmNode n : o.nodes)
                    addForeignTower(out, n, towerBaseY(n, gy) + h, id);
            }
        }
        chunkForeignTowers.set(out);
        chunkForeignTowerKey.set(key);
        return out;
    }

    private void addForeignTower(List<int[]> out, OsmStructureIndex.OsmNode n, int peakY, long id) {
        if (n == null) return;
        double[] q = tdf.fromGeo(n.lat, n.lon);
        if (q == null || !Double.isFinite(q[0]) || !Double.isFinite(q[1])) return;
        out.add(new int[]{(int) Math.round(q[0]), (int) Math.round(q[1]), peakY,
                          (int) (id & 0x7fffffffL)});
    }

    /**
     * The Y a conductor must reach to clear a tower of another line at this column, or
     * {@link Integer#MIN_VALUE} when the column is not inside such a tower's mast.
     */
    private int foreignTowerClear(ChunkAccess c, int bx, int bz, int gy, long ownId) {
        int best = Integer.MIN_VALUE;
        for (int[] t : foreignTowers(c, gy)) {
            if (t[3] == (int) (ownId & 0x7fffffffL)) continue;    // its own tower: the arm holds it
            int dx = bx - t[0], dz = bz - t[1];
            if (dx * dx + dz * dz > 13) continue;                 // inside a 3 block mast footprint
            if (t[2] + 2 > best) best = t[2] + 2;
        }
        return best;
    }

    /**
     * Height (absolute Y) at which a conductor arriving at a substation should land, or -1 when
     * this point is not a yard terminal. Only the outer 30 m of the line count, so a line that
     * merely passes over a yard keeps its clearance.
     */
    private int substationBusbarYAt(double lat,double lon,
            OsmStructureIndex.OsmStructure line,int gy){
        List<OsmStructureIndex.OsmStructure> subs=activeChunkSubstations.get();
        if(subs.isEmpty()||line.nodes==null||line.nodes.length<2)return -1;
        int last=line.nodes.length-1;
        double endA=haversineMeters(lat,lon,line.nodes[0].lat,line.nodes[0].lon);
        double endB=haversineMeters(lat,lon,line.nodes[last].lat,line.nodes[last].lon);
        boolean nearEnd=Math.min(endA,endB)<=30.0;
        double eLat=endA<=endB?line.nodes[0].lat:line.nodes[last].lat;
        double eLon=endA<=endB?line.nodes[0].lon:line.nodes[last].lon;
        for(OsmStructureIndex.OsmStructure sub:subs){
            if(sub.nodes==null||sub.nodes.length<3)continue;
            if(!sub.containsPoint(lat,lon))continue;
            // A line that ENDS inside this yard has to land on its busbar, however far the end
            // node is from this particular column. Gating on a 30 m radius to the end node let a
            // line whose end sits in the far corner of a 250 m yard fly over the whole yard at
            // tower height: measured on the real 220/132 kV yard in Hyderabad, 15 of the 35
            // conductor runs reaching the yard ended in mid air. A line merely CROSSING a yard
            // keeps its height, which is why the end node - not the column - is the test.
            if(nearEnd||sub.containsPoint(eLat,eLon))
                return gy+3;                  // the busbar rail sits three above the yard surface
        }
        return -1;
    }

    private void placePowerLineWire(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int gy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.underground||s.indoorUpperLevel)return;
        int my=c.getMaxBuildHeight()-2;

        // ── how many conductors, and where ─────────────────────────────
        // cables=* is authoritative. Otherwise circuits=* three each, otherwise three phases:
        // a bare power=line is a three-phase line far more often than anything else, so there is
        // no "2 cables" fallback any more. Earth/shield wires come on top, 2 for >=220 kV,
        // 1 for >=66 kV, none below unless wires=* says otherwise.
        int voltage=Math.max(0,rawTagInt(s,"voltage"));
        int cables=rawTagInt(s,"cables");
        int circuits=rawTagInt(s,"circuits");
        if(cables<=0&&circuits>0)cables=circuits*3;
        if(cables<=0)cables=3;
        cables=Math.max(1,Math.min(MAX_PHASE_CONDUCTORS,cables));
        int earth=rawTagInt(s,"wires");
        if(earth<0)earth=voltage>=220000?2:(voltage>=66000?1:0);
        earth=Math.max(0,Math.min(2,earth));

        // The tower is what the wires hang on: placePylon draws a 22 block mast (8 for a pole of
        // a power=minor_line), so nothing may hang above gy+22 or the wires float over their own
        // towers. A height=* tag on the line overrides the mast height.
        String powerTag=s.rawTags!=null?s.rawTags.get("power"):null;
        int topH=s.height>0?(int)Math.round(s.height)
            :pylonHeightFor(voltage,powerTag);
        topH=Math.max(6,Math.min(60,topH));

        // The conductor hangs between the two tower BASES of the span, not between two points of
        // the ground under itself: read the terrain at the two span-end nodes (deterministic, the
        // same in every run and every chunk order) and lift it by the tower height. The earlier
        // per-chunk tower-top cache had to be dropped because a tower more than a chunk away was
        // sometimes known and sometimes not, and the wire then came out differently on each run.
        // ── the span: base of tower i to base of tower i+1 ────────────────
        // The towers standing on this way were attached by the tile parser (index side), so the
        // conductor runs through their peaks. Interpolating from the way's two end nodes instead
        // put the wire up to 20 blocks below a tower on a ridge (35 of 740 towers were right in a
        // real save), because a tower in the middle of a way was never consulted at all.
        int anchorY=gy+topH;
        int spanSag=0;
        boolean towerLinked=false;
        int tiSel=-1;          // the attached tower this column hangs from, for the lateral pull
        double alongNow=0;
        {
            int bestSeg=-1;double bestD=1e18,bestT=0,acc=0,bestAlong=0;
            if(s.nodes!=null&&s.nodes.length>=2)
                for(int i=0;i<s.nodes.length-1;i++){
                    double d=OsmStructureIndex.OsmStructure.ptSegDist(lat,lon,
                        s.nodes[i].lat,s.nodes[i].lon,
                        s.nodes[i+1].lat,s.nodes[i+1].lon)*111320.0;
                    double segLen=haversineMeters(s.nodes[i].lat,s.nodes[i].lon,
                        s.nodes[i+1].lat,s.nodes[i+1].lon);
                    if(d<bestD){bestD=d;bestSeg=i;bestAlong=acc;
                        bestT=projectOntoSegment(lat,lon,
                            s.nodes[i].lat,s.nodes[i].lon,
                            s.nodes[i+1].lat,s.nodes[i+1].lon);}
                    acc+=segLen;}
            double along=bestSeg>=0
                ?bestAlong+bestT*haversineMeters(s.nodes[bestSeg].lat,s.nodes[bestSeg].lon,
                    s.nodes[bestSeg+1].lat,s.nodes[bestSeg+1].lon)
                :0;

            // shape: what the terrain under the way says (the conductor follows hills even
            // between two towers 5 km apart), then a correction that forces the wire onto the
            // peak of every tower it passes.
            int shape=gy+topH;
            if(bestSeg>=0){
                int baseA=towerBaseY(s.nodes[bestSeg],gy);
                int baseB=towerBaseY(s.nodes[bestSeg+1],gy);
                shape=(int)Math.round(baseA+(baseB-baseA)*bestT)+topH;}
            anchorY=shape;
            // -Dterra.wire.legacy=true reproduces the pre-D1 behaviour on demand: the conductor
            // follows the way geometry only and ignores the towers standing on it. Kept in the
            // shipped build because it is the only way to A/B the anchoring on identical data -
            // without it a "before" number needs an old jar and a different world seed.
            if(!LEGACY_WIRE&&s.towerNodes!=null&&s.towerNodes.length>=1&&bestSeg>=0){
                int nt=s.towerAlongM.length;
                int ti=-1;
                for(int i=0;i<nt-1;i++)
                    if(along>=s.towerAlongM[i]&&along<=s.towerAlongM[i+1]){ti=i;break;}
                if(ti<0)ti=nt>=2?(along<s.towerAlongM[0]?0:nt-2):0;
                int tj=Math.min(ti+1,nt-1);        // one tower: the span degenerates onto itself
                int topA=towerPeakY(s,ti,gy,topH);
                int topB=towerPeakY(s,tj,gy,topH);
                double a0=s.towerAlongM[ti],a1=s.towerAlongM[tj];
                double f=a1>a0?Math.max(0,Math.min(1,(along-a0)/(a1-a0))):0;
                int corrA=topA-anchorAtAlong(s,s.towerAlongM[ti],gy,topH);
                int corrB=topB-anchorAtAlong(s,s.towerAlongM[tj],gy,topH);
                // A line with ONE attached tower has no span to interpolate over. Only that tower's
                // own height may move the wire, and only near the tower: riding its peak along the
                // whole way lifted conductors off the other towers of the same line, which cost
                // corr2 a tower (LITERAL 8/8 -> 7/8).
                if (nt == 1) {
                    boolean tagged = s.towerHeightM != null && s.towerHeightM.length > 0
                        && s.towerHeightM[0] > 0;
                    if (!tagged) { corrA = 0; corrB = 0; }
                    else {
                        corrA = Math.max(0, corrA);   // raise the wire onto the tower, never drop it
                        // Taper over a few metres only: far enough that the conductor meets the
                        // tower's own peak, short enough that it cannot touch the next tower's. A
                        // 90 m taper pulled the conductor off the following tower on corr2
                        // (LITERAL 8/8 -> 7/8, one tower 7 blocks low).
                        double d = Math.abs(along - a0);
                        double taper = Math.max(0.0, 1.0 - d / 14.0);
                        corrA = (int) Math.round(corrA * taper);
                        corrB = corrA;
                        corrA = Math.max(0, corrA);
                    }
                }
                tiSel=ti; alongNow=along;
                anchorY=shape+(int)Math.round(corrA+(corrB-corrA)*f);
                // a real sag hangs from THIS span: zero at both towers, deepest in the middle
                spanSag=(int)Math.round(0.022*(a1-a0)*4*f*(1-f));
                towerLinked=true;}}

        // Attaching a conductor to its tower is not only a vertical question. A mapped power=tower
        // is usually its own OSM element, and it can stand a few metres off the way's polyline; the
        // conductor was then drawn parallel to the way and passed 3 blocks to the SIDE of the tower
        // it was supposedly hanging on. Measured in the real Dutch h-frame box: the phase of tower
        // (-178,305) ran 3 blocks away, so no reading of the dump could see a wire on that tower
        // while the tower itself was correctly built and correctly corrected in height.
        // Pull the phase bundle onto the tower's own lateral position, tapering out over 6 blocks so
        // a line with towers slightly off its polyline still runs straight between them.
        double centreShift=0.0;
        if(tiSel>=0&&s.towerNodes!=null&&tiSel<s.towerNodes.length
                &&s.towerAlongM.length>tiSel){
            double sdT=signedDistanceToNearestSegmentMeters(s,
                s.towerNodes[tiSel].lat,s.towerNodes[tiSel].lon);
            double dA=Math.abs(alongNow-s.towerAlongM[tiSel]);
            double w=Math.max(0.0,1.0-dA/6.0);
            centreShift=sdT*w;
            if(WIRE_DEBUG&&w>0&&WIRE_DEBUG_N.getAndIncrement()<40)
                System.err.println("WIRELAT way="+s.osmId+" sdT="+String.format("%.2f",sdT)
                    +" dA="+String.format("%.1f",dA)+" shift="+String.format("%.2f",centreShift)
                    +" nt="+(s.towerNodes==null?0:s.towerNodes.length));}

        int earthY=Math.min(my,anchorY);
        int attachY=earthY-1;              // first crossarm one block under the peak
        if(attachY<=gy)return;

        // A line that ENDS in a substation has to land on something. Inside the yard fence, and
        // only near one of the line's own end nodes (a line crossing a yard overhead keeps its
        // height), the conductor comes down onto the busbar. Without this the wires stopped in
        // mid air above the fence and the yard was a decoration next to them.
        int busY=substationBusbarYAt(lat,lon,s,gy);
        int sagClamp=0;
        // ...but never AT one of the line's own towers. Clamping every column inside the yard also
        // clamped the columns where the towers stand, and a tower with its conductor dragged 19
        // blocks down to the busbar is a tower with no wire: measured on corr2, LITERAL fell from
        // 100 % to 75 % the moment the clamp was widened. The descent belongs to the span between
        // the last tower and the terminal, so the tower footprint is excluded here.
        if(busY>0&&s.towerNodes!=null)
            for(OsmStructureIndex.OsmNode tn:s.towerNodes){
                double dN=(lat-tn.lat)*111320.0;
                double dE=(lon-tn.lon)*111320.0*Math.cos(Math.toRadians(lat));
                if(dN*dN+dE*dE<64.0){busY=-1;break;}}
        if(busY>0){
            int landY=busY+1;
            if(landY<attachY){
                attachY=landY;
                earthY=Math.min(earthY,landY+1);}
            sagClamp=1;}

        // signedDistanceToNearestSegmentMeters is measured against the INFINITE line through
        // the nearest segment, so on its own it accepts every column that happens to line up
        // with the way - the wire then ran on past both end pylons for as far as the chunk box
        // reached (measured: 303 blocks of conductor on a 100 m two tower line). The clamped
        // distance to the polyline is the gate; the signed one only picks which side.
        double near=s.distanceToLine(lat,lon);
        if(!(near<=LINE_SIDE_M+1.0))return;
        double sd=signedDistanceToNearestSegmentMeters(s,lat,lon);

        // Three phases sit side by side on one crossarm; every further circuit takes the next
        // crossarm one block lower. cables=6 (132 kV double circuit, way/243231103) is therefore
        // two rows of three, and cables=12 four rows of three instead of collapsing onto six
        // wires - that collapse was the flaw the synthetic test found.
        int sag=sagClamp>0?0:(towerLinked?spanSag:powerSpanSagBlocks(s,lat,lon));
        for(int k=0;k<cables;k++){
            int level=k/3, slot=k%3;
            // spread the conductors of one crossarm evenly around the centre line: three become
            // -2/+0/+2, a leftover pair -1/+1, a single one exactly on the line
            int inRow=Math.min(3,cables-level*3);
            double target=(slot-(inRow-1)/2.0)*LINE_SIDE_M+centreShift;
            if(Math.abs(sd-target)>0.55)continue;
            int y=Math.max(gy+3,attachY-level-sag);
            int clear=foreignTowerClear(c,bx,bz,gy,s.osmId);
            if(clear!=Integer.MIN_VALUE&&y<clear)y=clear;   // climb over another line's tower
            if(y<=gy)continue;
            p.set(bx,y,bz);
            setOwned(c,p,Blocks.CHAIN.defaultBlockState(),false);}

        // shield / earth wires above the phases
        for(int e=0;e<earth;e++){
            double target=(earth==1?0.0:(e==0?-EARTH_SIDE_M:EARTH_SIDE_M))+centreShift;
            if(Math.abs(sd-target)>0.55)continue;
            int ey=Math.max(gy+4,earthY-sag/2);
            int eclear=foreignTowerClear(c,bx,bz,gy,s.osmId);
            if(eclear!=Integer.MIN_VALUE&&ey<eclear)ey=eclear;
            if(ey<=gy)continue;
            p.set(bx,ey,bz);
            setOwned(c,p,Blocks.CHAIN.defaultBlockState(),false);}

        // A phase bundle is drawn along the WAY, but a tower can stand several metres off the
        // polyline (it is usually its own OSM element). Then nothing ever reaches the crossarm, which
        // is the one thing the 1D requirement asks for. Measured in the real Dutch h-frame box: the
        // phases of 7 of 40 towers ran past at 3-6 blocks. Where a tower's crossarm has no conductor
        // within 2 blocks, draw a jumper from the crossarm to the nearest conductor, the way a real
        // attachment looks.
        if(!LEGACY_WIRE) attachTowerStubs(c,s,gy,topH);
    }

    /** natural=beach|sand|mud, golf=bunker — sand or mud surface. */
    private void placeSand(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s){
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        String sub=(s!=null&&s.subType!=null)?s.subType:"sand";
        setOwned(c, p,"mud".equals(sub)?Blocks.MUD.defaultBlockState():SAND_BLOCK,false);}

    /** natural=bare_rock|scree|shingle, landuse=quarry. */
    private void placeRock(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy){
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        int h=TerraDensityFunctions.blockHash(bx,bz);
        p.set(bx,sy,bz);
        setOwned(c, p,
            h%3==0?COBBLESTONE:STONE_BLOCK,false);}

    /** natural=tree_row — trees along a line. */
    private void placeTreeRow(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        if(s.distanceToLine(lat,lon)>1.5)return;
        int h=TerraDensityFunctions.blockHash(bx,bz);
        // one tree roughly every 5th column on the line
        if(h%5!=0)return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        placeTree(c,p,bx,bz,sy,h,lat,lon,
            roads,bridges);}

    /** natural=tree — a single mapped tree node. */
    private void placeSingleTree(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        if(s.nodes.length==0)return;
        double cosLat=Math.cos(Math.toRadians(lat));
        double dL=(lat-s.nodes[0].lat)*111320.0;
        double dN=(lon-s.nodes[0].lon)*111320.0*cosLat;
        if(Math.sqrt(dL*dL+dN*dN)>1.0)return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        placeTree(c,p,bx,bz,sy,
            TerraDensityFunctions.blockHash(bx,bz),
            lat,lon,roads,bridges);}

    /** man_made=pier|breakwater|groyne|embankment|dyke. */
    private void placePier(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,int waterY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(OsmBridgeBuilder.SUPPORT.equals(s.subType))return;
        boolean stone=s.subType!=null
            &&!s.subType.equals("pier");
        double hw=s.explicitWidth>0
            ?Math.min(s.explicitWidth/2.0,10.0)
            :(stone?2.0:1.5);
        boolean inside=s.isArea
            ?s.containsPoint(lat,lon)
            :s.distanceToLine(lat,lon)<=hw;
        if(!inside)return;
        int my=c.getMaxBuildHeight()-2;
        // deck sits just above the water surface (or ground on land)
        int deckY=Math.min(my,
            Math.max(sy,waterY)+1);
        p.set(bx,deckY,bz);
        setOwned(c, p,
            stone?STONE_BRICK:PIER_DECK,false);
        if(stone){
            // solid fill down to the sea/river bed
            for(int y=deckY-1;y>=sy&&y>=c
                    .getMinBuildHeight();y--){
                p.set(bx,y,bz);
                setOwned(c, p,COBBLESTONE,false);}
        }else{
            // wooden piles on a sparse grid
            int h=TerraDensityFunctions
                .blockHash(bx,bz);
            if(h%9==0)
                for(int y=deckY-1;y>=sy&&y>=c
                        .getMinBuildHeight();y--){
                    p.set(bx,y,bz);
                    setOwned(c, p,OAK_LOG,false);}
        }
        // keep the deck walkable
        for(int y=deckY+1;y<=deckY+2&&y<=my;y++){
            p.set(bx,y,bz);
            if(!c.getBlockState(p).isAir())
                setOwned(c, p,AIR,false);}}

    /** Type-3 3D landmarks: towers, statues, obelisks, fountains, windmills,
     *  wind turbines, water/cooling towers, lighthouses, city gates, cranes. */
    private void placeTower(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.nodes==null||s.nodes.length==0)return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        String st=s.subType!=null?s.subType:"tower";
        int my=c.getMaxBuildHeight()-2;

        // Compute center (cLat, cLon) and signed offset in metres (dEast, dNorth)
        double cLat,cLon;
        if(s.isArea&&s.nodes.length>=3){
            cLat=(s.minLat+s.maxLat)*0.5;
            cLon=(s.minLon+s.maxLon)*0.5;
        }else{
            cLat=s.nodes[0].lat;
            cLon=s.nodes[0].lon;
        }
        double cosLat=Math.max(0.1,Math.cos(Math.toRadians(cLat)));
        double dNorth=(lat-cLat)*111320.0;
        double dEast=(lon-cLon)*111320.0*cosLat;
        double r=Math.hypot(dEast,dNorth);

        // Ornamental fountain (area or node)
        if("fountain".equals(st)){
            boolean inBasin=(s.isArea&&s.nodes.length>=3)?s.containsPoint(lat,lon):(r<=2.6);
            if(!inBasin)return;
            // Clear any park grass/flowers/trees planted in Pass 1 above the fountain basin
            for(int cy=sy+1;cy<=Math.min(my,sy+9);cy++){
                p.set(bx,cy,bz);
                BlockState ex=c.getBlockState(p);
                if(isNaturalCanopyOrPlantBlock(ex)||ex.is(Blocks.DANDELION)||ex.is(Blocks.POPPY)
                        ||ex.is(Blocks.CORNFLOWER)||ex.is(Blocks.ALLIUM)||ex.is(Blocks.AZURE_BLUET)){
                    setOwned(c,p,AIR,false);
                }
            }
            double ed=(s.isArea&&s.nodes.length>=3)?edgeDistMeters(lat,lon,s):(2.6-r);
            if(ed<0.9){
                p.set(bx,sy,bz);setOwned(c,p,STONE_BRICK,false);
                p.set(bx,sy+1,bz);setOwned(c,p,STONE_BRICK,false);
            }else if(r<0.85){
                p.set(bx,sy,bz);setOwned(c,p,STONE_BRICK,false);
                p.set(bx,sy+1,bz);setOwned(c,p,QUARTZ_PILLAR,false);
                p.set(bx,sy+2,bz);setOwned(c,p,QUARTZ_PILLAR,false);
                if(sy+3<=my){p.set(bx,sy+3,bz);setOwned(c,p,WATER_BLOCK,false);}
            }else{
                p.set(bx,sy,bz);setOwned(c,p,POOL_RIM,false);
                p.set(bx,sy+1,bz);setOwned(c,p,WATER_BLOCK,false);
            }
            return;
        }

        // Statue / memorial (stepped plinth + pedestal + bronze/dark-metal/stone figure)
        if("statue".equals(st)||"memorial".equals(st)){
            boolean areaMonument=s.isArea&&s.nodes.length>=3;
            if(areaMonument){
                if(!s.containsPoint(lat,lon))return;
            }else{
                if(Math.abs(dEast)>1.6||Math.abs(dNorth)>1.6)return;
            }
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt="statue".equals(st)?6:4;
            hgt=Math.max(3,Math.min(18,hgt));
            String mat=s.material!=null?s.material.toLowerCase(java.util.Locale.ROOT):"";
            BlockState fig;
            if(mat.contains("bronze")||mat.contains("copper")||mat.contains("brass")){
                fig=Blocks.OXIDIZED_COPPER.defaultBlockState();
            }else if(mat.contains("metal")||mat.contains("iron")||mat.contains("steel")||mat.contains("lead")){
                fig=Blocks.POLISHED_DEEPSLATE.defaultBlockState();
            }else if(mat.contains("gold")||mat.contains("gilt")){
                fig=Blocks.GOLD_BLOCK.defaultBlockState();
            }else if(mat.contains("marble")||mat.contains("limestone")){
                fig=QUARTZ;
            }else if(mat.contains("sandstone")){
                fig=Blocks.SMOOTH_SANDSTONE.defaultBlockState();
            }else{
                fig=Blocks.CHISELED_STONE_BRICKS.defaultBlockState();
            }
            for(int cy=sy+1;cy<=Math.min(my,sy+hgt+4);cy++){
                p.set(bx,cy,bz);
                BlockState ex=c.getBlockState(p);
                if(isNaturalCanopyOrPlantBlock(ex)||ex.is(Blocks.DANDELION)||ex.is(Blocks.POPPY)
                        ||ex.is(Blocks.CORNFLOWER)||ex.is(Blocks.ALLIUM)||ex.is(Blocks.AZURE_BLUET)){
                    setOwned(c,p,AIR,false);
                }
            }
            // Outer stepped base at sy+1 across full polygon (for area memorials like Jan Hus) or 3x3
            p.set(bx,sy+1,bz);
            setOwned(c,p,POLISHED_ANDESITE,false);
            double ed=areaMonument?edgeDistMeters(lat,lon,s):0.0;
            if(areaMonument&&ed>=1.1&&sy+2<=my){
                p.set(bx,sy+2,bz);
                setOwned(c,p,STONE_BRICK,false);
            }
            double coreHalf=areaMonument?1.25:0.75;
            if(Math.abs(dEast)<=coreHalf&&Math.abs(dNorth)<=coreHalf){
                int pedTop=Math.max(areaMonument?3:2,hgt/2);
                for(int y=2;y<=pedTop&&sy+y<=my;y++){
                    p.set(bx,sy+y,bz);
                    setOwned(c,p,QUARTZ_PILLAR,false);
                }
                if("statue".equals(st)||hgt>=4){
                    for(int y=pedTop+1;y<=hgt&&sy+y<=my;y++){
                        p.set(bx,sy+y,bz);
                        setOwned(c,p,fig,false);
                    }
                }
            }
            return;
        }

        // Obelisk (tapered square sandstone/quartz monument + gold pyramidion)
        if("obelisk".equals(st)||"monument".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt="obelisk".equals(st)?15:10;
            hgt=Math.max(6,Math.min(48,hgt));
            double baseHalf="obelisk".equals(st)?1.7:2.2;
            if(Math.abs(dEast)>baseHalf||Math.abs(dNorth)>baseHalf)return;
            BlockState shaft=(s.material!=null&&s.material.toLowerCase().contains("granite"))
                ?Blocks.POLISHED_GRANITE.defaultBlockState():Blocks.SMOOTH_SANDSTONE.defaultBlockState();
            for(int y=1;y<=hgt&&sy+y<=my;y++){
                double frac=(double)y/hgt;
                double allow=baseHalf*(1.0-0.65*frac);
                if(Math.abs(dEast)<=Math.max(0.55,allow)&&Math.abs(dNorth)<=Math.max(0.55,allow)){
                    p.set(bx,sy+y,bz);
                    setOwned(c,p,y==hgt?Blocks.GOLD_BLOCK.defaultBlockState():(y<=2?STONE_BRICK:shaft),false);
                }
            }
            return;
        }

        // Wayside cross / monumental cross
        if("wayside_cross".equals(st)||"cross".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt="cross".equals(st)?8:5;
            if(Math.abs(dNorth)>0.65||Math.abs(dEast)>1.6)return;
            if(Math.abs(dEast)<=0.65){
                for(int y=1;y<=hgt&&sy+y<=my;y++){
                    p.set(bx,sy+y,bz);
                    setOwned(c,p,y==1?STONE_BRICK:COBBLESTONE,false);
                }
            }else if(sy+hgt-1<=my){
                p.set(bx,sy+hgt-1,bz);
                setOwned(c,p,COBBLESTONE,false);
            }
            return;
        }

        // Historic city gate / triumphal arch (twin piers + vaulted arch span)
        if("city_gate".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt=11;
            boolean inFoot=(s.isArea&&s.nodes.length>=3)
                ?s.containsPoint(lat,lon)
                :(Math.abs(dEast)<=4.2&&Math.abs(dNorth)<=2.2);
            if(!inFoot)return;
            int archTop=Math.max(4,(int)Math.round(hgt*0.58));
            boolean inOpening=Math.abs(dEast)<=1.6;
            for(int y=1;y<=hgt&&sy+y<=my;y++){
                if(inOpening&&y<=archTop)continue;
                p.set(bx,sy+y,bz);
                setOwned(c,p,(y==hgt||y==archTop+1)?Blocks.CHISELED_STONE_BRICKS.defaultBlockState():STONE_BRICK,false);
            }
            return;
        }

        // Windmill (tapered masonry/timber tower + cap + 4 sails on North face)
        if("windmill".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt=14;
            if(r<=2.8){
                for(int y=1;y<=hgt&&sy+y<=my;y++){
                    double rad=2.6-0.8*((double)y/hgt);
                    if(r<=rad){
                        p.set(bx,sy+y,bz);
                        setOwned(c,p,y>=hgt-2?DARK_OAK_PLANKS:(y<=3?BRICK:WHITE_TERRACOTTA),false);
                    }
                }
            }
            // Sails at North face (dNorth in [1.6 .. 2.8])
            if(dNorth>=1.5&&dNorth<=2.7&&Math.abs(dEast)<=4.5){
                int hubY=sy+hgt-2;
                for(int dy=-4;dy<=4;dy++){
                    int y=hubY+dy;
                    if(y<=sy+1||y>my)continue;
                    if(Math.abs(dEast)<=0.6||(dy==0&&Math.abs(dEast)<=4.5)){
                        p.set(bx,y,bz);
                        setOwned(c,p,OAK_FENCE,false);
                    }else if((Math.abs(dEast)<=1.6&&Math.abs(dy)>=1)||(Math.abs(dy)<=1&&Math.abs(dEast)>=1.0)){
                        p.set(bx,y,bz);
                        if(c.getBlockState(p).isAir())setOwned(c,p,WHITE_CONCRETE,false);
                    }
                }
            }
            return;
        }

        // Modern 3-blade wind turbine
        if("wind_turbine".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt=32;
            hgt=Math.max(16,Math.min(72,hgt));
            if(r<=1.25){
                for(int y=1;y<=hgt&&sy+y<=my;y++){
                    if(r<=(y<hgt/3?1.2:0.75)){
                        p.set(bx,sy+y,bz);
                        setOwned(c,p,WHITE_CONCRETE,false);
                    }
                }
            }
            // Nacelle & vertical + diagonal rotor sweep in East-West plane
            if(Math.abs(dNorth)<=1.2&&Math.abs(dEast)<=8.5){
                int hubY=Math.min(my-1,sy+hgt);
                int bladeLen=Math.min(9,Math.max(5,hgt/4));
                if(Math.abs(dEast)<=0.7){
                    for(int y=hubY;y<=Math.min(my,hubY+bladeLen);y++){
                        p.set(bx,y,bz);setOwned(c,p,QUARTZ,false);
                    }
                }
                // Two lower 120-degree blades
                int diagY=hubY-(int)Math.round(Math.abs(dEast)*0.58);
                if(Math.abs(dEast)>=0.7&&Math.abs(dEast)<=bladeLen&&diagY>sy+3&&diagY<=my){
                    p.set(bx,diagY,bz);setOwned(c,p,QUARTZ,false);
                }
            }
            return;
        }

        // Hyperboloid cooling tower (pinched waist, hollow shell)
        if("cooling_tower".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt=28;
            double baseR=(s.isArea&&s.nodes.length>=3)
                ?Math.max(4.5,maxInsetMeters(s)):6.5;
            if(r>baseR+0.8)return;
            for(int y=1;y<=hgt&&sy+y<=my;y++){
                double u=((double)y/hgt-0.65)/0.65;
                double rad=baseR*(0.68+0.32*u*u);
                if(Math.abs(r-rad)<=0.85){
                    p.set(bx,sy+y,bz);
                    setOwned(c,p,LIGHT_GRAY_CONCRETE,false);
                }
            }
            return;
        }

        // Elevated water tower (open legs + bulbous upper tank)
        if("water_tower".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt=18;
            if(r>3.2)return;
            int tankBot=Math.max(5,(int)Math.round(hgt*0.62));
            for(int y=1;y<=hgt&&sy+y<=my;y++){
                if(y<tankBot){
                    boolean leg=(Math.abs(Math.abs(dEast)-1.4)<0.65&&Math.abs(Math.abs(dNorth)-1.4)<0.65)
                        ||r<=0.65;
                    if(leg){
                        p.set(bx,sy+y,bz);
                        setOwned(c,p,r<=0.65?POLISHED_ANDESITE:MAST_FRAME,false);
                    }
                }else{
                    double mid=(tankBot+hgt)*0.5;
                    double half=Math.max(1.5,(hgt-tankBot)*0.5);
                    double dyNorm=(y-mid)/half;
                    double rad=3.0*Math.sqrt(Math.max(0.15,1.0-0.65*dyNorm*dyNorm));
                    if(r<=rad){
                        p.set(bx,sy+y,bz);
                        setOwned(c,p,TANK_WALL,false);
                    }
                }
            }
            return;
        }

        // Tower crane (lattice mast + horizontal jib)
        if("crane".equals(st)){
            int hgt=s.resolvedHeightBlocks();
            if(hgt<=0)hgt=24;
            if(Math.abs(dEast)<=0.75&&Math.abs(dNorth)<=0.75){
                for(int y=1;y<=hgt&&sy+y<=my;y++){
                    p.set(bx,sy+y,bz);
                    setOwned(c,p,MAST_FRAME,false);
                }
            }
            if(Math.abs(dNorth)<=0.65&&dEast>=-3.5&&dEast<=9.5&&sy+hgt<=my){
                p.set(bx,sy+hgt,bz);
                setOwned(c,p,YELLOW_CONCRETE,false);
            }
            return;
        }

        // Standard towers, lighthouses, chimneys, storage tanks, silos, masts
        boolean inside;
        if(s.isArea&&s.nodes.length>=3){
            inside=s.containsPoint(lat,lon);
        }else{
            double rad=switch(st){
                case "storage_tank","silo"->4.0;
                case "lighthouse"->2.6;
                case "tower","bell_tower","observation_tower",
                     "communications_tower","chimney"->2.0;
                default->0.6;};
            inside=r<=rad;
        }
        if(!inside)return;
        int hgt=s.resolvedHeightBlocks();
        if(hgt<=0)hgt=switch(st){
            case "communications_tower"->40;
            case "chimney"->25;
            case "lighthouse"->22;
            case "bell_tower","observation_tower","tower"->18;
            case "mast"->16;
            case "flagpole"->8;
            case "storage_tank","silo"->10;
            default->12;};
        for(int y=1;y<=hgt&&sy+y<=my;y++){
            if("lighthouse".equals(st)&&!s.isArea){
                double taper=2.5-0.8*((double)y/hgt);
                if(r>taper)continue;
                p.set(bx,sy+y,bz);
                BlockState lb=(y>=hgt-2)?GLASS_PANE:(((y/4)%2==0)?WHITE_CONCRETE:RED_CONCRETE);
                setOwned(c,p,lb,false);
            }else{
                BlockState wall=switch(st){
                    case "storage_tank","silo"->TANK_WALL;
                    case "mast","flagpole","communications_tower"->MAST_FRAME;
                    case "chimney"->BRICK;
                    case "bell_tower"->STONE_BRICK;
                    default->TOWER_WALL;};
                p.set(bx,sy+y,bz);
                setOwned(c,p,wall,false);
            }
        }
        if(("lighthouse".equals(st)||"communications_tower".equals(st))
                &&r<=1.2&&sy+hgt+1<=my){
            p.set(bx,sy+hgt+1,bz);
            setOwned(c, p,SEA_LANTERN,false);}}

    /**
     * power=substation|plant|switchgear (2D area) — a fenced switchyard: gravel/stone yard, an
     * iron fence with a gate, transformer bays and two gantry masts of the yard's own voltage.
     * Nothing was built for these before, so a 220 kV substation was bare ground.
     */
    private void placeSubstation(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int gy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(!s.containsPoint(lat,lon))return;
        if(hasBuildingAbove(c,p,bx,bz,gy))return;
        int maxY=c.getMaxBuildHeight()-2;
        int cx0=c.getPos().getMinBlockX(),cz0=c.getPos().getMinBlockZ();
        double ed=edgeDistMeters(lat,lon,s);
        int h=TerraDensityFunctions.blockHash(bx,bz);

        YardPlan plan = yardPlanFor(s);
        if (plan == null) return;
        double cosLat = Math.cos(Math.toRadians(plan.cLat()));
        double dn = (lat - plan.cLat()) * 111320.0;
        double de = (lon - plan.cLon()) * 111320.0 * cosLat;
        double along = dn * plan.ux() + de * plan.uy();       // metres along the yard's axis
        double across = -dn * plan.uy() + de * plan.ux();     // metres across it
        double halfLen = plan.halfLenM();
        double halfWid = plan.halfWidM();
        int bays = plan.bays();
        double span = Math.max(2.0, halfLen - 3.0);
        double gantryAcross = -Math.max(4.0, halfWid * 0.5);
        double gantrySpan = Math.max(5.0, Math.min(9.0, halfWid * 0.45));
        int gh = plan.gantryH();
        final double bayPitch = 2.0 * span / bays;
        int bayIdx = (int) Math.floor((along + span) / bayPitch);
        double bayOff = (along + span) - bayIdx * bayPitch - bayPitch * 0.5;  // metres from the bay centre
        double baySlot = -span + bayPitch * (bayIdx + 0.5);
        boolean inBay = bayIdx >= 0 && bayIdx < bays && Math.abs(baySlot) <= span;
        // Follow the outlined width at this bay station, keeping the masts one block off the fence.
        if (!YARD_BBOX_BAYS && inBay && plan.bayLo() != null && bayIdx < plan.bayLo().length) {
            double lo = plan.bayLo()[bayIdx];
            double hi = plan.bayHi()[bayIdx];
            if (hi - lo >= 6.0) {
                gantryAcross = lo + 1.0;
                gantrySpan = Math.min(gantrySpan, (hi - lo) - 2.0);
            } else if (hi - lo >= 2.0) {
                gantryAcross = lo + 0.5;
                gantrySpan = Math.max(1.0, (hi - lo) - 1.0);
            }
        }
        boolean nearBay = inBay && Math.abs(bayOff) <= Math.max(2.0, bayPitch * 0.30);

        // ── surface: one flat gravel apron, with a paved strip along the busbar and under the bays.
        // The old surface scattered smooth stone through the gravel at a hash that changed every few
        // blocks; from above it read as noise, not as a yard, and nothing in it followed the plan.
        boolean paved = Math.abs(across) <= 2.0
            || (nearBay && across >= gantryAcross - 2.0 && across <= gantryAcross + gantrySpan + 3.0);
        p.set(bx, gy, bz);
        setOwned(c, p, paved ? SMOOTH_STONE : COBBLESTONE, false);
        clearSafe(c, p, bx, bz, gy, 3);

        // ── perimeter fence, two blocks high
        if (ed < 1.3) {
            for (int y = 1; y <= 2; y++) {
                if (gy + y > maxY) break;
                p.set(bx, gy + y, bz);
                setOwned(c, p, MAST_FRAME, false);
            }
        }

        // ── busbar: a rail down the axis, carried on posts. This is the line the whole yard hangs
        // off, and the thing an incoming conductor lands on.
        if (plan.busbar() && Math.abs(across) <= 0.9 && Math.abs(along) <= halfLen - 2.0) {
            long postEvery = Math.round(along / 8.0) * 8L;              // a post every 8 blocks
            boolean post = Math.abs(along - postEvery) <= 0.6;
            if (gy + 4 <= maxY) { p.set(bx, gy + 4, bz); setOwned(c, p, Blocks.IRON_BLOCK.defaultBlockState(), false); }
            if (post) {
                for (int y = 1; y <= 3 && gy + y <= maxY; y++) {
                    p.set(bx, gy + y, bz);
                    setOwned(c, p, MAST_FRAME, false);
                }
            }
        }

        // ── one bay per slot: two masts a gantry-span apart with a beam across them, the transformer
        // that the bay exists for standing underneath, and a drop lead back to the busbar.
        if (inBay) {
            double mastA = gantryAcross;
            double mastB = gantryAcross + gantrySpan;
            boolean nearMast = Math.abs(across - mastA) <= 1.0 || Math.abs(across - mastB) <= 1.0;
            if (nearMast && Math.abs(bayOff) <= 1.0) {
                for (int y = 1; y <= gh && gy + y <= maxY; y++) {
                    p.set(bx, gy + y, bz);
                    setOwned(c, p, y == gh ? Blocks.IRON_BLOCK.defaultBlockState() : MAST_FRAME, false);
                }
            } else if (Math.abs(bayOff) <= 1.0 && across > mastA && across < mastB) {
                // the beam the conductors of this bay land on
                if (gy + gh <= maxY) { p.set(bx, gy + gh, bz); setOwned(c, p, MAST_FRAME, false); }
            } else if (Math.abs(bayOff) <= 1.0 && across >= mastB + 1.0 && across <= 0.9) {
                // drop lead from the beam back to the busbar
                if (gy + gh <= maxY) { p.set(bx, gy + gh, bz); setOwned(c, p, Blocks.CHAIN.defaultBlockState(), false); }
            }
            // transformer: a tank under the beam with three bushings on top
            double tA = mastA + 1.0, tB = mastB - 1.0;
            if (Math.abs(bayOff) <= 1.6 && across >= tA && across <= tB
                    && along >= baySlot - 1.6 && along <= baySlot + 1.6) {
                for (int y = 1; y <= 2 && gy + y <= maxY; y++) {
                    p.set(bx, gy + y, bz);
                    setOwned(c, p, Blocks.IRON_BLOCK.defaultBlockState(), false);
                }
                boolean bushing = Math.abs(Math.floorMod((int) Math.round(across), 3)) == 0;
                if (bushing && gy + 3 <= maxY) {
                    p.set(bx, gy + 3, bz);
                    setOwned(c, p, Blocks.CHAIN.defaultBlockState(), false);
                }
            }
        }
    }

    /** power=transformer (0D node) — one unit: a pad, an iron tank and three bushings. */
    private void placeTransformer(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int gy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.nodes==null||s.nodes.length==0)return;
        double dL=(lat-s.nodes[0].lat)*111320.0;
        double dN=(lon-s.nodes[0].lon)*111320.0*Math.cos(Math.toRadians(lat));
        if(Math.sqrt(dL*dL+dN*dN)>1.2)return;
        if(hasBuildingAbove(c,p,bx,bz,gy))return;
        int maxY=c.getMaxBuildHeight()-2;
        int cx0=c.getPos().getMinBlockX(),cz0=c.getPos().getMinBlockZ();
        for(int dx=-1;dx<=1;dx++)for(int dz=-1;dz<=1;dz++){
            int x=bx+dx,z=bz+dz;
            if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
            p.set(x,gy,z);
            setOwned(c,p,COBBLESTONE,false);}
        for(int y=1;y<=2&&gy+y<=maxY;y++)
            for(int dx=-1;dx<=1;dx++)for(int dz=-1;dz<=1;dz++){
                int x=bx+dx,z=bz+dz;
                if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
                p.set(x,gy+y,z);
                setOwned(c,p,Blocks.IRON_BLOCK.defaultBlockState(),false);}
        if(gy+3<=maxY)for(int dx=-1;dx<=1;dx++){
            int x=bx+dx;
            if(x<cx0||x>cx0+15)continue;
            p.set(x,gy+3,bz);
            setOwned(c,p,Blocks.CHAIN.defaultBlockState(),false);}}

    /** power=tower|pole — pylon lattice column. */
    /**
     * How tall a tower/pole is: its own height=* first (a surveyed tower height is real data),
     * then the voltage class. Kept in one place so the wire's cross-chunk cache and the tower
     * itself can never disagree.
     */
    private static int towerHeightFor(OsmStructureIndex.OsmStructure st,int voltage){
        if("pole".equals(st.subType))return 8;
        int tagH=(int)Math.round(st.height);
        // Same cap and the same rounding as towerPeakY, so a height=* tower and the conductor hung
        // on it can never disagree about how tall the tower is. They did: placePylon honoured
        // height=* while towerPeakY used the voltage class, i.e. a tagged tall tower stood with its
        // wire at the class height. Measured on the 120 m TenneT donau tower in var_height.
        if(tagH>0)return Math.max(6,Math.min(MAX_TAGGED_TOWER_H,tagH));
        return pylonHeightFor(voltage,null);
    }

    /**
     * Is this tower a portal / H-frame rather than a lattice? OSM maps the shape in
     * {@code design=*} (design=portal, design=h-frame_three-level), sometimes in
     * {@code structure=*}, and only niche mapping uses {@code tower:type}. Reading tower:type alone
     * built a lattice tower for all 33 mapped design=portal towers in one Dutch box.
     */
    private static boolean isFrameTower(OsmStructureIndex.OsmStructure s){
        if(s.rawTags==null)return false;
        for(String key:new String[]{"tower:type","design","structure"}){
            String v=s.rawTags.get(key);
            if(v==null)continue;
            String t=v.toLowerCase(java.util.Locale.ROOT);
            if(t.contains("portal")||t.contains("h-frame")||t.contains("h_frame")
                ||t.contains("hframe")||t.contains("portaal"))return true;
        }
        return false;
    }

    private void placePylon(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.nodes.length==0)return;
        double cosLat=Math.cos(Math.toRadians(lat));
        double dL=(lat-s.nodes[0].lat)*111320.0;
        double dN=(lon-s.nodes[0].lon)*111320.0*cosLat;
        // A frame tower is 7 blocks wide, so the chunk owning the tower node could not draw the
        // upright standing in the NEXT chunk and no other chunk ever runs placePylon for it: the
        // portal in the Dutch yard rendered with one upright. Both chunks may now run it for a frame
        // tower, each drawing the part of the frame that falls inside itself.
        boolean frame=isFrameTower(s);
        if(Math.sqrt(dL*dL+dN*dN)>(frame?5.0:1.0))return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        // The tile parser stamped this tower with the highest voltage of the lines through it; only
        // when that is missing (tile built without towers) fall back to the chunk's own view, which
        // is the chunk-order-dependent path that made a tower shorter than its own wire.
        int lineVoltage=s.towerNodeVoltage>0?s.towerNodeVoltage:powerVoltageThroughNode(s);
        boolean pole="pole".equals(s.subType);
        int hgt=towerHeightFor(s,lineVoltage);
        int my=c.getMaxBuildHeight()-2;
        int cx0=c.getPos().getMinBlockX(),cz0=c.getPos().getMinBlockZ();

        // 0D -> 1D: the PEAK is placed from the same terrain sample the wire uses
        // (towerBaseY), so a conductor can hang on it by construction. The legs then reach
        // down to the real ground even when that sample and the chunk surface disagree, which
        // is what used to leave the wire 20 blocks under a tower standing on a ridge.
        int peak=Math.min(my,towerBaseY(s.nodes[0],sy)+hgt);
        int baseY=Math.min(sy,peak-hgt);

        if(pole){                                   // minor line: one mast, one arm, one wire set
            for(int y=baseY+1;y<=peak&&y<=my;y++){
                p.set(bx,y,bz);
                setOwned(c,p,MAST_FRAME,false);}
            if(peak-1>baseY){
                for(int o=-1;o<=1;o++){
                    int x=bx+o;
                    if(x<cx0||x>cx0+15)continue;
                    p.set(x,peak-1,bz);
                    setOwned(c,p,MAST_FRAME,false);}}
            return;}

        boolean portal=frame;

        if(portal){
            // H-frame / portal: two uprights and a crossbeam, as used inside yards and on
            // distribution lines where a lattice tower would be wrong.
            int half=hgt>=18?3:2;
            // centre the frame on the TOWER's block, not on whichever column triggered the call
            double[] tb=tdf.fromGeo(s.nodes[0].lat,s.nodes[0].lon);
            if(tb!=null&&Double.isFinite(tb[0])&&Double.isFinite(tb[1])){
                bx=(int)Math.round(tb[0]); bz=(int)Math.round(tb[1]);}
            for(int sx=-1;sx<=1;sx+=2){
                int x=bx+sx*half;
                if(x<cx0||x>cx0+15)continue;
                for(int y=baseY+1;y<=peak&&y<=my;y++){
                    p.set(x,y,bz);
                    setOwned(c,p,MAST_FRAME,false);}}
            for(int y=peak-1;y<=peak;y++){
                if(y>my)continue;
                for(int o=-half;o<=half;o++){
                    int x=bx+o;
                    if(x<cx0||x>cx0+15)continue;
                    p.set(x,y,bz);
                    setOwned(c,p,MAST_FRAME,false);}}
            return;}

        // Lattice tower: four legs that TAPER towards the peak, a brace ring every four
        // blocks, one or two crossarm pairs at exactly the conductor levels the wire uses
        // (peak-1 and peak-2), and an earthing peak above them.
        int baseHalf=hgt>=24?2:1;
        int legTop=peak-2;
        for(int y=baseY+1;y<=legTop;y++){
            double f=legTop>baseY+1?(double)(y-baseY-1)/(legTop-baseY-1):1;
            int half=(int)Math.round(baseHalf+(1-baseHalf)*f);
            for(int sx=-1;sx<=1;sx+=2)for(int sz=-1;sz<=1;sz+=2){
                int x=bx+sx*half,z=bz+sz*half;
                if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
                p.set(x,y,z);
                setOwned(c,p,MAST_FRAME,false);}}
        for(int y=baseY+4;y<legTop;y+=4){                       // brace rings
            if(y>my)break;
            for(int dz=-baseHalf;dz<=baseHalf;dz++)for(int dx=-baseHalf;dx<=baseHalf;dx++){
                if(dx!=0&&dz!=0&&Math.abs(dx)!=baseHalf&&Math.abs(dz)!=baseHalf)continue;
                int x=bx+dx,z=bz+dz;
                if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
                p.set(x,y,z);
                setOwned(c,p,MAST_FRAME,false);}}
        int armRows=hgt>=24?2:1;
        for(int row=0;row<armRows;row++){
            int ay=peak-1-row;                                   // conductor level
            if(ay<=baseY||ay>my)continue;
            int half=row==0?3:4;
            for(int o=-half;o<=half;o++){
                for(int ax=0;ax<2;ax++){
                    int x=bx+(ax==0?o:0),z=bz+(ax==0?0:o);
                    if(x<cx0||x>cx0+15||z<cz0||z>cz0+15)continue;
                    p.set(x,ay,z);
                    setOwned(c,p,MAST_FRAME,false);}}}
        if(peak<=my){                                            // earthing peak + shield posts
            for(int o=-1;o<=1;o++){
                int x=bx+o;
                if(x<cx0||x>cx0+15)continue;
                p.set(x,peak,bz);
                setOwned(c,p,MAST_FRAME,false);}}}

    /** aeroway=runway|taxiway — wide paved strip. */
    private void placeRunway(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        boolean runway=
            "runway".equals(s.subType);
        double hw=s.explicitWidth>0
            ?Math.min(s.explicitWidth/2.0,40.0)
            :(runway?22.0:11.0);
        hw*=config.roadWidthScale;
        double dist=s.distanceToLine(lat,lon);
        if(dist>hw)return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        setOwned(c, p,RUNWAY_SURFACE,false);
        clearSafe(c,p,bx,bz,sy,2);
        // centreline markings on runways
        if(runway&&dist<0.6){
            int h=TerraDensityFunctions
                .blockHash(bx,bz);
            if(h%2==0){
                p.set(bx,sy,bz);
                setOwned(c, p,
                    ROAD_MARKING_WHITE,false);}}}

    /** aeroway=apron|helipad — paved area. */
    private void placeApron(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy){
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        p.set(bx,sy,bz);
        setOwned(c, p,APRON_SURFACE,false);
        clearSafe(c,p,bx,bz,sy,1);}

    /** leisure=swimming_pool|ice_rink — water or ice with a clean rim. */
    private void placePool(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(!s.containsPoint(lat,lon))return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        clearSafe(c,p,bx,bz,sy,8);
        double ed=edgeDistMeters(lat,lon,s);
        p.set(bx,sy,bz);
        if(ed<1.0)
            setOwned(c, p,POOL_RIM,false);
        else if("ice_rink".equals(s.subType)){
            setOwned(c, p,Blocks.PACKED_ICE.defaultBlockState(),false);
        }else{
            setOwned(c, p,WATER_BLOCK,false);
            p.set(bx,sy-1,bz);
            setOwned(c, p,POOL_RIM,false);}}

    /** railway=platform — raised platform strip/area. */
    private void placePlatform(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.underground||s.indoorUpperLevel)return;
        boolean inside=s.isArea&&s.nodes.length>=3
            ?s.containsPoint(lat,lon)
            :s.distanceToLine(lat,lon)
                <=(s.explicitWidth>0
                    ?Math.min(s.explicitWidth/2.0,6.0)
                    :2.0);
        if(!inside)return;
        if(isBlockedBySolidBuildingAt(c,p,bx,bz,sy,lat,lon))return;
        int my=c.getMaxBuildHeight()-2;
        if(sy+1<=my){
            p.set(bx,sy+1,bz);
            if(c.getBlockState(p).is(Blocks.RAIL))return;
            setOwned(c, p,PLATFORM_SURFACE,false);
            clearSafe(c,p,bx,bz,sy+1,1);}}

    // ================================================================
    // HEIGHT / LEVEL
    // ================================================================

    private int resolveWallHeight(
            OsmStructureIndex.OsmStructure s){
        if(s.height>0){
            int h=(int)Math.ceil(s.height);
            if(s.roofHeight>0)
                h=Math.max(FLOOR_HEIGHT,
                    h-(int)Math.ceil(s.roofHeight));
            return Math.min(h,512);}
        if(s.levels>0)
            return Math.min(s.levels*FLOOR_HEIGHT,512);
        return estimateLevels(s)*FLOOR_HEIGHT;}

    private static final net.buildtheearth.terraminusminus.dataset.builtin.Climate.Temperature CLIMATE_TEMP =
        new net.buildtheearth.terraminusminus.dataset.builtin.Climate.Temperature();
    private static final net.buildtheearth.terraminusminus.dataset.builtin.Climate.Precipitation CLIMATE_PRECIP =
        new net.buildtheearth.terraminusminus.dataset.builtin.Climate.Precipitation();

    private static double sampleClimateTemp(double lat, double lon) {
        try {
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat < -90 || lat > 90 || lon < -180 || lon > 180) {
                return 14.0;
            }
            return CLIMATE_TEMP.getAsync(lon, lat).join();
        } catch (Exception ignored) {
            return 14.0;
        }
    }

    private static double sampleClimatePrecip(double lat, double lon) {
        try {
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat < -90 || lat > 90 || lon < -180 || lon > 180) {
                return 750.0;
            }
            return CLIMATE_PRECIP.getAsync(lon, lat).join();
        } catch (Exception ignored) {
            return 750.0;
        }
    }

    /** True Shoelace polygon area in m^2 (immune to 45-degree diagonal bounding-box inflation). */
    private static double polygonAreaSqMeters(OsmStructureIndex.OsmStructure s) {
        if (s == null || s.nodes == null || s.nodes.length < 3) return 0.0;
        double cl = (s.minLat + s.maxLat) * 0.5;
        double cos = Math.max(0.1, Math.cos(Math.toRadians(cl)));
        double sum = 0.0;
        int n = s.nodes.length;
        for (int i = 0; i < n; i++) {
            OsmStructureIndex.OsmNode a = s.nodes[i];
            OsmStructureIndex.OsmNode b = s.nodes[(i + 1) % n];
            double ax = (a.lon - s.minLon) * 111320.0 * cos;
            double ay = (a.lat - s.minLat) * 111320.0;
            double bx = (b.lon - s.minLon) * 111320.0 * cos;
            double by = (b.lat - s.minLat) * 111320.0;
            sum += (ax * by - bx * ay);
        }
        double area = Math.abs(sum) * 0.5;
        if (area < 1.0) {
            area = (s.maxLat - s.minLat) * 111320.0
                * (s.maxLon - s.minLon) * 111320.0 * cos;
        }
        return area;
    }

    private int estimateLevels(
            OsmStructureIndex.OsmStructure s){
        if(s.levels>0)return s.levels;
        if(s.nodes==null||s.nodes.length<3
                ||Double.isNaN(s.minLat)
                ||Double.isNaN(s.maxLat))return 1;
        String sub=s.subType!=null?s.subType.toLowerCase(java.util.Locale.ROOT):"yes";
        if("shed".equals(sub)||"garage".equals(sub)||"garages".equals(sub)
                ||"hut".equals(sub)||"cabin".equals(sub)||"roof".equals(sub)){
            return 1;
        }
        double am=polygonAreaSqMeters(s);
        if("industrial".equals(sub)||"warehouse".equals(sub)||"hangar".equals(sub)||"barn".equals(sub)){
            return am<800?1:2;
        }
        if(am<38)return 1;
        if(am<160)return 2;
        if(am<520)return 3;
        if(am<2000)return 4;
        return 5;}

    private double maxInsetMeters(
            OsmStructureIndex.OsmStructure s){
        double cl=(s.minLat+s.maxLat)/2.0;
        return Math.min(
            (s.maxLat-s.minLat)*111320.0,
            (s.maxLon-s.minLon)*111320.0
            *Math.cos(Math.toRadians(cl)))/2.0;}

    private RoofType resolveRoofType(String roofShape,
            int hash,int levels){
        if(roofShape!=null&&!roofShape.isEmpty())
            return switch(roofShape.toLowerCase(java.util.Locale.ROOT)){
                case "gabled","gabled_row"->RoofType.GABLED;
                case "gambrel"->RoofType.GAMBREL;
                case "saltbox"->RoofType.SALTBOX;
                case "sawtooth"->RoofType.SAWTOOTH;
                case "hipped","half-hipped","side_half-hipped"->RoofType.HIPPED;
                case "side_hipped"->RoofType.SIDE_HIPPED;
                case "pyramidal"->RoofType.PYRAMIDAL;
                case "cone","conical"->RoofType.CONE;
                case "dome","round","half-dome"->RoofType.DOME;
                case "apse"->RoofType.APSE;
                case "onion"->RoofType.ONION;
                case "bell"->RoofType.BELL;
                case "mansard"->RoofType.MANSARD;
                case "skillion","lean_to","mono_pitched"->RoofType.SKILLION;
                case "flat"->RoofType.FLAT;
                default->RoofType.FLAT;};
        if(levels>=4)return RoofType.FLAT;
        return(hash%3==0)?RoofType.GABLED
            :RoofType.FLAT;}

    // ================================================================
    // BUILDING STYLES
    // ================================================================

    private BuildingStyle colourStyle(
            OsmStructureIndex.OsmStructure s,int h){
        BlockState w=colourToBlock(s.colour,false);
        BlockState r;
        if(s.roofMaterial!=null&&"copper".equalsIgnoreCase(s.roofMaterial.trim())
                &&(s.roofColour==null||s.roofColour.isEmpty()
                    ||colourToBlock(s.roofColour,true)==LIGHT_GRAY_CONCRETE
                    ||colourToBlock(s.roofColour,true)==GRAY_CONCRETE)){
            r=Blocks.OXIDIZED_COPPER.defaultBlockState();
        }else if(s.roofColour!=null&&!s.roofColour.isEmpty()){
            r=colourToBlock(s.roofColour,true);
        }else{
            r=selRoof(s.roofMaterial,h);
        }
        return new BuildingStyle(w,darken(w,h),
            pillar(w),FLOOR_STONE,ROOF_SMOOTH_STONE,r,
            GLASS_PANE,OAK_DOOR_L,OAK_DOOR_U,
            COBBLESTONE,LANTERN,selStepBlock(w,h),
            resolveRoofType(s.roofShape,h,
                estimateLevels(s)));}

    private BuildingStyle determineBuildingStyle(
            OsmStructureIndex.OsmStructure s,int hash){
        String mat=s.material!=null
            ?s.material.toLowerCase():"";
        String sub=s.subType!=null
            ?s.subType.toLowerCase():"yes";
        int levels=estimateLevels(s);
        RoofType rt=resolveRoofType(
            s.roofShape,hash,levels);
        if(!mat.isEmpty())return matStyle(mat,
            s.roofMaterial!=null
            ?s.roofMaterial.toLowerCase():"",
            rt,hash);
        // Type-2 footprint morphology classification when subType is untagged ("yes")
        if("yes".equals(sub)&&s.nodes!=null&&s.nodes.length>=3){
            double am=polygonAreaSqMeters(s);
            if(am<28.0)return smlStyle(hash);
            if(am>=900.0&&levels<=2)return indStyle(hash,rt);
        }
        return switch(sub){
            case "apartments","residential",
                 "house","detached",
                 "semidetached_house","terrace"
                ->resStyle(hash,rt,levels);
            case "commercial","office",
                 "retail","shop","civic","public"
                ->comStyle(hash,rt,levels);
            case "industrial","warehouse",
                 "hangar","factory"
                ->indStyle(hash,rt);
            case "church","cathedral","chapel",
                 "temple","mosque","synagogue"
                ->relStyle(hash,rt);
            case "school","university","college",
                 "kindergarten"
                ->eduStyle(hash,rt,levels);
            case "hospital","clinic"
                ->hosStyle(hash);
            case "hotel","motel"
                ->hotStyle(hash,rt,levels);
            case "garage","shed","cabin","hut"
                ->smlStyle(hash);
            case "barn","farm","farm_auxiliary"
                ->frmStyle(hash);
            case "train_station","station",
                 "transportation","transport",
                 "public_transport","bus_station",
                 "terminal","railway_station",
                 "tram_station","subway_station",
                 "monorail_station"
                ->staStyle(hash,rt,levels);
            default->defStyle(s,hash,rt,levels);
        };}

    private BuildingStyle matStyle(String m,String rm,
            RoofType rt,int h){
        BlockState w=switch(m){
            case "brick"->BRICK;
            case "stone"->STONE_BRICK;
            case "concrete"->selCon(h);
            case "wood","timber"->selWood(h);
            case "glass"->LIGHT_BLUE_GLASS;
            case "metal","steel"->GRAY_CONCRETE;
            case "plaster","render"->WHITE_CONCRETE;
            default->BRICK;};
        return new BuildingStyle(w,darken(w,h),
            pillar(w),FLOOR_STONE,ROOF_SMOOTH_STONE,
            selRoof(rm,h),GLASS_PANE,
            OAK_DOOR_L,OAK_DOOR_U,COBBLESTONE,LANTERN,
            selStepBlock(w,h),rt);}

    private BuildingStyle resStyle(int h,RoofType rt,
            int l){
        int v=h%8;
        BlockState w=switch(v){
            case 0->BRICK;
            case 1->WHITE_TERRACOTTA;
            case 2->LIGHT_GRAY_TERRACOTTA;
            case 3->BROWN_TERRACOTTA;
            case 4->WHITE_CONCRETE;
            case 5->ORANGE_TERRACOTTA;
            case 6->YELLOW_TERRACOTTA;
            default->LIGHT_GRAY_CONCRETE;};
        if(l<=2&&rt==RoofType.FLAT)
            rt=RoofType.GABLED;
        return new BuildingStyle(w,darken(w,h),
            (v<=3)?STONE_BRICK:POLISHED_ANDESITE,
            (h%2==0)?FLOOR_OAK:FLOOR_SPRUCE,
            selRoof("",h),selRoof("",h),GLASS_PANE,
            OAK_DOOR_L,OAK_DOOR_U,COBBLESTONE,LANTERN,
            selStepBlock(w,h),rt);}

    private BuildingStyle comStyle(int h,RoofType rt,
            int l){
        BlockState w=switch(h%6){
            case 0->LIGHT_GRAY_CONCRETE;
            case 1->WHITE_CONCRETE;
            case 2->GRAY_CONCRETE;
            case 3->QUARTZ;
            case 4->SMOOTH_QUARTZ;
            default->POLISHED_DIORITE;};
        return new BuildingStyle(w,GRAY_CONCRETE,
            QUARTZ_PILLAR,FLOOR_POLISHED,
            ROOF_SMOOTH_STONE,ROOF_SMOOTH_STONE,
            (l>=3)?LIGHT_BLUE_GLASS:GLASS_PANE,
            IRON_DOOR_L,IRON_DOOR_U,SMOOTH_STONE,
            SEA_LANTERN,selStepBlock(w,h),
            (l>=4)?RoofType.FLAT:rt);}

    private BuildingStyle indStyle(int h,RoofType rt){
        BlockState w=switch(h%3){
            case 0->GRAY_CONCRETE;
            case 1->LIGHT_GRAY_CONCRETE;
            default->COBBLESTONE;};
        return new BuildingStyle(w,GRAY_CONCRETE,
            GRAY_CONCRETE,FLOOR_STONE,ROOF_COBBLE,
            ROOF_COBBLE,GLASS_PANE,
            IRON_DOOR_L,IRON_DOOR_U,COBBLESTONE,
            GLOWSTONE,selStepBlock(w,h),RoofType.FLAT);}

    private BuildingStyle relStyle(int h,RoofType rt){
        return new BuildingStyle(STONE_BRICK,
            POLISHED_ANDESITE,QUARTZ_PILLAR,
            FLOOR_STONE,ROOF_STONE_BRICK,
            ROOF_STONE_BRICK,GLASS_PANE,
            OAK_DOOR_L,OAK_DOOR_U,STONE_BRICK,LANTERN,
            STONE_BRICK,RoofType.PYRAMIDAL);}

    private BuildingStyle eduStyle(int h,RoofType rt,
            int l){
        BlockState w=(h%2==0)?BRICK:RED_TERRACOTTA;
        return new BuildingStyle(w,STONE_BRICK,
            STONE_BRICK,FLOOR_STONE,ROOF_BRICK,
            ROOF_BRICK,GLASS_PANE,
            IRON_DOOR_L,IRON_DOOR_U,STONE_BRICK,LANTERN,
            selStepBlock(w,h),
            (l>=3)?RoofType.FLAT:RoofType.GABLED);}

    private BuildingStyle hosStyle(int h){
        return new BuildingStyle(WHITE_CONCRETE,
            LIGHT_GRAY_CONCRETE,WHITE_CONCRETE,
            FLOOR_STONE,ROOF_SMOOTH_STONE,
            ROOF_SMOOTH_STONE,GLASS_PANE,
            IRON_DOOR_L,IRON_DOOR_U,SMOOTH_STONE,
            SEA_LANTERN,SMOOTH_QUARTZ,RoofType.FLAT);}

    private BuildingStyle hotStyle(int h,RoofType rt,
            int l){
        BlockState w=switch(h%3){
            case 0->QUARTZ;
            case 1->WHITE_CONCRETE;
            default->SMOOTH_QUARTZ;};
        return new BuildingStyle(w,GRAY_CONCRETE,
            QUARTZ_PILLAR,FLOOR_POLISHED,
            ROOF_SMOOTH_STONE,ROOF_SMOOTH_STONE,
            LIGHT_BLUE_GLASS,IRON_DOOR_L,IRON_DOOR_U,
            SMOOTH_QUARTZ,SEA_LANTERN,selStepBlock(w,h),
            (l>=4)?RoofType.FLAT:rt);}

    private BuildingStyle smlStyle(int h){
        BlockState w=switch(h%3){
            case 0->OAK_PLANKS;
            case 1->COBBLESTONE;
            default->SPRUCE_PLANKS;};
        return new BuildingStyle(w,w,OAK_LOG,
            FLOOR_OAK,ROOF_DARK_OAK,ROOF_DARK_OAK,
            GLASS_PANE,OAK_DOOR_L,OAK_DOOR_U,
            COBBLESTONE,LANTERN,selStepBlock(w,h),
            RoofType.GABLED);}

    private BuildingStyle frmStyle(int h){
        BlockState w=(h%2==0)?OAK_PLANKS:SPRUCE_PLANKS;
        return new BuildingStyle(w,STRIPPED_OAK_LOG,
            OAK_LOG,FLOOR_OAK,ROOF_SPRUCE,ROOF_SPRUCE,
            GLASS_PANE,SPRUCE_DOOR_L,SPRUCE_DOOR_U,
            COBBLESTONE,LANTERN,selStepBlock(w,h),
            RoofType.GABLED);}

    private BuildingStyle staStyle(int h,RoofType rt,
            int l){
        BlockState w=switch(h%3){
            case 0->STONE_BRICK;
            case 1->SMOOTH_STONE;
            default->POLISHED_ANDESITE;};
        return new BuildingStyle(w,POLISHED_ANDESITE,
            QUARTZ_PILLAR,FLOOR_STONE,ROOF_STONE_BRICK,
            ROOF_STONE_BRICK,GLASS_PANE,
            IRON_DOOR_L,IRON_DOOR_U,STONE_BRICK,
            SEA_LANTERN,selStepBlock(w,h),
            (l>=2)?RoofType.FLAT:RoofType.HIPPED);}

    private BuildingStyle defStyle(
            OsmStructureIndex.OsmStructure s,
            int h,RoofType rt,int l){
        double lat=(s!=null&&Double.isFinite(s.minLat))?(s.minLat+s.maxLat)*0.5:48.0;
        double lon=(s!=null&&Double.isFinite(s.minLon))?(s.minLon+s.maxLon)*0.5:10.0;
        double temp=sampleClimateTemp(lat,lon);
        double precip=sampleClimatePrecip(lat,lon);
        int geoClass=net.buildtheearth.terraplusplus.generator.UndergroundGeology.mappedClass(lat,lon);
        boolean hasExplicitRoof=(s!=null&&s.roofShape!=null&&!s.roofShape.isEmpty());

        BlockState w;
        BlockState rf;
        // Arid / desert vernacular (North Africa, Middle East, SW US, arid South Asia)
        if(precip<380.0&&temp>16.5){
            w=switch(h%5){
                case 0->Blocks.SMOOTH_SANDSTONE.defaultBlockState();
                case 1->WHITE_TERRACOTTA;
                case 2->Blocks.MUD_BRICKS.defaultBlockState();
                case 3->YELLOW_TERRACOTTA;
                default->WHITE_CONCRETE;};
            rf=ROOF_SMOOTH_STONE;
            if(!hasExplicitRoof)rt=RoofType.FLAT;
        }
        // Cold / boreal / alpine vernacular (Scandinavia, Canada, Siberia, Alps)
        else if(temp<5.5){
            w=switch(h%5){
                case 0->SPRUCE_PLANKS;
                case 1->OAK_PLANKS;
                case 2->STONE_BRICK;
                case 3->RED_TERRACOTTA;
                default->WHITE_TERRACOTTA;};
            rf=(h%2==0)?ROOF_DARK_OAK:ROOF_COBBLE;
            if(!hasExplicitRoof&&l<=3)rt=RoofType.GABLED;
        }
        // Tropical / monsoon vernacular (India, SE Asia, Equatorial Americas/Africa)
        else if(temp>21.0){
            w=switch(h%6){
                case 0->WHITE_CONCRETE;
                case 1->LIGHT_GRAY_CONCRETE;
                case 2->WHITE_TERRACOTTA;
                case 3->YELLOW_TERRACOTTA;
                case 4->BRICK;
                default->ORANGE_TERRACOTTA;};
            rf=(h%3==0)?ROOF_BRICK:ROOF_SMOOTH_STONE;
            if(!hasExplicitRoof)rt=(l<=2&&precip>1300.0&&h%2==0)?RoofType.HIPPED:RoofType.FLAT;
        }
        // Temperate masonry & regional geology vernacular (Europe, East Asia, N. America)
        else{
            BlockState localStone=switch(geoClass){
                case 3->Blocks.SMOOTH_SANDSTONE.defaultBlockState();
                case 6->QUARTZ;
                case 4,9,13->Blocks.POLISHED_GRANITE.defaultBlockState();
                default->STONE_BRICK;};
            w=switch(h%8){
                case 0,1->BRICK;
                case 2->localStone;
                case 3->WHITE_TERRACOTTA;
                case 4->WHITE_CONCRETE;
                case 5->LIGHT_GRAY_TERRACOTTA;
                case 6->OAK_PLANKS;
                default->LIGHT_GRAY_CONCRETE;};
            rf=selRoof("",h);
            if(!hasExplicitRoof&&l<=3)rt=(h%3==0)?RoofType.HIPPED:RoofType.GABLED;
        }
        return new BuildingStyle(w,darken(w,h),
            pillar(w),(h%2==0)?FLOOR_OAK:FLOOR_STONE,
            rf,rf,GLASS_PANE,
            OAK_DOOR_L,OAK_DOOR_U,COBBLESTONE,LANTERN,
            selStepBlock(w,h),rt);}

    // ================================================================
    // MATERIAL SELECTORS
    // ================================================================

    private BlockState selCon(int h){
        return switch(h%8){
            case 0->WHITE_CONCRETE;
            case 1->LIGHT_GRAY_CONCRETE;
            case 2->GRAY_CONCRETE;
            case 3->BROWN_CONCRETE;
            case 4->CYAN_CONCRETE;
            case 5->YELLOW_CONCRETE;
            case 6->ORANGE_CONCRETE;
            default->LIME_CONCRETE;};}

    private BlockState selWood(int h){
        return switch(h%4){
            case 0->OAK_PLANKS;
            case 1->SPRUCE_PLANKS;
            case 2->BIRCH_PLANKS;
            default->DARK_OAK_PLANKS;};}

    private BlockState selRoof(String m,int h){
        if(m!=null&&!m.isEmpty())
            return switch(m.toLowerCase(java.util.Locale.ROOT)){
                case "copper"->Blocks.OXIDIZED_COPPER.defaultBlockState();
                case "tile","roof_tiles","tiles","terracotta","clay_tiles"->ROOF_BRICK;
                case "metal","steel","tin","zinc","lead","aluminium"
                    ->ROOF_STONE_BRICK;
                case "wood","thatch","wood_shingles"->ROOF_DARK_OAK;
                case "slate"->Blocks.DEEPSLATE_TILES.defaultBlockState();
                default->ROOF_STONE_BRICK;};
        return switch(h%5){
            case 0->ROOF_BRICK;
            case 1->ROOF_DARK_OAK;
            case 2->ROOF_SPRUCE;
            case 3->ROOF_COBBLE;
            default->ROOF_STONE_BRICK;};}

    private BlockState darken(BlockState w,int h){
        if(w==BRICK)return STONE_BRICK;
        if(w==WHITE_CONCRETE)return LIGHT_GRAY_CONCRETE;
        if(w==LIGHT_GRAY_CONCRETE)return GRAY_CONCRETE;
        if(w==BROWN_CONCRETE)return BROWN_TERRACOTTA;
        if(w==WHITE_TERRACOTTA)
            return LIGHT_GRAY_TERRACOTTA;
        if(w.is(Blocks.SMOOTH_SANDSTONE))return SANDSTONE;
        if(w==OAK_PLANKS)return STRIPPED_OAK_LOG;
        if(w==QUARTZ)return SMOOTH_QUARTZ;
        return w;}

    private BlockState pillar(BlockState w){
        if(w==BRICK||w==STONE_BRICK)
            return POLISHED_ANDESITE;
        if(w.is(Blocks.SMOOTH_SANDSTONE)||w==SANDSTONE)
            return SANDSTONE;
        if(w==OAK_PLANKS||w==SPRUCE_PLANKS)
            return OAK_LOG;
        if(w==QUARTZ||w==SMOOTH_QUARTZ)
            return QUARTZ_PILLAR;
        return POLISHED_ANDESITE;}

    private BlockState selStepBlock(BlockState wall,
            int h){
        if(wall==OAK_PLANKS)return OAK_PLANKS;
        if(wall==SPRUCE_PLANKS)return SPRUCE_PLANKS;
        if(wall==BIRCH_PLANKS)return BIRCH_PLANKS;
        if(wall==DARK_OAK_PLANKS)return DARK_OAK_PLANKS;
        if(wall==BRICK||wall==STONE_BRICK)
            return STONE_BRICK;
        if(wall==COBBLESTONE)return COBBLESTONE;
        if(wall==POLISHED_ANDESITE
                ||wall==POLISHED_DIORITE)
            return POLISHED_ANDESITE;
        if(wall==QUARTZ||wall==SMOOTH_QUARTZ)
            return SMOOTH_QUARTZ;
        if(wall.is(Blocks.SMOOTH_SANDSTONE)||wall==SANDSTONE||wall==RED_SANDSTONE)
            return SANDSTONE;
        return SMOOTH_STONE;}

    // ================================================================
    // UTILITY
    // ================================================================

    private void clearSafe(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,int cnt){
        int my=c.getMaxBuildHeight()-1;
        for(int i=1;i<=cnt;i++){
            if(sy+i>my)break;
            p.set(bx,sy+i,bz);
            BlockState e=c.getBlockState(p);
            if(!e.isAir()&&!isBuildingBlock(e))
                setOwned(c, p,AIR,false);}}

    private BlockState pickF(int h){
        return switch(h%5){
            case 0->FLOWER_DANDELION;
            case 1->FLOWER_POPPY;
            case 2->FLOWER_CORNFLOWER;
            case 3->FLOWER_ALLIUM;
            default->FLOWER_AZURE;};}

    private boolean canPlantTreeOnColumn(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int sy,int bz){
        p.set(bx,sy,bz);
        BlockState ground=c.getBlockState(p);
        if(ground.isAir()||isWaterBlock(ground))return false;
        boolean naturalSoil=ground.is(Blocks.GRASS_BLOCK)
            ||ground.is(Blocks.DIRT)
            ||ground.is(Blocks.COARSE_DIRT)
            ||ground.is(Blocks.PODZOL)
            ||ground.is(Blocks.ROOTED_DIRT)
            ||ground.is(Blocks.MYCELIUM)
            ||ground.is(Blocks.MOSS_BLOCK)
            ||ground.is(Blocks.MUD)
            ||ground.is(Blocks.FARMLAND);
        if(!naturalSoil)return false;
        p.set(bx,sy+1,bz);
        BlockState above=c.getBlockState(p);
        return above.isAir()
            ||isNaturalCanopyOrPlantBlock(above)
            ||above.is(Blocks.DANDELION)
            ||above.is(Blocks.POPPY)
            ||above.is(Blocks.CORNFLOWER)
            ||above.is(Blocks.ALLIUM)
            ||above.is(Blocks.AZURE_BLUET);}

    private void placeTree(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,int h,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            bridges){
        if(!canPlantTreeOnColumn(c,p,bx,sy,bz))return;
        if(shouldBlockTreeAt(lat,lon,roads,bridges))
            return;
        int th=4+(h%3);
        int my=c.getMaxBuildHeight()-1;
        BlockState lf=switch(h%3){
            case 0->OAK_LEAVES;
            case 1->BIRCH_LEAVES;
            default->SPRUCE_LEAVES;};
        for(int y=1;y<=th&&sy+y<=my;y++){
            p.set(bx,sy+y,bz);
            setOwned(c, p,OAK_LOG,false);}
        int cb=sy+th-1,ct=sy+th+2;
        for(int cy=cb;cy<=ct&&cy<=my;cy++){
            int r=(cy==ct)?1:2;
            for(int dx=-r;dx<=r;dx++)
                for(int dz=-r;dz<=r;dz++){
                    if(dx==0&&dz==0&&cy<ct)continue;
                    if(Math.abs(dx)==r
                            &&Math.abs(dz)==r
                            &&(h+cy)%3==0)continue;
                    int tx=bx+dx,tz=bz+dz;
                    int lx=tx-c.getPos()
                        .getMinBlockX();
                    int lz=tz-c.getPos()
                        .getMinBlockZ();
                    if(lx<0||lx>=16||lz<0||lz>=16)
                        continue;
                    p.set(tx,cy,tz);
                    if(c.getBlockState(p).isAir())
                        setOwned(c, p,lf,false);}}}

    private void placeSpeciesTree(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,int h,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges,
            String leafType){
        if(!canPlantTreeOnColumn(c,p,bx,sy,bz))return;
        if(shouldBlockTreeAt(lat,lon,roads,bridges))return;
        int my=c.getMaxBuildHeight()-1;
        boolean conifer="needleleaved".equalsIgnoreCase(leafType)
            ||(!"broadleaved".equalsIgnoreCase(leafType)&&h%3==2);
        BlockState log=conifer?Blocks.SPRUCE_LOG.defaultBlockState()
            :((h%4==1)?Blocks.BIRCH_LOG.defaultBlockState():OAK_LOG);
        BlockState lf=conifer?SPRUCE_LEAVES:((h%4==1)?BIRCH_LEAVES:OAK_LEAVES);
        int th=conifer?(5+(h%3)):(4+(h%3));
        for(int y=1;y<=th&&sy+y<=my;y++){
            p.set(bx,sy+y,bz);
            setOwned(c,p,log,false);}
        int cb=conifer?(sy+2):(sy+th-1);
        int ct=sy+th+2;
        for(int cy=cb;cy<=ct&&cy<=my;cy++){
            int r=conifer?((ct-cy>=2)?2:1):((cy==ct)?1:2);
            for(int dx=-r;dx<=r;dx++)
                for(int dz=-r;dz<=r;dz++){
                    if(dx==0&&dz==0&&cy<=sy+th)continue;
                    if(Math.abs(dx)==r&&Math.abs(dz)==r&&(conifer||(h+cy)%3==0))continue;
                    int tx=bx+dx,tz=bz+dz;
                    int lx=tx-c.getPos().getMinBlockX();
                    int lz=tz-c.getPos().getMinBlockZ();
                    if(lx<0||lx>=16||lz<0||lz>=16)continue;
                    p.set(tx,cy,tz);
                    if(c.getBlockState(p).isAir())setOwned(c,p,lf,false);}}}

    private void placeOrchardTree(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,int h,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges){
        if(!canPlantTreeOnColumn(c,p,bx,sy,bz))return;
        if(shouldBlockTreeAt(lat,lon,roads,bridges))return;
        int my=c.getMaxBuildHeight()-1;
        BlockState lf=(h%3==0)?Blocks.FLOWERING_AZALEA_LEAVES.defaultBlockState():OAK_LEAVES;
        for(int y=1;y<=3&&sy+y<=my;y++){
            p.set(bx,sy+y,bz);
            setOwned(c,p,OAK_LOG,false);}
        for(int cy=sy+3;cy<=sy+4&&cy<=my;cy++){
            int r=(cy==sy+4)?1:1;
            for(int dx=-r;dx<=r;dx++)
                for(int dz=-r;dz<=r;dz++){
                    if(dx==0&&dz==0&&cy==sy+3)continue;
                    int tx=bx+dx,tz=bz+dz;
                    int lx=tx-c.getPos().getMinBlockX();
                    int lz=tz-c.getPos().getMinBlockZ();
                    if(lx<0||lx>=16||lz<0||lz>=16)continue;
                    p.set(tx,cy,tz);
                    if(c.getBlockState(p).isAir())setOwned(c,p,lf,false);}}}
}