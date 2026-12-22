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
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.BridgeStructure;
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
    private static final int MIN_PILLAR_HEIGHT = 3;
    private static final int MIN_LEVELS_FOR_STAIRS = 2;

    private static final double
        LAYER_END_SEPARATION_M = 8.0;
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
        BRIDGE_DECK =
            Blocks.SMOOTH_STONE.defaultBlockState(),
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
        FLAT,GABLED,HIPPED,PYRAMIDAL,DOME,ONION,MANSARD,SKILLION}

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
    // DYNAMIC BRIDGE SCALING
    // ================================================================

    private int dynamicPillarSpacing(double totalLen){
        return(int)Math.max(8,Math.min(20,
            totalLen/8));}
    private int dynamicTowerHeight(double totalLen){
        return(int)Math.max(12,Math.min(30,
            (totalLen/15)+10));}
    private double dynamicArchSpan(double totalLen){
        return Math.max(10,Math.min(25,totalLen/6));}
    private int dynamicMinPillarHeight(
            int deckBase,int sy){
        return Math.max(MIN_PILLAR_HEIGHT,
            (deckBase-sy)/3);}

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

    // ── STATION/VIADUCT VERTICAL ALIGNMENT ────────────────────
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
    //     through its footprint -> snap to that track's deck;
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
                int snapped=OsmLayerRules
                    .effectiveBridgeLayer(best.layer)
                    *BRIDGE_HEIGHT;
                if(alignLogged.add(s.osmId))
                    LOGGER.info("STATION ALIGN: building {} "
                        +"(layer={}) snapped to rail viaduct {} "
                        +"(layer={}, deck offset {}) — layer "
                        +"tags are stacking hints, track wins",
                        s.osmId,s.layer,
                        best.osmId,best.layer,snapped);
                return snapped;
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

    private double getAdjustedDistFromEnd(
            double dfn,
            OsmStructureIndex.OsmStructure bridge,
            List<OsmStructureIndex.OsmStructure>
            allBridges){
        int bLayer=OsmLayerRules
            .effectiveBridgeLayer(bridge.layer);
        if(bLayer<=1)return dfn;
        for(OsmStructureIndex.OsmStructure other:
                allBridges){
            if(other.osmId==bridge.osmId)continue;
            int oLayer=OsmLayerRules
                .effectiveBridgeLayer(other.layer);
            if(oLayer>=bLayer)continue;
            OsmStructureIndex.OsmNode bStart=
                bridge.startNode();
            OsmStructureIndex.OsmNode bEnd=
                bridge.endNode();
            OsmStructureIndex.OsmNode oStart=
                other.startNode();
            OsmStructureIndex.OsmNode oEnd=
                other.endNode();
            if(bStart==null||bEnd==null
                    ||oStart==null||oEnd==null)
                continue;
            double dSS=haversineMeters(
                bStart.lat,bStart.lon,
                oStart.lat,oStart.lon);
            double dSE=haversineMeters(
                bStart.lat,bStart.lon,
                oEnd.lat,oEnd.lon);
            double dES=haversineMeters(
                bEnd.lat,bEnd.lon,
                oStart.lat,oStart.lon);
            double dEE=haversineMeters(
                bEnd.lat,bEnd.lon,
                oEnd.lat,oEnd.lon);
            double minEndDist=Math.min(
                Math.min(dSS,dSE),
                Math.min(dES,dEE));
            if(minEndDist<LAYER_END_SEPARATION_M)
                return Math.max(dfn,
                    LAYER_END_SEPARATION_M
                    -minEndDist);
        }
        return dfn;}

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
        bridges=new ArrayList<>(),
        railways=new ArrayList<>(),
        surfaceWays=new ArrayList<>(),
        stepWays=new ArrayList<>(),
        buriedRoutes=new ArrayList<>(),
        buriedBuildings=new ArrayList<>(),
        buriedFeatures=new ArrayList<>(),
        fullBuildings=new ArrayList<>(),
        buildingParts=new ArrayList<>(),
        aboveGroundBuildings=new ArrayList<>(),
        piers=new ArrayList<>();

    for(OsmStructureIndex.OsmStructure s:structures){
        if(isBuriedRoute(s)){buriedRoutes.add(s);continue;}
        if(isBuriedBarrierFeature(s)){buriedFeatures.add(s);continue;}
        switch(s.type){
            case ROAD,FOOTWAY,CYCLEWAY->{
                if(s.indoorUpperLevel)break;
                roads.add(s);
                surfaceWays.add(s);
                if(isStepsWay(s))stepWays.add(s);}
            case BRIDGE->{
                bridges.add(s);
                surfaceWays.add(s);}
            case RAILWAY->{
                if(s.indoorUpperLevel)break;
                railways.add(s);
                surfaceWays.add(s);}
            case BUILDING->{
                if(s.underground){buriedBuildings.add(s);break;}
                if(hasBasement(s))buriedBuildings.add(s);
                fullBuildings.add(s);
                aboveGroundBuildings.add(s);}
            case BUILDING_PART->{
                if(s.underground){buriedBuildings.add(s);break;}
                if(hasBasement(s))buriedBuildings.add(s);
                buildingParts.add(s);
                aboveGroundBuildings.add(s);}
            case PIER->piers.add(s);
            default->{}
        }

    }
    List<DoorPorch> doorPorches=new ArrayList<>();
    activeChunkBuildings.set(aboveGroundBuildings);
    activeChunkRailways.set(railways);
    boolean completePlacement=false;
    activeChunkDoorPorches.set(doorPorches);
    try{

    double[][] geoLat=new double[16][16];
    double[][] geoLon=new double[16][16];
    int[][] solidYs=new int[16][16];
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
            bridgeYs[lx][lz]=findWaterSurface(
                chunk,pos,cx+lx,cz+lz,
                Math.max(col.surfaceY,
                    solidYs[lx][lz]));
            validCell[lx][lz]=true;}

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
    if(config.bridges){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                for(OsmStructureIndex.OsmStructure
                        s:bridges){
                    activeStructure.set(s);
                    placeBridge(chunk,pos,
                        cx+lx,cz+lz,
                        bridgeYs[lx][lz],s,
                        geoLat[lx][lz],
                        geoLon[lx][lz],
                        roads,railways,bridges);}
                for(OsmStructureIndex.OsmStructure
                        s:piers){
                    activeStructure.set(s);
                    placePier(chunk,pos,
                        cx+lx,cz+lz,
                        solidYs[lx][lz],
                        bridgeYs[lx][lz],s,
                        geoLat[lx][lz],
                        geoLon[lx][lz]);}}}

    // Ground structures skip water columns.
    for(int lx=0;lx<16;lx++)
        for(int lz=0;lz<16;lz++)
            if(waterCell[lx][lz])
                validCell[lx][lz]=false;

    // ── BUILDINGS ─────────────────────────────────────────
    if(config.buildings){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                final int flx=lx,flz=lz;
                boolean underBridge=
                    isUnderBridgeZone(
                        geoLat[flx][flz],
                        geoLon[flx][flz],
                        bridges);
                boolean hasParts=
                    buildingParts.stream()
                    .anyMatch(p->p.containsPoint(
                            geoLat[flx][flz],
                            geoLon[flx][flz]));
                for(OsmStructureIndex.OsmStructure
                        s:fullBuildings){
                    if(underBridge
                            &&!isTransportationBuilding(s))
                        continue;
                    if(!hasParts){
                        activeStructure.set(s);
                        placeBuilding(chunk,pos,
                            cx+lx,cz+lz,
                            solidYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],roads,
                            bridges);}}}}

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
                if(!validCell[lx][lz])continue;
                boolean underBridge=
                    isUnderBridgeZone(
                        geoLat[lx][lz],
                        geoLon[lx][lz],bridges);
                final double cellLat=geoLat[lx][lz];
                final double cellLon=geoLon[lx][lz];
                boolean hasGroundPartOrHull=
                    buildingParts.stream()
                        .anyMatch(p->p.minHeightBlocks()==0
                            &&p.containsPoint(cellLat,cellLon))
                    ||fullBuildings.stream()
                        .anyMatch(fb->fb.containsPoint(cellLat,cellLon));
                for(OsmStructureIndex.OsmStructure
                        s:buildingParts){
                    if(underBridge
                            &&!isTransportationBuilding(s))
                        continue;
                    activeStructure.set(s);
                    placeBuildingPart(chunk,pos,
                        cx+lx,cz+lz,
                        solidYs[lx][lz],s,
                        cellLat,cellLon,roads,
                        bridges,
                        hasGroundPartOrHull);}}}

    // ── ROADS & SURFACE/ELEVATED STAIRS ───────────────────
    if(config.roads){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                placeRoadNearest(chunk,pos,
                    cx+lx,cz+lz,
                    solidYs[lx][lz],roads,bridges,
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
                            solidYs,st,bridges,
                            surfaceWays,
                            geoLat[lx][lz],
                            geoLon[lx][lz]);}}}}

    // Carve recessed doorway steps for steep uphill cliffside doors (e.g. Russian Hill SF)
    // AFTER roads/sidewalks run so uphill pavement never seals a door shut!
    if(!doorPorches.isEmpty()){
        carveBuriedDoorPorches(chunk,pos,cx,cz,doorPorches);}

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
                        solidYs[lx][lz],s,bridges,
                        surfaceWays,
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
                            solidYs[lx][lz],s,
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
                            solidYs[lx][lz],s,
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
                            solidYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],
                            roads,bridges,railways);}
                    default->{}}
        }

    // ── STREET FURNITURE & POINT NODES (FINAL PASS) ───────
    // Placed AFTER trees, hedges, parks, and platforms so foliage or platform slabs
    // never overwrite benches, waste baskets, bollards, signals, or buffer stops!
    if(config.streetLights){
        if(!isChunkValid(chunk))return false;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                if(!validCell[lx][lz])continue;
                for(OsmStructureIndex.OsmStructure s:
                        structures){
                    if(s.underground||s.indoorUpperLevel)continue;
                    if(s.type==OsmStructureIndex.StructureType.STREET_LAMP){
                        activeStructure.set(s);
                        placeStreetLamp(chunk,pos,
                            cx+lx,cz+lz,
                            solidYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz]);
                    }else if(s.type==OsmStructureIndex.StructureType.NODE_FEATURE){
                        activeStructure.set(s);
                        placeNodeFeature(chunk,pos,
                            cx+lx,cz+lz,
                            solidYs[lx][lz],s,
                            geoLat[lx][lz],
                            geoLon[lx][lz],
                            roads,railways);}}}}

    if(!isChunkValid(chunk))return false;
    enforceChunkInvariants(chunk, pos, cx, cz, solidYs, validCell);
    buriedRoutes.sort(Comparator.comparingLong(s->s.osmId));
    var routeBatch=new RouteBatch();
    for(var s:buriedRoutes){
        activeStructure.set(s);
        var profile=routeWork(s,structures,routeBatch);
        for(int x=0;x<16;x++)for(int z=0;z<16;z++)if(validCell[x][z])
            routeColumn(chunk,pos,s,profile,routeBatch,cx+x,cz+z,solidYs[x][z],geoLat[x][z],geoLon[x][z]);
    }
    buriedBuildings.sort(java.util.Comparator.comparingInt(s->
        s.type==OsmStructureIndex.StructureType.BUILDING_PART?1:0));
    if(config.buildings)for(var s:buriedBuildings){
        activeStructure.set(s);
        var plan=buriedPlan(s,structures);
        for(int x=0;x<16;x++)for(int z=0;z<16;z++)if(validCell[x][z])
            buriedColumn(chunk,pos,s,plan,structures,routeBatch,cx+x,cz+z,solidYs[x][z],geoLat[x][z],geoLon[x][z]);
    }
    for(var s:buriedFeatures)if(isBuriedFeatureEnabled(s)){
        activeStructure.set(s);
        for(int x=0;x<16;x++)for(int z=0;z<16;z++)if(validCell[x][z])
            buriedBarrierColumn(chunk,pos,s,solidYs[x][z],cx+x,cz+z,geoLat[x][z],geoLon[x][z]);
    }
    // Building shells are placed after routes and can accidentally put a floor or
    // wall back through a passage. Repair each route core last so later shell writes
    // cannot block or erase its tunnel floor, track, water, or mapped stair treads.
    repairBuriedRoutesInChunk(chunk,pos,cx,cz,solidYs,geoLat,geoLon,validCell,structures,routeBatch);
    finishUndergroundLighting(chunk,routeBatch);
    completePlacement=true;
    return true;
    }finally{
        commitAttributionCapture(level, chunk.getPos(), completePlacement);
        activeChunkBuildings.remove();
        activeChunkRailways.remove();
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

    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkBuildings =
            ThreadLocal.withInitial(List::of);
    private final ThreadLocal<List<OsmStructureIndex.OsmStructure>>
        activeChunkRailways =
            ThreadLocal.withInitial(List::of);
    private final ThreadLocal<List<DoorPorch>>
        activeChunkDoorPorches =
            new ThreadLocal<>();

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
                    ||isPlacedBarrierOrFoliage(above))
                    break;
                y++;}
            return y;}
        while(y>minY){
            y--;pos.set(bx,y,bz);
            state=chunk.getBlockState(pos);
            if(!state.isAir()&&!isWaterBlock(state))
                return y;}
        return surfaceY;}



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

    private static boolean usesArchedTunnel(OsmStructureIndex.OsmStructure s){
        if(s==null)return false;
        return switch(s.tunnelShape){
            case ARCHED_ROAD,UNDERWATER_TUBE,SUBWAY_TUBE,RAIL_HORSESHOE,PEDESTRIAN_SUBWAY,CANAL_TUNNEL -> true;
            default -> false;
        };
    }
    static boolean isBuriedRoute(OsmStructureIndex.OsmStructure s){
        if(!s.underground)return false;
        return switch(s.type){
            case ROAD,FOOTWAY,CYCLEWAY,RAILWAY,PLATFORM,BURIED_WATERWAY -> true;
            default -> false;
        };
    }
    static boolean isBuriedBarrierFeature(OsmStructureIndex.OsmStructure s){
        if(s==null || !s.underground)return false;
        return switch(s.type){
            case WALL,FENCE,BARRIER,HEDGE -> true;
            default -> false;
        };
    }
    private boolean isBuriedFeatureEnabled(OsmStructureIndex.OsmStructure s){
        return switch(s.type){
            case WALL,FENCE,BARRIER -> config.walls;
            case HEDGE -> config.gardens;
            default -> false;
        };
    }
    private record RouteProfile(UndergroundRoute.Kind kind,double band,double radius,
            double[] lat,double[] lon,int[] ground,OsmStructureIndex.OsmStructure host,UndergroundSteps landings){
        RouteProfile(UndergroundRoute.Kind kind,double band,double radius,double[] lat,double[] lon,
                int[] ground,OsmStructureIndex.OsmStructure host){this(kind,band,radius,lat,lon,ground,host,null);}
    }
    private final java.util.Map<OsmStructureIndex.OsmStructure,RouteProfile> routeProfiles=
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private RouteProfile routeProfile(OsmStructureIndex.OsmStructure s){
        var cached=routeProfiles.get(s);
        if(cached!=null)return cached;
        int n=s.nodes.length; double band=UndergroundRoute.band(s.rawTags);
        if(tdf==null || n<2 || band==0)return null;
        var kind=switch(s.type){
            case RAILWAY -> UndergroundRoute.Kind.RAIL;
            case PLATFORM -> UndergroundRoute.Kind.PLATFORM;
            case BURIED_WATERWAY -> UndergroundRoute.Kind.WATER;
            case ROAD -> UndergroundRoute.Kind.ROAD;
            default -> UndergroundRoute.Kind.PATH;
        };
        double radius=s.explicitWidth>0?Math.max(1,Math.min(12,s.explicitWidth/2)):kind.radius;
        double[] lat=new double[n],lon=new double[n];int[] ground=new int[n];
        for(int i=0;i<n;i++){
            lat[i]=s.nodes[i].lat;lon[i]=s.nodes[i].lon;
            double elev=tdf.getElevationInterpolated(lat[i],lon[i]);
            if(!Double.isFinite(elev))return null;
            ground[i]=TerraDensityFunctions.elevMetersToSurfaceY(elev,true);
        }
        var plan=new RouteProfile(kind,band,radius,lat,lon,ground,null);
        synchronized(routeProfiles){return routeProfiles.computeIfAbsent(s,k->plan);}
    }
    // Keep the terrain profile context-free. A live refresh may see a different
    // building list than the original chunk pass, so never cache a global choice.
    private RouteProfile contextRoute(OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> nearby){
        var route=baseContextRoute(s,nearby);
        if(route!=null && route.kind()==UndergroundRoute.Kind.PATH && !s.isArea && "steps".equals(s.rawTags.get("highway")))
            return stairContext(s,route,nearby);
        if(route==null || route.kind()!=UndergroundRoute.Kind.PATH || route.host()!=null
                || s.isArea || "steps".equals(s.subType) || !config.buildings)return route;
        UndergroundLinks.Junctions joins=null;
        for(var peer:nearby){
            if(peer==s || !peer.underground || peer.isArea || "steps".equals(peer.subType)
                    || (peer.type!=OsmStructureIndex.StructureType.FOOTWAY && peer.type!=OsmStructureIndex.StructureType.CYCLEWAY)
                    || peer.maxLat<s.minLat || peer.minLat>s.maxLat || peer.maxLon<s.minLon || peer.minLon>s.maxLon)continue;
            for(int i=0;i<s.nodes.length;i++){
                var node=s.nodes[i];if(node.nodeId<=0)continue;
                for(var other:peer.nodes)if(other.nodeId==node.nodeId){
                    // Only a directly connected room floor can anchor a junction. No recursive propagation.
                    var q=baseContextRoute(peer,nearby);
                    if(q==null || q.host()==null || q.band()!=route.band())break;
                    var room=buriedPlans.get(q.host());
                    if(room==null || !UndergroundPlan.sharesFloor(room.bands(),new double[]{route.band()}))break;
                    if(joins==null)joins=new UndergroundLinks.Junctions(route.ground());
                    joins.anchor(i,room.ground());break;
                }
            }
        }
        if(joins==null)return route;
        var adjusted=joins.resolve(route.ground(),route.lat(),route.lon());
        return new RouteProfile(route.kind(),route.band(),route.radius(),route.lat(),route.lon(),adjusted,null);
    }
    private RouteProfile stairContext(OsmStructureIndex.OsmStructure s,RouteProfile route,
            List<OsmStructureIndex.OsmStructure> nearby){
        int last=s.nodes.length-1;
        long firstId=s.nodes[0].nodeId,lastId=s.nodes[last].nodeId;
        var a=new UndergroundSteps.Landing();var b=new UndergroundSteps.Landing();
        for(var peer:nearby){
            if(peer==s || !peer.underground || peer.isArea || peer.rawTags==null
                    || "steps".equals(peer.rawTags.get("highway"))
                    || (peer.type!=OsmStructureIndex.StructureType.FOOTWAY && peer.type!=OsmStructureIndex.StructureType.CYCLEWAY))continue;
            double mapped=UndergroundRoute.mappedBand(peer.rawTags);
            if(mapped==0)continue;
            for(int i=0;i<peer.nodes.length;i++){
                long id=peer.nodes[i].nodeId;
                if(id<=0 || (id!=firstId && id!=lastId))continue;
                var q=contextRoute(peer,nearby); // only non-stair paths; never follow a second flight
                if(q!=null && q.band()==mapped)(id==firstId?a:b).add(mapped,q.ground()[i]);
            }
        }
        var stairs=UndergroundSteps.connected(s.rawTags,a,b);
        if(stairs==null)return route;
        int[] ground=route.ground().clone();
        if(a.band>0)ground[0]=a.ground;
        if(b.band>0)ground[last]=b.ground;
        double length=0;
        for(int i=1;i<=last;i++)length+=UndergroundLinks.metres(route.lat()[i-1],route.lon()[i-1],route.lat()[i],route.lon()[i]);
        if(stairs.plan(ground[0],ground[last],length)==null)return route;
        return new RouteProfile(route.kind(),stairs.startBand(),route.radius(),route.lat(),route.lon(),ground,route.host(),stairs);
    }
    private RouteProfile baseContextRoute(OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> nearby){
        var route=routeProfile(s);
        if(route==null)return null;
        var stairs=UndergroundSteps.parse(s.rawTags);
        double mapped=stairs==null?UndergroundRoute.mappedBand(s.rawTags):stairs.startBand();
        if(mapped==0)return route;
        OsmStructureIndex.OsmStructure best=null;
        double smallest=Double.POSITIVE_INFINITY;
        for(var b:nearby){
            if((b.type!=OsmStructureIndex.StructureType.BUILDING
                    && b.type!=OsmStructureIndex.StructureType.BUILDING_PART)
                    || !b.isArea || b.nodes.length<3 || b.minLat>s.minLat || b.maxLat<s.maxLat
                    || b.minLon>s.minLon || b.maxLon<s.maxLon)continue;
            double size=(b.maxLat-b.minLat)*(b.maxLon-b.minLon);
            if(size>smallest || (size==smallest && best!=null && b.osmId>=best.osmId))continue;
            if(UndergroundRoute.associated(route.kind(),s.rawTags,b.subType,
                    route.lat(),route.lon(),footprint(b))){best=b;smallest=size;}
        }
        boolean connected=false;
        if(best==null && route.kind()==UndergroundRoute.Kind.PATH && route.band()!=mapped
                && !s.isArea && !"steps".equals(s.subType) && !"no".equals(s.rawTags.get("indoor"))){
            var evidence=new UndergroundLinks.FloorEvidence(mapped);
            for(var other:nearby){
                if(other==s || !other.underground || other.isArea || other.maxLat<s.minLat || other.minLat>s.maxLat
                        || other.maxLon<s.minLon || other.minLon>s.maxLon
                        || (other.type!=OsmStructureIndex.StructureType.FOOTWAY
                            && other.type!=OsmStructureIndex.StructureType.CYCLEWAY))continue;
                for(var n:s.nodes)if(n.nodeId>0)for(int i=0;i<other.nodes.length;i++){
                    if(other.nodes[i].nodeId==n.nodeId)evidence.observe(n.nodeId,other.nodes[i].nodeId,
                            other.rawTags,i==0,i==other.nodes.length-1);
                }
            }
            connected=evidence.supports();
        }
        if(Boolean.getBoolean("terra.traceUnderground") && route.band()!=mapped)
            LOGGER.info("[UndergroundContext] osm={} context={} host={} layerBand={} levelBand={} selected={}",
                s.osmId,nearby.size(),best==null?0L:best.osmId,route.band(),mapped,
                best==null && !connected?route.band():mapped);
        if(best==null && !connected)return route;
        int[] grade=route.ground();
        if(best!=null && (best.underground || hasBasement(best))){
            var plan=buriedPlan(best,nearby);
            if(plan!=null){grade=new int[route.lat().length];java.util.Arrays.fill(grade,plan.ground());}
        }
        return new RouteProfile(route.kind(),mapped,
                route.radius(),route.lat(),route.lon(),grade,best);
    }
    private record RouteLink(OsmStructureIndex.OsmStructure feature,RouteProfile profile,
            long node,double lat,double lon,java.awt.geom.Area inside){}
    private record RouteWork(RouteProfile profile,java.util.List<RouteLink> links,UndergroundGrade grade,UndergroundSteps.Flight flight,UndergroundCrossing crossing){}
    private UndergroundGrade roadGrade(OsmStructureIndex.OsmStructure s,RouteProfile p,RouteBatch batch){
        if(p.kind()!=UndergroundRoute.Kind.ROAD || s.isArea || !config.waterBodies)return null;
        if(!batch.grades.containsKey(s))batch.grades.put(s,
            UndergroundGrade.sample(p.lat(),p.lon(),p.ground(),p.radius(),tdf::undergroundBedY));
        return batch.grades.get(s);
    }
    private UndergroundSteps.Flight stepFlight(OsmStructureIndex.OsmStructure s,RouteProfile p){
        var stairs=p.landings()!=null?p.landings():p.kind()==UndergroundRoute.Kind.PATH && !s.isArea?UndergroundSteps.parse(s.rawTags):null;
        UndergroundSteps.Flight flight=null;
        if(stairs!=null){
            double length=0;
            for(int i=1;i<p.lat().length;i++)length+=UndergroundLinks.metres(
                    p.lat()[i-1],p.lon()[i-1],p.lat()[i],p.lon()[i]);
            flight=stairs.plan(p.ground()[0],p.ground()[p.ground().length-1],length);
            if(flight==null && Boolean.getBoolean("terra.traceUnderground"))
                LOGGER.info("[UndergroundSteps] unsuitable flight osm={} length={}",s.osmId,length);
        }
        return flight;
    }
    private static double landingBand(OsmStructureIndex.OsmStructure s,RouteProfile profile,long node){
        var steps=profile.landings()!=null?profile.landings():UndergroundSteps.parse(s.rawTags);
        if(steps==null)return profile.band();
        if(s.nodes[0].nodeId==node)return steps.startBand();
        if(s.nodes[s.nodes.length-1].nodeId==node)return steps.endBand();
        return 0;
    }
    private RouteWork routeWork(OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> nearby,RouteBatch batch){
        var cached=batch.work.get(s);
        if(cached!=null)return cached;
        var p=batch.profiles.computeIfAbsent(s,k->contextRoute(k,nearby));
        if(p==null)return null;
        var links=new ArrayList<RouteLink>();
        boolean path=p.kind()==UndergroundRoute.Kind.PATH;
        boolean road=p.kind()==UndergroundRoute.Kind.ROAD;
        boolean rail=p.kind()==UndergroundRoute.Kind.RAIL;
        // Context only: never enqueue extra structures or fetch missing tiles here.
        var candidates=nearby;
        if(rail && index!=null && UndergroundRoute.mappedBand(s.rawTags)>0
                && s.maxLat-s.minLat<.04 && s.maxLon-s.minLon<.08){
            var expanded=new ArrayList<>(nearby);
            var seen=new java.util.HashSet<Long>();
            for(var local:nearby)if(local.type==OsmStructureIndex.StructureType.PLATFORM)seen.add(local.osmId);
            for(var candidate:index.getStructuresForChunk(s.minLat-.0003,s.maxLat+.0003,
                    s.minLon-.001,s.maxLon+.001,config)){
                if(candidate.type==OsmStructureIndex.StructureType.PLATFORM && isBuriedRoute(candidate)
                        && UndergroundLinks.sameLine(s.rawTags,candidate.rawTags) && seen.add(candidate.osmId))
                    expanded.add(candidate);
            }
            candidates=expanded;
        }
        if(path || road || rail)for(var other:candidates){
            if(other==s || other.maxLat<s.minLat-.003 || other.minLat>s.maxLat+.003
                    || other.maxLon<s.minLon-.006 || other.minLon>s.maxLon+.006)continue;
            if(rail && other.type==OsmStructureIndex.StructureType.PLATFORM && isBuriedRoute(other)
                    && UndergroundLinks.sameLine(s.rawTags,other.rawTags)){
                var q=batch.profiles.computeIfAbsent(other,k->contextRoute(k,nearby));
                if(q!=null && q.band()==UndergroundRoute.mappedBand(s.rawTags)
                        && UndergroundLinks.adjacent(p.lat(),p.lon(),p.ground(),q.lat(),q.lon(),q.ground()))
                    links.add(new RouteLink(other,q,0,0,0,null));
            } else if(path && other.type==OsmStructureIndex.StructureType.BUILDING
                    && other.underground && "train_station".equals(other.subType)
                    && UndergroundRoute.mappedBand(s.rawTags)>0 && !s.isArea){
                var poly=footprint(other);
                // Only an endpoint inside the station qualifies, not a through crossing.
                var first=s.nodes[0];var last=s.nodes[s.nodes.length-1];
                if(poly.contains(first.lon,first.lat)!=poly.contains(last.lon,last.lat)
                        && buriedPlan(other,nearby)!=null)
                    links.add(new RouteLink(other,null,0,0,0,poly));
            } else if(!rail && isBuriedRoute(other) && !other.isArea && !s.isArea
                    && (road ? other.type==OsmStructureIndex.StructureType.ROAD :
                        other.type==OsmStructureIndex.StructureType.FOOTWAY || other.type==OsmStructureIndex.StructureType.CYCLEWAY)){
                var q=batch.profiles.computeIfAbsent(other,k->contextRoute(k,nearby));
                if(q==null)continue;
                for(var n:s.nodes)if(n.nodeId>0)for(var m:other.nodes)if(m.nodeId==n.nodeId){
                    double band=landingBand(s,p,n.nodeId);
                    if(band>0 && band==landingBand(other,q,n.nodeId))
                        links.add(new RouteLink(other,q,n.nodeId,n.lat,n.lon,null));
                    break;
                }
            }
        }
        if(rail && Boolean.getBoolean("terra.traceUnderground"))
            LOGGER.info("[UndergroundRail] way={} local={} expanded={} platforms={}",s.osmId,nearby.size(),candidates.size(),links.stream().map(l->l.feature().osmId).toList());
        links.sort(Comparator.comparingLong(l->l.feature().osmId));
        // Re-evaluate water availability per placement batch rather than freezing a
        // dry result in the long-lived elevation cache before the river tile arrives.
        var grade=roadGrade(s,p,batch);
        var flight=railSafeFlight(s,p,nearby,batch);
        var clearance=path && links.isEmpty() && flight==null?crossing(s,p,nearby,batch):null;
        var work=new RouteWork(p,links,grade,flight,clearance);batch.work.put(s,work);return work;
    }
    private record LampSite(OsmStructureIndex.OsmStructure owner,BlockState ceiling,
                            int height,boolean fixture){}
    private static void lampSite(RouteBatch batch,OsmStructureIndex.OsmStructure s,
            int x,int roof,int z,int height,BlockState ceiling,boolean fixture){
        batch.sites.put(new BlockPos(x,roof,z),new LampSite(s,ceiling,height,fixture));
    }
    // Finalize only surviving interior ceilings. Flood along connected ceiling cells;
    // never query or load adjacent chunks in the world generation thread.
    void finishUndergroundLighting(ChunkAccess chunk,RouteBatch batch){
        var sites=batch.sites;
        if(sites.isEmpty())return;
        sites.entrySet().removeIf(e->!chunk.getBlockState(e.getKey()).equals(e.getValue().ceiling())
                || !chunk.getBlockState(e.getKey().below()).isAir());
        var distances=new java.util.HashMap<BlockPos,Integer>();
        var queue=new java.util.ArrayDeque<BlockPos>();
        var previous=activeStructure.get();
        try{
            for(var e:sites.entrySet())if(e.getValue().fixture()){
                activeStructure.set(e.getValue().owner());
                setOwned(chunk,e.getKey(),Blocks.SEA_LANTERN.defaultBlockState(),false);
                distances.put(e.getKey(),0);queue.add(e.getKey());
            }
            spreadLights(sites,distances,queue);
            for(var e:sites.entrySet()){
                var roof=e.getKey();var site=e.getValue();
                if(!UndergroundLighting.needsFill(distances.getOrDefault(roof,99),site.height()))continue;
                var fill=roof.below();
                if(!chunk.getBlockState(fill).is(Blocks.AIR) || chunk.getBlockEntity(fill)!=null)continue;
                activeStructure.set(site.owner());
                setOwned(chunk,fill,Blocks.LIGHT.defaultBlockState().setValue(
                    net.minecraft.world.level.block.LightBlock.LEVEL,12),false);
                distances.put(roof,2);queue.add(roof);spreadLights(sites,distances,queue);
            }
        }finally{activeStructure.set(previous);sites.clear();}
    }
    private static void spreadLights(java.util.Map<BlockPos,LampSite> sites,
            java.util.Map<BlockPos,Integer> distances,java.util.ArrayDeque<BlockPos> queue){
        while(!queue.isEmpty()){
            var p=queue.remove();int next=distances.get(p)+1;
            if(next>10)continue;
            for(var q:new BlockPos[]{p.north(),p.south(),p.west(),p.east()}){
                if(sites.containsKey(q) && next<distances.getOrDefault(q,99)){
                    distances.put(q,next);queue.add(q);
                }
            }
        }
    }
    private int linkedFloor(OsmStructureIndex.OsmStructure s,RouteWork work,UndergroundRoute.Hit hit,double lat,double lon){
        var p=work.profile();
        int reference=work.grade()==null?hit.ground():work.grade().reference(hit.along());
        int original=UndergroundPlan.floor(reference,p.band()),floor=original;
        double closest=Double.POSITIVE_INFINITY;
        for(var link:work.links()){
            if(link.node()!=0)continue;
            var q=link.profile();
            if(q!=null){
                var platform=UndergroundRoute.nearest(q.lat(),q.lon(),q.ground(),lat,lon);
                if(platform.distance()>=closest || platform.distance()>200)continue;
                int target=UndergroundPlan.floor(platform.ground(),q.band());
                floor=UndergroundLinks.transition(original,target,platform.distance(),10,16);
                closest=platform.distance();
            }else{
                double distance=link.inside().contains(lon,lat)?0:edgeDistMeters(lat,lon,link.feature());
                if(distance>=closest)continue;
                var station=buriedPlans.get(link.feature());
                if(station==null)continue;
                int target=UndergroundPlan.floor(station.ground(),UndergroundRoute.mappedBand(s.rawTags));
                floor=UndergroundLinks.transition(original,target,distance,0,3);
                closest=distance;
            }
        }
        return floor;
    }
    private UndergroundCrossing crossing(OsmStructureIndex.OsmStructure s,RouteProfile p,
            List<OsmStructureIndex.OsmStructure> nearby,RouteBatch batch){
        if(p.host()!=null || s.isArea || s.nodes.length!=2 || "steps".equals(s.subType)
                || "yes".equals(s.rawTags.get("indoor")) || p.ground()[0]!=p.ground()[1])return null;
        double length=UndergroundLinks.metres(p.lat()[0],p.lon()[0],p.lat()[1],p.lon()[1]);
        if(!(length>=6 && length<=512))return null;
        UndergroundCrossing plan=null;
        int base=UndergroundPlan.floor(p.ground()[0],p.band());
        for(var rail:nearby){
            if(rail.type!=OsmStructureIndex.StructureType.RAILWAY || !isBuriedRoute(rail) || rail.isArea
                    || rail.maxLat<s.minLat-.0004 || rail.minLat>s.maxLat+.0004
                    || rail.maxLon<s.minLon-.004 || rail.minLon>s.maxLon+.004)continue;
            for(var a:s.nodes)for(var b:rail.nodes)if(a.nodeId>0 && a.nodeId==b.nodeId)return null;
            var rw=routeWork(rail,nearby,batch); // rail work never schedules path crossings
            if(rw==null)continue;
            var r=rw.profile();
            if(plan==null)plan=new UndergroundCrossing(length);
            for(int i=0;i<plan.size();i++){
                double t=plan.fraction(i),lat=p.lat()[0]+t*(p.lat()[1]-p.lat()[0]),lon=p.lon()[0]+t*(p.lon()[1]-p.lon()[0]);
                var h=UndergroundRoute.nearest(r.lat(),r.lon(),r.ground(),lat,lon);
                if(h.distance()<=p.radius()+r.radius()+3)plan.reserve(i,base,linkedFloor(rail,rw,h,lat,lon));
            }
        }
        if(plan!=null && !plan.finish()){
            if(Boolean.getBoolean("terra.traceUnderground"))LOGGER.info("[UndergroundCrossing] unresolved path={}",s.osmId);
            return null;
        }
        if(plan!=null && !plan.validate(p.lat()[0],p.lon()[0],p.lat()[1],p.lon()[1],p.radius()+1,base,
                (lat,lon,floor)->clearOverpass(s,nearby,batch,lat,lon,floor,4))){
            if(Boolean.getBoolean("terra.traceUnderground"))LOGGER.info("[UndergroundCrossing] blocked overpass path={}",s.osmId);
            return null;
        }
        return plan;
    }
    private UndergroundSteps.Flight railSafeFlight(OsmStructureIndex.OsmStructure s,RouteProfile p,
            List<OsmStructureIndex.OsmStructure> nearby,RouteBatch batch){
        var original=stepFlight(s,p);
        if(original==null || s.nodes.length!=2 || original.length()>128)return original;
        int n=(int)Math.ceil(original.length()*2);
        int[] minimum=new int[n+1];java.util.Arrays.fill(minimum,Integer.MIN_VALUE);
        boolean conflict=false;
        for(var rail:nearby){
            if(rail.type!=OsmStructureIndex.StructureType.RAILWAY || !isBuriedRoute(rail) || rail.isArea
                    || rail.maxLat<s.minLat-.0004 || rail.minLat>s.maxLat+.0004
                    || rail.maxLon<s.minLon-.004 || rail.minLon>s.maxLon+.004)continue;
            var work=routeWork(rail,nearby,batch);
            if(work==null)continue;
            var q=work.profile();
            for(int i=0;i<=n;i++){
                double t=(double)i/n,lat=p.lat()[0]+t*(p.lat()[1]-p.lat()[0]),lon=p.lon()[0]+t*(p.lon()[1]-p.lon()[0]);
                var hit=UndergroundRoute.nearest(q.lat(),q.lon(),q.ground(),lat,lon);
                if(hit.distance()>p.radius()+q.radius()+3)continue;
                int y=linkedFloor(rail,work,hit,lat,lon),f=original.floor(t*original.length());
                if(f+5<y)continue;
                minimum[i]=Math.max(minimum[i],y+7);
                if(f<minimum[i])conflict=true;
            }
        }
        if(!conflict)return original;
        double scale=111320*Math.cos(Math.toRadians(p.lat()[0]));
        double east=(p.lon()[1]-p.lon()[0])*scale/original.length();
        double north=(p.lat()[1]-p.lat()[0])*111320/original.length();
        int w=(int)Math.ceil(p.radius()+1);
        candidates: for(double shift=.5;shift<=original.length() && scale>1;shift+=.5){
            var candidate=original.raised(shift);
            if(candidate==null)break;
            for(int i=0;i<=n;i++)if(candidate.floor(original.length()*i/n)<minimum[i])continue candidates;
            for(int i=0;i<=n;i++){
                double t=(double)i/n,along=t*original.length();
                int floor=candidate.floor(along);
                if(floor==original.floor(along) && minimum[i]==Integer.MIN_VALUE)continue;
                for(int j=-w;j<=w;j++){
                    double lateral=j*(p.radius()+1)/w;
                    double lat=p.lat()[0]+t*(p.lat()[1]-p.lat()[0])+east*lateral/111320;
                    double lon=p.lon()[0]+t*(p.lon()[1]-p.lon()[0])-north*lateral/scale;
                    if(!clearOverpass(s,nearby,batch,lat,lon,floor,5))continue candidates;
                }
            }
            return candidate;
        }
        if(Boolean.getBoolean("terra.traceUnderground"))LOGGER.info("[UndergroundSteps] unresolved rail crossing osm={}",s.osmId);
        return original;
    }
    private boolean clearOverpass(OsmStructureIndex.OsmStructure s,List<OsmStructureIndex.OsmStructure> nearby,
            RouteBatch batch,double lat,double lon,int floor,int own){
        double elevation=tdf.getElevationInterpolated(lat,lon);
        if(!Double.isFinite(elevation))return false;
        int ground=TerraDensityFunctions.elevMetersToSurfaceY(elevation,true);
        if(floor+own>=ground)return false;
        double dx=15/(111320*Math.max(.001,Math.cos(Math.toRadians(lat))));
        for(var other:nearby){
            if(other==s || lat<other.minLat-.00015 || lat>other.maxLat+.00015
                    || lon<other.minLon-dx || lon>other.maxLon+dx)continue;
            if(other.type==OsmStructureIndex.StructureType.BUILDING || other.type==OsmStructureIndex.StructureType.BUILDING_PART){
                if(!config.buildings || (!other.underground && !hasBasement(other)) || !other.containsPoint(lat,lon))continue;
                var room=buriedPlan(other,nearby);
                if(room==null)return false;
                for(double band:room.bands())if(!UndergroundCrossing.separate(floor,own,
                        UndergroundPlan.floor(room.ground(),band),FLOOR_HEIGHT))return false;
                continue;
            }
            if(!isBuriedRoute(other))continue;
            var q=batch.profiles.computeIfAbsent(other,k->contextRoute(k,nearby));
            if(q==null)return false;
            var hit=UndergroundRoute.nearest(q.lat(),q.lon(),q.ground(),lat,lon);
            if(other.isArea?!other.containsPoint(lat,lon):hit.distance()>q.radius()+1.5)continue;
            // Two moving paths cannot validate each other recursively. Defer ambiguous spans.
            if(q.kind()==UndergroundRoute.Kind.PATH){
                var flight=stepFlight(other,q);
                if(flight==null || !UndergroundCrossing.separate(floor,own,flight.floor(hit.along()),5))return false;
                continue;
            }
            var work=routeWork(other,nearby,batch);
            if(work==null)return false;
            int y=linkedFloor(other,work,hit,lat,lon);
            if(q.kind()==UndergroundRoute.Kind.ROAD && !other.isArea)
                y=UndergroundGrade.cover(y,ground,q.kind().height,q.band());
            if(!UndergroundCrossing.separate(floor,own,y,q.kind().height))return false;
        }
        return true;
    }
    private static OsmStructureIndex.TunnelShape routeTunnelShape(
            OsmStructureIndex.OsmStructure s,UndergroundRoute.Kind kind){
        if(s.tunnelShape!=null && s.tunnelShape!=OsmStructureIndex.TunnelShape.NONE)
            return s.tunnelShape;
        return switch(kind){
            case PATH,PLATFORM -> OsmStructureIndex.TunnelShape.PEDESTRIAN_SUBWAY;
            case RAIL -> OsmStructureIndex.TunnelShape.RAIL_HORSESHOE;
            case WATER -> OsmStructureIndex.TunnelShape.CANAL_TUNNEL;
            case ROAD -> OsmStructureIndex.TunnelShape.BOX_UNDERPASS;
        };
    }
    private static BlockState routeLiner(OsmStructureIndex.TunnelShape shape,int axial){
        return switch(shape){
            case PEDESTRIAN_SUBWAY,SUBWAY_STAIRS -> SMOOTH_QUARTZ;
            case SUBWAY_TUBE -> Math.floorMod(axial,4)==0?STONE_BRICK:POLISHED_ANDESITE;
            case RAIL_HORSESHOE -> Math.floorMod(axial,6)==0?BRICK:STONE_BRICK;
            case CANAL_TUNNEL -> Math.floorMod(axial,6)==0?BRICK:STONE_BRICK;
            case UNDERWATER_TUBE -> Blocks.DEEPSLATE_BRICKS.defaultBlockState();
            case BOX_UNDERPASS -> Math.floorMod(axial,6)==0?POLISHED_ANDESITE:GRAY_CONCRETE;
            case ARCHED_ROAD -> Math.floorMod(axial,8)==0?POLISHED_ANDESITE:STONE_BRICK;
            case AVALANCHE_GALLERY -> SMOOTH_STONE;
            case BUILDING_PASSAGE -> SMOOTH_QUARTZ;
            default -> STONE_BRICK;
        };
    }
    private static BlockState routeCrown(OsmStructureIndex.TunnelShape shape,int axial){
        return switch(shape){
            case PEDESTRIAN_SUBWAY,SUBWAY_STAIRS -> WHITE_CONCRETE;
            case SUBWAY_TUBE -> Math.floorMod(axial,4)==0?STONE_BRICK:SMOOTH_STONE;
            case RAIL_HORSESHOE -> Math.floorMod(axial,6)==0?BRICK:STONE_BRICK;
            case CANAL_TUNNEL -> Math.floorMod(axial,6)==0?BRICK:STONE_BRICK;
            case UNDERWATER_TUBE -> Blocks.DEEPSLATE_BRICKS.defaultBlockState();
            case BOX_UNDERPASS -> GRAY_CONCRETE;
            case ARCHED_ROAD -> Math.floorMod(axial,8)==0?POLISHED_ANDESITE:SMOOTH_STONE;
            case AVALANCHE_GALLERY -> SMOOTH_STONE;
            case BUILDING_PASSAGE -> SMOOTH_QUARTZ;
            default -> STONE_BRICK;
        };
    }
    private static BlockState routeFloor(OsmStructureIndex.OsmStructure s,
            UndergroundRoute.Kind kind,double along){
        return switch(kind){
            case ROAD -> roadSurf(s.subType,s.surface);
            case PATH -> s.rawTags!=null && "cycleway".equals(s.rawTags.get("highway"))?RED_CONCRETE
                    :(Math.floorMod((int)Math.round(along),2)==0?POLISHED_DIORITE:STONE_BRICK);
            case RAIL -> ROAD_GRAVEL;
            case PLATFORM -> STONE_BRICK;
            case WATER -> STONE_BRICK;
        };
    }
    private TunnelGeometry.ColumnWriter tunnelWriter(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            RouteBatch batch,int x,int z){
        return new TunnelGeometry.ColumnWriter(){
            private BlockPos key(int y){return new BlockPos(x,y,z);}
            @Override public void set(int y,BlockState state){
                if(y<minY()||y>=maxY())return;
                pos.set(x,y,z);setOwned(chunk,pos,state,false);
            }
            @Override public BlockState get(int y){
                if(y<minY()||y>=maxY())return AIR;
                pos.set(x,y,z);return chunk.getBlockState(pos);
            }
            @Override public int minY(){return chunk.getMinBuildHeight();}
            @Override public int maxY(){return chunk.getMaxBuildHeight();}
            @Override public void markOpenBore(int y){batch.carvedBores.add(key(y));}
            @Override public boolean isCarvedBore(int y){return batch.carvedBores.contains(key(y));}
        };
    }
    private static double signedRouteDistance(RouteProfile p,UndergroundRoute.Hit hit,double lat,double lon){
        int i=hit.segment();
        double scale=111320*Math.cos(Math.toRadians(lat));
        double dx=(p.lon()[i]-p.lon()[i-1])*scale;
        double dz=(p.lat()[i]-p.lat()[i-1])*111320;
        double px=(lon-p.lon()[i-1])*scale;
        double pz=(lat-p.lat()[i-1])*111320;
        double len=Math.hypot(dx,dz);
        return len>0?(dx*pz-dz*px)/len:0;
    }
    private void routeColumn(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            OsmStructureIndex.OsmStructure s,RouteWork work,RouteBatch batch,int x,int z,int surface,double lat,double lon){
        if(work==null)return;
        var p=work.profile();
        var hit=UndergroundRoute.nearest(p.lat(),p.lon(),p.ground(),lat,lon);
        boolean area=s.isArea && s.nodes.length>=3;
        var flight=work.flight();
        boolean stepWay="steps".equals(s.subType)
                ||(s.rawTags!=null && "steps".equals(s.rawTags.get("highway")));
        var tunnelShape=routeTunnelShape(s,p.kind());
        pos.set(x,Math.min(chunk.getMaxBuildHeight()-1,surface+1),z);
        boolean waterAbove=isWaterBlock(chunk.getBlockState(pos));
        if(waterAbove && tunnelShape!=OsmStructureIndex.TunnelShape.CANAL_TUNNEL)
            tunnelShape=OsmStructureIndex.TunnelShape.UNDERWATER_TUBE;
        boolean detailed=!area && flight==null && !stepWay;
        double outerRadius=p.radius()+(detailed?TunnelGeometry.wallCollarWidthFor(tunnelShape)+0.15:1.0);
        if(area?!s.containsPoint(lat,lon):hit.distance()>outerRadius)return;
        boolean wall=area?edgeDistMeters(lat,lon,s)<UndergroundClearance.AREA_WALL_METRES:hit.distance()>p.radius();
        int floor=linkedFloor(s,work,hit,lat,lon);
        if(work.crossing()!=null){
            int raised=floor+work.crossing().offset(hit.along());
            if(raised+p.kind().height<Math.min(surface,chunk.getMaxBuildHeight()))floor=raised;
        }
        // The saved bed can be deeper than the profile. Lower the bore instead
        // of silently dropping underwater columns when a cache sample is absent.
        if(p.kind()==UndergroundRoute.Kind.ROAD && !area)
            floor=UndergroundGrade.cover(floor,surface,p.kind().height,p.band());
        int height=flight==null?(detailed?TunnelGeometry.boreHeightFor(tunnelShape):p.kind().height):5;
        if(flight!=null)floor=flight.floor(hit.along());
        int roof=floor+height-(detailed?0:UndergroundClearance.archRoofDrop(
                hit.distance(),p.radius(),height,usesArchedTunnel(s)&&!area));
        boolean stepFlight=flight!=null&&isStepsWay(s);
        if(stepFlight)roof=Math.max(roof,floor+4); // two clear blocks above the stair tread
        boolean portalOpen=UndergroundClearance.opensSurfacePortal(
                flight!=null&&flight.hasSurfaceEndpoint(),roof,surface);
        int axial=(int)Math.round(hit.along());
        BlockState liner=routeLiner(tunnelShape,axial);
        BlockState crown=routeCrown(tunnelShape,axial);
        if(wall)for(var link:work.links()){
            if(link.node()==0)continue;
            var q=link.profile();
            double d=UndergroundLinks.metres(lat,lon,link.lat(),link.lon());
            double reach=p.radius()+q.radius()+2;
            if(d>reach)continue;
            var peer=UndergroundRoute.nearest(q.lat(),q.lon(),q.ground(),lat,lon);
            int peerFloor=UndergroundPlan.floor(peer.ground(),q.band());
            if(q.kind()==UndergroundRoute.Kind.ROAD && !link.feature().isArea){
                var grade=roadGrade(link.feature(),q,batch);
                if(grade!=null)peerFloor=UndergroundPlan.floor(grade.reference(peer.along()),q.band());
                peerFloor=UndergroundGrade.cover(peerFloor,surface,q.kind().height,q.band());
            }
            var peerFlight=stepFlight(link.feature(),q); // both landings remain fixed
            if(peerFlight!=null)peerFloor=peerFlight.floor(peer.along());
            if(UndergroundLinks.opens(link.node(),d,reach,floor,peerFloor,peer.distance(),q.radius())
                    && peerFloor+(peerFlight==null?q.kind().height:5)<surface)return;
        }
        if(floor<=chunk.getMinBuildHeight() || (!portalOpen && roof>=surface)
                || roof>=chunk.getMaxBuildHeight()
                || !(stepFlight?UndergroundClearance.hasWalkableHeadroom(floor+1,roof)
                    :UndergroundClearance.hasWalkableHeadroom(floor,roof)))return;
        // An associated route sharing a room gets floor detail, never an inner tunnel.
        // Both placement passes process the shell after routes. Preserve the room's walls.
        var host=p.host();
        if(flight==null && config.buildings && host!=null && host.containsPoint(lat,lon)){
            var room=buriedPlans.get(host);
            if(room!=null && UndergroundRoute.sharedInterior(p.kind(),p.band(),room.bands(),floor,room.ground())){
                if(!wall){
                    boolean track=p.kind()==UndergroundRoute.Kind.RAIL && hit.distance()<=0.65;
                    BlockState rail=track?RAIL.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,
                        hit.eastWest()?net.minecraft.world.level.block.state.properties.RailShape.EAST_WEST:
                        net.minecraft.world.level.block.state.properties.RailShape.NORTH_SOUTH):null;
                    BlockState deck=switch(p.kind()){
                        case RAIL -> ROAD_GRAVEL;
                        case PLATFORM -> STONE_BRICK;
                        default -> roadSurf(s.subType,s.surface);
                    };
                    int priority=track?4:p.kind()==UndergroundRoute.Kind.PLATFORM?3:
                            p.kind()==UndergroundRoute.Kind.RAIL?2:1;
                    batch.indoor.merge(new UndergroundRooms.Detail(room.family(),p.band(),x,floor,z),new IndoorFloor(s,deck,rail,priority),
                        (a,b)->a.rank()>b.rank() || (a.rank()==b.rank() && a.owner().osmId<b.owner().osmId)?a:b);
                }
                return;
            }
        }
        if(detailed){
            BlockState detailedFloor=routeFloor(s,p.kind(),hit.along());
            boolean markings=p.kind()==UndergroundRoute.Kind.ROAD && config.buildingDetail>=2
                    && isMain(s.subType) && markingsExistNow();
            TunnelGeometry.placeBuriedOrPortalColumn(tunnelWriter(chunk,pos,batch,x,z),
                tunnelShape,p.kind()==UndergroundRoute.Kind.RAIL,
                s.type==OsmStructureIndex.StructureType.CYCLEWAY,
                hit.distance(),signedRouteDistance(p,hit,lat,lon),p.radius(),axial,
                surface,roof,waterAbove,false,detailedFloor,markings);
            if(p.kind()==UndergroundRoute.Kind.RAIL && hit.distance()<=0.8){
                pos.set(x,floor+2,z);
                if(chunk.getBlockState(pos).is(Blocks.RAIL))
                    setOwned(chunk,pos,RAIL.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,
                        hit.eastWest()?net.minecraft.world.level.block.state.properties.RailShape.EAST_WEST:
                        net.minecraft.world.level.block.state.properties.RailShape.NORTH_SOUTH),false);
            }
            return;
        }
        if(!wall && !portalOpen)lampSite(batch,s,x,roof,z,height,crown,
            area?UndergroundLighting.room(x,z,true):UndergroundLighting.fixture(p.kind(),
                "steps".equals(s.subType),hit.along(),hit.distance(),p.radius()));
        BlockState base=routeFloor(s,p.kind(),hit.along());
        BlockState tread=null;
        if(flight!=null && !wall){
            int i=hit.segment();
            Direction facing=worldDirectionFromGeo(p.lat()[i-1],p.lon()[i-1],p.lat()[i],p.lon()[i]);
            if(!flight.up())facing=facing.getOpposite();
            // Use the projected neighbouring cell rather than treating north as -latitude.
            double[] next=tdf.toGeo(x+facing.getStepX(),z+facing.getStepZ());
            if(next!=null && Double.isFinite(next[0]) && Double.isFinite(next[1])){
                var forward=UndergroundRoute.nearest(p.lat(),p.lon(),p.ground(),next[1],next[0]);
                if(flight.floor(forward.along())==floor+1)
                    tread=stepStairState(s.escalator?POLISHED_ANDESITE:STONE_BRICK,facing);
            }
        }else if(stepWay && !wall && UndergroundSteps.needsStaticTreads(
                s.rawTags,flight!=null || work.profile().landings()!=null)){
            // A single-level underground highway=steps way is still a stairway even
            // though its tags do not define an endpoint height difference. Render stair
            // treads at the mapped floor; incline controls which direction faces uphill.
            int i=hit.segment();
            Direction facing=worldDirectionFromGeo(p.lat()[i-1],p.lon()[i-1],p.lat()[i],p.lon()[i]);
            if(!UndergroundSteps.uphillFollowsWay(s.rawTags))facing=facing.getOpposite();
            tread=stepStairState(s.escalator?POLISHED_ANDESITE:STONE_BRICK,facing);
        }
        for(int y=floor;y<=roof;y++){
            BlockState state=AIR;
            if(y==roof && !portalOpen)state=crown;
            else if(wall && (!portalOpen || y<surface))state=liner;
            else if(y==floor && tread!=null && flight==null)state=tread;
            else if(y==floor)state=base;
            else if(y==floor+1 && tread!=null)state=tread;
            else if(p.kind()==UndergroundRoute.Kind.WATER && y<=floor+2)state=WATER_BLOCK;
            else if(p.kind()==UndergroundRoute.Kind.RAIL && y==floor+1 && hit.distance()<=0.65)
                state=RAIL.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,hit.eastWest()
                    ?net.minecraft.world.level.block.state.properties.RailShape.EAST_WEST
                    :net.minecraft.world.level.block.state.properties.RailShape.NORTH_SOUTH);
            pos.set(x,y,z);
            setOwned(chunk,pos,state,false);
        }
    }

    void repairBuriedRoutesInChunk(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            int cx,int cz,int[][] surfaceYs,double[][] geoLat,double[][] geoLon,boolean[][] valid,
            List<OsmStructureIndex.OsmStructure> structures,RouteBatch batch){
        if(structures==null || batch==null)return;
        var routes=new ArrayList<OsmStructureIndex.OsmStructure>();
        for(var s:structures)if(isBuriedRoute(s) && batch.work.containsKey(s))routes.add(s);
        routes.sort(Comparator.comparingLong(s->s.osmId));
        for(var s:routes){
            activeStructure.set(s);
            var work=batch.work.get(s);
            for(int x=0;x<16;x++)for(int z=0;z<16;z++)if(valid[x][z])
                repairBuriedRouteCore(chunk,pos,s,work,batch,cx+x,cz+z,surfaceYs[x][z],geoLat[x][z],geoLon[x][z]);
        }
    }

    private void repairBuriedRouteCore(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            OsmStructureIndex.OsmStructure s,RouteWork work,RouteBatch batch,
            int x,int z,int surface,double lat,double lon){
        if(work==null)return;
        var p=work.profile();
        var hit=UndergroundRoute.nearest(p.lat(),p.lon(),p.ground(),lat,lon);
        boolean area=s.isArea && s.nodes.length>=3;
        var flight=work.flight();
        boolean stepWay="steps".equals(s.subType)
                ||(s.rawTags!=null && "steps".equals(s.rawTags.get("highway")));
        var tunnelShape=routeTunnelShape(s,p.kind());
        pos.set(x,Math.min(chunk.getMaxBuildHeight()-1,surface+1),z);
        boolean waterAbove=isWaterBlock(chunk.getBlockState(pos));
        if(waterAbove && tunnelShape!=OsmStructureIndex.TunnelShape.CANAL_TUNNEL)
            tunnelShape=OsmStructureIndex.TunnelShape.UNDERWATER_TUBE;
        boolean detailed=!area && flight==null && !stepWay;
        if(area){
            if(!UndergroundClearance.insideAreaCore(s.containsPoint(lat,lon),edgeDistMeters(lat,lon,s)))return;
        }else if(!UndergroundClearance.insideCore(hit.distance(),p.radius()))return;
        int floor=linkedFloor(s,work,hit,lat,lon);
        if(work.crossing()!=null){
            int raised=floor+work.crossing().offset(hit.along());
            if(raised+p.kind().height<Math.min(surface,chunk.getMaxBuildHeight()))floor=raised;
        }
        if(p.kind()==UndergroundRoute.Kind.ROAD && !area)
            floor=UndergroundGrade.cover(floor,surface,p.kind().height,p.band());
        int height=flight==null?(detailed?TunnelGeometry.boreHeightFor(tunnelShape):p.kind().height):5;
        if(flight!=null)floor=flight.floor(hit.along());
        int roof=floor+height-(detailed?0:UndergroundClearance.archRoofDrop(
                hit.distance(),p.radius(),height,usesArchedTunnel(s)&&!area));
        boolean stepFlight=flight!=null&&isStepsWay(s);
        if(stepFlight)roof=Math.max(roof,floor+4); // keep two clear blocks above the stair tread
        boolean portalOpen=UndergroundClearance.opensSurfacePortal(
                flight!=null&&flight.hasSurfaceEndpoint(),roof,surface);
        if(floor<=chunk.getMinBuildHeight() || (!portalOpen && roof>=surface)
                || roof>=chunk.getMaxBuildHeight()
                || !(stepFlight?UndergroundClearance.hasWalkableHeadroom(floor+1,roof)
                    :UndergroundClearance.hasWalkableHeadroom(floor,roof)))return;
        if(detailed){
            TunnelGeometry.placeBuriedOrPortalColumn(tunnelWriter(chunk,pos,batch,x,z),
                tunnelShape,p.kind()==UndergroundRoute.Kind.RAIL,
                s.type==OsmStructureIndex.StructureType.CYCLEWAY,
                hit.distance(),signedRouteDistance(p,hit,lat,lon),p.radius(),
                (int)Math.round(hit.along()),surface,roof,waterAbove,false,
                routeFloor(s,p.kind(),hit.along()),false);
            if(p.kind()==UndergroundRoute.Kind.RAIL && hit.distance()<=0.8){
                pos.set(x,floor+2,z);
                if(chunk.getBlockState(pos).is(Blocks.RAIL))
                    setOwned(chunk,pos,RAIL.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,
                        hit.eastWest()?net.minecraft.world.level.block.state.properties.RailShape.EAST_WEST:
                        net.minecraft.world.level.block.state.properties.RailShape.NORTH_SOUTH),false);
            }
            return;
        }
        int clearTop=portalOpen?roof:UndergroundClearance.lastInteriorY(roof);
        for(int y=UndergroundClearance.firstInteriorY(floor);y<=clearTop;y++){
            pos.set(x,y,z);
            if(!chunk.getBlockState(pos).isAir())setOwned(chunk,pos,AIR,false);
        }
        BlockState base=routeFloor(s,p.kind(),hit.along());
        pos.set(x,floor,z);
        setOwned(chunk,pos,base,false);
        if(p.kind()==UndergroundRoute.Kind.WATER){
            for(int y=floor+1;y<=Math.min(floor+2,roof-1);y++){
                pos.set(x,y,z);
                setOwned(chunk,pos,WATER_BLOCK,false);
            }
        }else if(p.kind()==UndergroundRoute.Kind.RAIL && hit.distance()<=0.65){
            pos.set(x,floor+1,z);
            setOwned(chunk,pos,RAIL.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,hit.eastWest()
                ?net.minecraft.world.level.block.state.properties.RailShape.EAST_WEST
                :net.minecraft.world.level.block.state.properties.RailShape.NORTH_SOUTH),false);
        }
        // Reapply mapped stair treads after shells: a later room/foundation pass
        // must not replace them with a solid floor or wall.
        BlockState tread=null;
        Direction facing=null;
        if(flight!=null){
            int i=hit.segment();
            facing=worldDirectionFromGeo(p.lat()[i-1],p.lon()[i-1],p.lat()[i],p.lon()[i]);
            if(!flight.up())facing=facing.getOpposite();
            double[] next=tdf.toGeo(x+facing.getStepX(),z+facing.getStepZ());
            if(next!=null && Double.isFinite(next[0]) && Double.isFinite(next[1])){
                var forward=UndergroundRoute.nearest(p.lat(),p.lon(),p.ground(),next[1],next[0]);
                if(flight.floor(forward.along())==floor+1)
                    tread=stepStairState(s.escalator?POLISHED_ANDESITE:STONE_BRICK,facing);
            }
        }else if(stepWay && UndergroundSteps.needsStaticTreads(
                s.rawTags,work.profile().landings()!=null)){
            int i=hit.segment();
            facing=worldDirectionFromGeo(p.lat()[i-1],p.lon()[i-1],p.lat()[i],p.lon()[i]);
            if(!UndergroundSteps.uphillFollowsWay(s.rawTags))facing=facing.getOpposite();
            tread=stepStairState(s.escalator?POLISHED_ANDESITE:STONE_BRICK,facing);
        }
        if(tread!=null){
            pos.set(x,floor+(flight==null?0:1),z);
            setOwned(chunk,pos,tread,false);
        }
    }

    private void buriedBarrierColumn(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            OsmStructureIndex.OsmStructure s,int ground,int x,int z,double lat,double lon){
        if(!s.underground || s.indoorUpperLevel || s.nodes.length<2)return;
        double distance=s.isArea && s.nodes.length>=3
                ?edgeDistMeters(lat,lon,s):s.distanceToLine(lat,lon);
        if(distance>0.8)return;
        double band=UndergroundRoute.band(s.rawTags);
        if(!(band>0))return;
        int floor=UndergroundPlan.floor(ground,band);
        BlockState block;int height;
        switch(s.type){
            case WALL->{
                if("city_wall".equals(s.subType)){block=STONE_BRICK;height=4;}
                else if("retaining_wall".equals(s.subType)||"cliff".equals(s.subType)){block=COBBLESTONE;height=3;}
                else {block=STONE_WALL;height=2;}
            }
            case FENCE,BARRIER->{
                if("guard_rail".equals(s.subType)||"handrail".equals(s.subType)){block=MAST_FRAME;height=1;}
                else if("jersey_barrier".equals(s.subType)){block=STONE_WALL;height=1;}
                else if("pipeline".equals(s.subType)){block=POLISHED_ANDESITE;height=1;}
                else {block=OAK_FENCE;height=1;}
            }
            case HEDGE->{block=OAK_LEAVES;height=2;}
            default->{return;}
        }
        if(floor<=chunk.getMinBuildHeight() || floor+height>=ground
                || floor+height>=chunk.getMaxBuildHeight())return;
        for(int dy=1;dy<=height;dy++){
            pos.set(x,floor+dy,z);
            setOwned(chunk,pos,block,false);
        }
    }

    private record BuriedPlan(int ground, double[] bands, BuildingStyle style,long family) {}
    private final java.util.Map<OsmStructureIndex.OsmStructure,BuriedPlan> buriedPlans =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static java.awt.geom.Area outline(OsmStructureIndex.OsmNode[] ring) {
        var path=new java.awt.geom.Path2D.Double();
        if(ring.length<3)return new java.awt.geom.Area();
        path.moveTo(ring[0].lon,ring[0].lat);
        for(int i=1;i<ring.length;i++)path.lineTo(ring[i].lon,ring[i].lat);
        path.closePath();
        return new java.awt.geom.Area(path);
    }
    private static java.awt.geom.Area footprint(OsmStructureIndex.OsmStructure s) {
        var result=outline(s.nodes);
        for(var hole:s.innerRings)result.subtract(outline(hole));
        return result;
    }
    private static boolean hasBasement(OsmStructureIndex.OsmStructure s){
        return !s.underground && (s.type==OsmStructureIndex.StructureType.BUILDING
                || s.type==OsmStructureIndex.StructureType.BUILDING_PART)
                && s.rawTags!=null && UndergroundPlan.basementBands(s.rawTags).length>0;
    }
    private BuriedPlan buriedPlan(OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> nearby) {
        var cached=buriedPlans.get(s);
        if(cached!=null)return cached;
        if(tdf==null || !s.isArea || s.nodes.length<3)return null;
        boolean associated=false;
        var child=footprint(s);
        if(child.isEmpty())return null;
        for(var p:nearby){
            if(s.type==OsmStructureIndex.StructureType.BUILDING_PART && p.type==OsmStructureIndex.StructureType.BUILDING
                    && p.isArea && p.underground && p.maxLat>=s.minLat && p.minLat<=s.maxLat
                    && p.maxLon>=s.minLon && p.minLon<=s.maxLon){
                boolean parent=s.parentOsmId!=0 && s.parentOsmId==p.osmId;
                boolean same=s.subType!=null && !"yes".equals(s.subType) && s.subType.equals(p.subType);
                if((parent || same) && UndergroundPlan.coverage(child,footprint(p))>=.95){associated=true;break;}
            }
            if(p==s || p.underground || !p.isArea || p.minLat>s.minLat || p.maxLat<s.maxLat
                    || p.minLon>s.minLon || p.maxLon<s.maxLon)continue;
            if(p.type!=OsmStructureIndex.StructureType.BUILDING
                    && p.type!=OsmStructureIndex.StructureType.BUILDING_PART
                    && p.type!=OsmStructureIndex.StructureType.SURFACE_CONTEXT)continue;
            if(UndergroundPlan.inside(child,footprint(p))){associated=true;break;}
        }
        double[] bands=s.underground ? UndergroundPlan.bands(s.rawTags,associated)
                : UndergroundPlan.basementBands(s.rawTags);
        var anchor=s;
        if(s.type==OsmStructureIndex.StructureType.BUILDING_PART){
            double best=0;
            for(var parent:nearby){
                if((!parent.underground && !hasBasement(parent)) || !parent.isArea
                        || parent.type!=OsmStructureIndex.StructureType.BUILDING
                        || parent.minLat>s.maxLat || parent.maxLat<s.minLat
                        || parent.minLon>s.maxLon || parent.maxLon<s.minLon)continue;
                boolean same=s.subType!=null && !"yes".equals(s.subType)
                        && s.subType.equals(parent.subType);
                var outline=footprint(parent);
                double score=UndergroundPlan.coverage(child,outline);
                if(score<0.95 || (!same && !UndergroundPlan.inside(child,outline)))continue;
                var parentPlan=buriedPlan(parent,nearby);
                if(parentPlan==null || !UndergroundPlan.sharesFloor(parentPlan.bands(),bands))continue;
                if(score>best || (score==best && parent.osmId<anchor.osmId)){
                    anchor=parent; best=score;
                }
            }
        }
        int ground=Integer.MAX_VALUE;
        if(anchor!=s)ground=buriedPlan(anchor,nearby).ground();
        else for(var n:s.nodes){
            double elevation=tdf.getElevationInterpolated(n.lat,n.lon);
            if(!Double.isFinite(elevation))return null;
            ground=Math.min(ground,TerraDensityFunctions.elevMetersToSurfaceY(elevation,true));
        }
        int hash=hashOsmId(s.osmId);
        var style=applyTagMappingOverrides(s.colour!=null&&!s.colour.isEmpty()
                ?colourStyle(s,hash):determineBuildingStyle(s,hash),s);
        var plan=new BuriedPlan(ground,bands,style,anchor.osmId);
        synchronized(buriedPlans){return buriedPlans.computeIfAbsent(s,k->plan);}
    }
    private static void addRoomClaims(List<UndergroundRooms.Claim> claims,BuriedPlan plan,
            boolean explicit,ChunkAccess chunk,int surface){
        for(double band:plan.bands()){
            int floor=UndergroundPlan.floor(plan.ground(),band);
            if(floor>chunk.getMinBuildHeight() && floor+FLOOR_HEIGHT<Math.min(surface,chunk.getMaxBuildHeight()))
                claims.add(new UndergroundRooms.Claim(plan.family(),band,floor,explicit));
        }
    }
    private void buriedColumn(ChunkAccess chunk,BlockPos.MutableBlockPos pos,
            OsmStructureIndex.OsmStructure s,BuriedPlan plan,List<OsmStructureIndex.OsmStructure> nearby,RouteBatch batch,int x,int z,int surface,
            double lat,double lon){
        if(plan==null || !s.containsPoint(lat,lon))return;
        boolean wall=edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;
        var style=plan.style();
        var claims=new ArrayList<UndergroundRooms.Claim>();
        for(var other:nearby){
            if(other==s || (other.type!=OsmStructureIndex.StructureType.BUILDING
                    && other.type!=OsmStructureIndex.StructureType.BUILDING_PART)
                    || lat<other.minLat || lat>other.maxLat || lon<other.minLon || lon>other.maxLon
                    || (!other.underground && !hasBasement(other)) || !other.containsPoint(lat,lon))continue;
            var peer=buriedPlan(other,nearby);
            if(peer!=null)addRoomClaims(claims,peer,other.underground,chunk,surface);
        }
        addRoomClaims(claims,plan,s.underground,chunk,surface);
        var selected=UndergroundRooms.select(claims,FLOOR_HEIGHT);
        for(double band:plan.bands()){
            int floor=UndergroundPlan.floor(plan.ground(),band), roof=floor+FLOOR_HEIGHT;
            if(!selected.contains(new UndergroundRooms.Claim(plan.family(),band,floor,s.underground)))continue;
            if(!wall)lampSite(batch,s,x,roof,z,FLOOR_HEIGHT,style.ceiling(),
                    UndergroundLighting.room(x,z,"train_station".equals(s.subType)));
            var detail=wall || batch.indoor.isEmpty()?null:batch.indoor.get(new UndergroundRooms.Detail(plan.family(),band,x,floor,z));
            for(int y=floor;y<=roof;y++){
                pos.set(x,y,z);
                if(detail!=null && (y==floor || (y==floor+1 && detail.rail()!=null))){
                    activeStructure.set(detail.owner());
                    try {setOwned(chunk,pos,y==floor?detail.floor():detail.rail(),false);}
                    finally {activeStructure.set(s);}
                }else setOwned(chunk,pos,y==floor?style.floor():y==roof?style.ceiling():wall?style.wall():AIR,false);
            }
        }
    }

    private void placeBuilding(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges){
        if(UndergroundPlan.explicitlyNoAboveGroundLevels(s.rawTags)
                && !"roof".equalsIgnoreCase(s.subType))return;
        if(!s.containsPoint(lat,lon))return;
        int bh=hashOsmId(s.osmId);
        BuildingStyle style=applyTagMappingOverrides(
            (s.colour!=null&&!s.colour.isEmpty())
            ?colourStyle(s,bh)
            :determineBuildingStyle(s,bh), s);
        int layerOffset=elevatedBuildingOffset(s,bridges);
        int[] planY=getOrComputeBuildingPlanY(s,roads,bh,surfaceY);
        int flatGroundY=planY[0];
        int doorEdge=planY[1];
        int baseY=flatGroundY+layerOffset;
        int wallHeight=resolveWallHeight(s);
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
            return;}

        if(layerOffset>0){
            double edgeD=edgeDistMeters(lat,lon,s);
            double cornerD=cornerDistMeters(lat,lon,s);
            for(int y=surfaceY;y<baseY;y++){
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
                wallHeight,maxY,s,lat,lon,style);}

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

    private void placeBuildingPart(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> bridges,
            boolean hasGroundPartOrHull){
        if(UndergroundPlan.explicitlyNoAboveGroundLevels(s.rawTags)
                && !"roof".equalsIgnoreCase(s.subType))return;
        if(!s.containsPoint(lat,lon))return;
        int bh=hashOsmId(s.osmId);
        BuildingStyle style=applyTagMappingOverrides(
            (s.colour!=null&&!s.colour.isEmpty())
            ?colourStyle(s,bh)
            :determineBuildingStyle(s,bh), s);
        int layerOffset=elevatedBuildingOffset(s,bridges);
        int[] planY=getOrComputeBuildingPlanY(s,roads,bh,surfaceY);
        int flatGroundY=planY[0];
        int doorEdge=planY[1];
        int minHeightBlocks=s.minHeightBlocks();
        int baseY=flatGroundY+layerOffset
            +minHeightBlocks;
        int wallHeight=resolveWallHeight(s);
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
        if(minHeightBlocks>0&&!hasGroundPartOrHull&&isCorner)
            for(int y=Math.min(surfaceY,flatGroundY)+layerOffset;
                    y<baseY;y++){
                if(y>maxY)break;
                pos.set(bx,y,bz);
                BlockState cur=chunk.getBlockState(pos);
                if(cur.isAir()&&!isRoadBlock(cur))
                    setOwned(chunk,pos,style.cornerPillar(),false);}

        if(partHeight>0){
            placeWallColumn(chunk,pos,bx,bz,baseY,
                partHeight,maxY,s,lat,lon,style,
                isCorner,isWall,isInterior,blockHash,
                doorEdge,stairEdge,levels);
        }
        int roofClearTop=partHeight
            +Math.max(4,s.roofHeightBlocks()+2);
        for(int y=partHeight;y<=roofClearTop;y++){
            if(baseY+y>maxY)break;
            pos.set(bx,baseY+y,bz);
            if(isNaturalCanopyOrPlantBlock(chunk.getBlockState(pos)))
                setOwned(chunk, pos,AIR,false);}
        if(isInterior||isWall||isCorner)
            placeRoof(chunk,pos,bx,bz,baseY,
                partHeight,maxY,s,lat,lon,style);}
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
            if (r.indoorUpperLevel) continue;
            if (r.distanceToLine(lat, lon) <= maxDistM) return true;
        }
        return false;
    }

    /**
     * Returns {@code 0} (not a door), {@code 1} (single door, left hinge),
     * {@code 2} (double-door left leaf, left hinge), or {@code 3} (double-door right leaf, right hinge).
     */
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
            if (bestNode == null) return 0;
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

        if (closestEdge != doorEdge) return 0;
        if (!nearCardinal) {
            return Math.abs(edgeParameter(lat, lon, s, closestEdge) - 0.5)
                < 0.85 / Math.max(1.0, edgeLen) ? 1 : 0;
        }
        if (Math.abs(edgeParameter(lat, lon, s, closestEdge) - 0.5)
                > 2.5 / Math.max(2.5, edgeLen)) {
            return 0;
        }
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
            Direction doorFacing=nearCardinal
                ?doorInwardFacing(s,closestEdge)
                :Direction.NORTH;
            int doorMode=(s.minHeightBlocks()>0||s.layer>0)
                ?0
                :resolveDoorColumnMode(
                    bx,bz,lat,lon,s,closestEdge,doorEdge,
                    nearCardinal,doorFacing);
            if(doorMode!=0&&!hasSafeExteriorGroundOutsideDoorway(
                    chunk,pos,bx,bz,baseY,doorMode,doorFacing)){
                doorMode=0;
            }
            boolean isDoorBlock=doorMode!=0;
            boolean cardinalDoor=false;
            if(isDoorBlock&&nearCardinal){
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
                    if(yf==1){
                        setOwned(chunk, pos,
                            cardinalDoor
                            ?style.doorLower()
                                .setValue(net.minecraft.world.level.block.DoorBlock.FACING, doorFacing)
                                .setValue(net.minecraft.world.level.block.DoorBlock.HINGE, hingeSide)
                            :AIR,false);
                        continue;}
                    if(yf==2){
                        setOwned(chunk, pos,
                            cardinalDoor
                            ?style.doorUpper()
                                .setValue(net.minecraft.world.level.block.DoorBlock.FACING, doorFacing)
                                .setValue(net.minecraft.world.level.block.DoorBlock.HINGE, hingeSide)
                            :AIR,false);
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
            if(trainShed){
                // Open vaulted train shed (e.g. King's Cross / St Pancras):
                // single concourse ground floor at y=0 and open air up to the vaulted roof!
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
                for(int y=0;y<wallHeight
                        &&baseY+y<=maxY;y++){
                    pos.set(bx,baseY+y,bz);
                    setOwned(chunk, pos,
                        (y%FLOOR_HEIGHT==0)
                        ?style.floor():AIR,false);}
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
        int roofH=s.roofHeightBlocks();
        RoofType rt=style.roofType();
        if(s.roofShape!=null&&!s.roofShape.isEmpty()){
            rt=resolveRoofType(s.roofShape,0,1);
        }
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

    private void placePitchedRoofColumn(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rise,int my,BuildingStyle st,boolean gableWall){
        int ry=rb+Math.max(0,rise);
        if(rb<=my){
            p.set(bx,rb,bz);
            setOwned(c, p,rise<=0?st.roof():(gableWall?st.wall():st.ceiling()),false);}
        if(gableWall){
            for(int y=rb+1;y<ry&&y<=my;y++){p.set(bx,y,bz);setOwned(c, p,st.wall(),false);}
        }else if(rise>=2&&ry-1>=rb&&ry-1<=my){
            p.set(bx,ry-1,bz);setOwned(c, p,st.roof(),false);
        }
        if(ry<=my){p.set(bx,ry,bz);setOwned(c, p,st.roof(),false);}}
    private void placeRoofPyramidal(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double ed=edgeDistMeters(lat,lon,s);double mi=Math.max(1,maxInsetMeters(s));int rise=(int)Math.round(Math.min(1.0,ed/mi)*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofGabled(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0;double ls=(s.maxLat-s.minLat)*111320.0;double ls2=(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl));double hw,pd;if(ls>=ls2){hw=ls2/2.0;pd=Math.abs(lon-(s.minLon+s.maxLon)/2.0)*111320.0*Math.cos(Math.toRadians(lat));}else{hw=ls/2.0;pd=Math.abs(lat-(s.minLat+s.maxLat)/2.0)*111320.0;}hw=Math.max(1,hw);int rise=(int)Math.round((1.0-Math.min(1.0,pd/hw))*rh);boolean gableWall=rise>0&&edgeDistMeters(lat,lon,s)<WALL_THICKNESS_M;placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,gableWall);}
    private void placeRoofHipped(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;double hlt=Math.max(1,(s.maxLat-s.minLat)*111320.0/2.0);double hln=Math.max(1,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl))/2.0);double flt=Math.min(1,Math.abs(lat-cl)*111320.0/hlt);double fln=Math.min(1,Math.abs(lon-cln)*111320.0*Math.cos(Math.toRadians(lat))/hln);int rise=(int)Math.round((1.0-Math.min(flt,fln))*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofDome(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;double R=Math.max(1,Math.min((s.maxLat-s.minLat)*111320.0,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl)))/2.0);double dL=(lat-cl)*111320.0,dN=(lon-cln)*111320.0*Math.cos(Math.toRadians(lat));double r=Math.sqrt(dL*dL+dN*dN);int rise=r>R?0:(int)Math.round(Math.sqrt(Math.max(0,1.0-(r*r)/(R*R)))*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofOnion(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double cl=(s.minLat+s.maxLat)/2.0,cln=(s.minLon+s.maxLon)/2.0;double R=Math.max(1,Math.min((s.maxLat-s.minLat)*111320.0,(s.maxLon-s.minLon)*111320.0*Math.cos(Math.toRadians(cl)))/2.0);double dL=(lat-cl)*111320.0,dN=(lon-cln)*111320.0*Math.cos(Math.toRadians(lat));double r=Math.sqrt(dL*dL+dN*dN);int rise=r>R?0:(int)Math.round(Math.sin((r/R)*Math.PI)*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}
    private void placeRoofMansard(ChunkAccess c,BlockPos.MutableBlockPos p,int bx,int bz,int rb,int rh,int my,OsmStructureIndex.OsmStructure s,double lat,double lon,BuildingStyle st){double ed=edgeDistMeters(lat,lon,s);double mi=Math.max(1,maxInsetMeters(s));double fr=ed/mi;int rise=fr>=0.4?rh:(int)Math.round((fr/0.4)*rh);placePitchedRoofColumn(c,p,bx,bz,rb,rise,my,st,false);}

    // ================================================================
    // BRIDGE DISPATCHER
    // ================================================================

    private void placeBridge(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure>
            railways,
            List<OsmStructureIndex.OsmStructure>
            allBridges){
        double hw=(s.explicitWidth>0
            ?Math.min(s.explicitWidth/2.0,30.0)
            :roadHW(
                s.subType!=null?s.subType:"secondary",
                s.lanes))*config.roadWidthScale;
        double dist=s.distanceToLine(lat,lon);
        if(dist>hw+2.0)return;

        int maxY=chunk.getMaxBuildHeight()-2;
        double totalLen=bridgeTotalLength(s);
        double dfnStart=distAlongLine(lat,lon,s,true);
        double dfnEnd=distAlongLine(lat,lon,s,false);
        double dfn=Math.min(dfnStart,dfnEnd);

        dfn=getAdjustedDistFromEnd(dfn,s,allBridges);

        int maxRise=OsmLayerRules
            .effectiveBridgeLayer(s.layer)*BRIDGE_HEIGHT;
        int deckRise;
        // ── ENDPOINT ANCHORS (all bridges) ───────────────────
        // A way end sharing a node with another elevated bridge
        // is a CONTINUATION or JUNCTION, not a place to ramp
        // down. Three cases from real Hyderabad Metro data:
        //  - segmented viaduct (Line 3 = many ways, same layer):
        //    without anchors every segment boundary dipped the
        //    deck to the ground and short (<10 m) segments
        //    dropped to rise 0 entirely;
        //  - connector ramp 850869297 (no layer): interpolate
        //    between the two anchor decks (16b -> 32b);
        //  - genuine bridge end (no shared node): ramp to
        //    ground as always.
        int[] anchors=connectorAnchors(s,allBridges);
        boolean aS=anchors[0]>=0,aE=anchors[1]>=0;
        if(s.layer==0&&(aS||aE)){
            // unlayered connector: deck interpolates between
            // anchor heights (unanchored end ramps from ground)
            int rStart=Math.max(0,anchors[0]);
            int rEnd=Math.max(0,anchors[1]);
            double t=totalLen>0
                ?Math.max(0,Math.min(1,
                    dfnStart/totalLen)):0;
            deckRise=(int)Math.round(
                rStart+(rEnd-rStart)*t);
            maxRise=Math.max(Math.max(rStart,rEnd),
                BRIDGE_HEIGHT);
            if(crossLogged.add(s.osmId*31))
                LOGGER.info("CONNECTOR BRIDGE: {} "
                    +"(no layer) anchored {}b -> {}b "
                    +"via shared nodes — deck "
                    +"interpolated between decks",
                    s.osmId,rStart,rEnd);
        }else if(aS&&aE){
            // continuation segment: full rise end to end,
            // even for tiny (<10 m) segments
            deckRise=maxRise;
            if(crossLogged.add(s.osmId*31))
                LOGGER.info("BRIDGE CONTINUATION: {} "
                    +"anchored at both ends — no "
                    +"mid-viaduct dip",s.osmId);
        }else{
            // ramp only at UNANCHORED ends
            double dS=aS?Double.MAX_VALUE:dfnStart;
            double dE=aE?Double.MAX_VALUE:dfnEnd;
            double dfnEff=Math.min(dS,dE);
            if(dfnEff==Double.MAX_VALUE)dfnEff=totalLen;
            dfnEff=getAdjustedDistFromEnd(
                dfnEff,s,allBridges);
            deckRise=computeDeckRise(
                dfnEff,Math.max(totalLen,10.5),maxRise);
            if((aS||aE)&&crossLogged.add(s.osmId*31))
                LOGGER.info("BRIDGE CONTINUATION: {} "
                    +"anchored at {} end — ramp only "
                    +"at the free end",s.osmId,
                    aS?"start":"end");
        }
        int deckY=sy+deckRise;
        int deckBase=deckY-1;
        if(deckY>maxY)return;

        // ── CROSSING PROTECTION ───────────────────────────────
        // The corridor pre-clear below removes "stale" building/
        // road blocks — but a CROSSING bridge's deck IS road+
        // smoothstone, so a layer-2 bridge was slicing the
        // layer-1 deck out of the overlap (and the lower bridge
        // was cutting the upper one's pillars). Compute the deck
        // bands of every other bridge crossing this column and
        // treat them as untouchable. Endpoint merges were already
        // handled (LAYER_END_SEPARATION_M); this covers mid-span
        // crossings like green-over-blue at Parade Ground.
        List<int[]> guard=new ArrayList<>();
        List<Integer> rises=new ArrayList<>();
        boolean higherCrossing=false;
        if(allBridges!=null)
            for(OsmStructureIndex.OsmStructure b:
                    allBridges){
                if(b.osmId==s.osmId)continue;
                double bHw=(b.explicitWidth>0
                    ?Math.min(b.explicitWidth/2.0,30.0)
                    :roadHW(b.subType!=null
                        ?b.subType:"secondary",
                        b.lanes))*config.roadWidthScale;
                if(b.distanceToLine(lat,lon)>bHw+1.5)
                    continue;
                int bRise;
                if(b.layer!=0){
                    bRise=OsmLayerRules
                        .effectiveBridgeLayer(b.layer)
                        *BRIDGE_HEIGHT;
                }else{
                    // Unlayered crossing bridge may be a
                    // connector ramp — its deck here is the
                    // anchor interpolation, not the default 8.
                    int[] bAnch=connectorAnchors(b,allBridges);
                    if(bAnch[0]>=0||bAnch[1]>=0){
                        double bLen=bridgeTotalLength(b);
                        double bt=bLen>0
                            ?Math.max(0,Math.min(1,
                                distAlongLine(lat,lon,b,true)
                                    /bLen)):0;
                        bRise=(int)Math.round(
                            Math.max(0,bAnch[0])
                            +(Math.max(0,bAnch[1])
                                -Math.max(0,bAnch[0]))*bt);
                    }else{
                        bRise=BRIDGE_HEIGHT;
                    }
                }
                // deckBase-1 .. deck+rail/railing headroom
                guard.add(new int[]{
                    sy+bRise-2,sy+bRise+2});
                rises.add(bRise);
                if(bRise>deckRise)higherCrossing=true;
                if(crossLogged.add(
                        Math.min(s.osmId,b.osmId)*31
                        +Math.max(s.osmId,b.osmId)))
                    LOGGER.info("BRIDGE CROSSING: {} "
                        +"(layer={}) and {} (layer={}) "
                        +"share a column — decks "
                        +"mutually protected",
                        s.osmId,s.layer,
                        b.osmId,b.layer);
            }
        deckGuard.set(guard);
        crossingRises.set(rises);
        try{

        if(deckRise>0)
            for(int y=sy;y<=deckY+6;y++){
                if(y>maxY)break;
                if(inGuardBands(y,guard))continue;
                pos.set(bx,y,bz);
                BlockState existing=
                    chunk.getBlockState(pos);
                // A higher bridge crosses here: its stone-brick
                // pillars pass through our corridor — spare them.
                if(higherCrossing
                        &&existing.is(Blocks.STONE_BRICKS))
                    continue;
                if(isBuildingBlock(existing))
                    setOwned(chunk, pos,AIR,false);
                else if(isRoadBlock(existing))
                    setOwned(chunk, pos,AIR,false);}

        int towerH=dynamicTowerHeight(totalLen);
        int pillarSpacing=
            dynamicPillarSpacing(totalLen);
        double archSpan=dynamicArchSpan(totalLen);

        BridgeStructure bs=resolveEffectiveBridgeStructure(
            s,totalLen,hw,maxRise);
        switch(bs){
            case SUSPENSION->{
                fillRampSolid(chunk,pos,bx,bz,sy,deckBase,
                    deckRise,maxRise);
                boolean used=BridgeGeometryTest.placeOsmWayColumn(
                    osmGeomWriter(chunk,pos,bx,bz),
                    BridgeGeometryTest.BridgeType.SUSPENSION,
                    bx,bz,
                    pillarFootingY(chunk,pos,bx,bz,sy),
                    sy,deckY,
                    s.nodes,lat,lon,hw,
                    // towers/cables: man_made=bridge outline only
                    "bridge".equals(s.subType),
                    !"bridge".equals(s.subType),
                    // null = outline pylon offset. For the
                    // outline, pin pylons to carriageway
                    // parapets so they are not in the lanes.
                    "bridge".equals(s.subType)
                        ?carriagewayParapet(lat,lon,s,allBridges)
                        :null);
                if(!used)
                    placeBridgeSuspension(chunk,pos,bx,bz,sy,
                        deckY,deckBase,dist,hw,totalLen,dfn,
                        maxRise,deckRise,maxY,s,lat,lon,roads,
                        railways,towerH,pillarSpacing);
                else if(geomLogged.add(s.osmId))
                    LOGGER.info("BRIDGE GEOM: {} '{}' "
                        +"SUSPENSION via BridgeGeometryTest "
                        +"nodes={} length={}m",
                        s.osmId,
                        s.name!=null?s.name:"?",
                        s.nodes.length,
                        (int)Math.round(totalLen));}
            case CABLE_STAYED->placeBridgeCableStayed(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,towerH,pillarSpacing);
            case ARCH->placeBridgeArch(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,archSpan,pillarSpacing);
            case TRUSS->placeBridgeTruss(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing);
            case VIADUCT->placeBridgeViaduct(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing);
            case PEDESTRIAN->placeBridgePedestrian(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon);
            case ROPE->placeBridgeRope(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon);
            case AQUEDUCT->placeBridgeAqueduct(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,pillarSpacing);
            case MOVABLE->placeBridgeMovable(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,towerH);
            case BOARDWALK->placeBridgeBoardwalk(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon);
            case CANTILEVER->placeBridgeCantilever(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing);
            case COVERED->placeBridgeCovered(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing);
            case LOW_WATER_CROSSING->placeBridgeLowWaterCrossing(chunk,pos,bx,bz,sy,dist,hw,maxY,s,lat,lon);
            case TRESTLE->placeBridgeTrestle(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing);
            case FLOATING->placeBridgeFloating(chunk,pos,bx,bz,sy,dist,hw,totalLen,dfn,maxY,s,lat,lon);
            case SIMPLE_SUSPENSION->placeBridgeSimpleSuspension(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,towerH);
            case HUMPBACK->placeBridgeHumpback(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing);
            case CLAPPER->placeBridgeClapper(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon);
            default->placeBridgeBeam(chunk,pos,bx,bz,sy,deckY,deckBase,dist,hw,totalLen,dfn,maxRise,deckRise,maxY,s,lat,lon,roads,railways,pillarSpacing,allBridges);}
        }finally{deckGuard.remove();crossingRises.remove();}}

    /**
     * Offline Type-3 structural inference for bridges lacking an explicit
     * {@code bridge:structure=*} tag (default {@code BEAM}). Uses name cues,
     * material/heritage tags, rail/footway class, span length, and width.
     */
    private BridgeStructure resolveEffectiveBridgeStructure(
            OsmStructureIndex.OsmStructure s,
            double totalLen, double hw, int maxRise) {
        if (s.bridgeStructure != null && s.bridgeStructure != BridgeStructure.BEAM) {
            return s.bridgeStructure;
        }
        String nm = s.name != null ? s.name.toLowerCase(java.util.Locale.ROOT) : "";
        if (!nm.isEmpty()) {
            if (nm.contains("suspension")) return BridgeStructure.SUSPENSION;
            if (nm.contains("cable-stayed") || nm.contains("cable stayed")) return BridgeStructure.CABLE_STAYED;
            if (nm.contains("viaduct")) return BridgeStructure.VIADUCT;
            if (nm.contains("aqueduct")) return BridgeStructure.AQUEDUCT;
            if (nm.contains("trestle")) return BridgeStructure.TRESTLE;
            if (nm.contains("bascule") || nm.contains("drawbridge") || nm.contains("swing bridge") || nm.contains("lift bridge")) {
                return BridgeStructure.MOVABLE;
            }
            if (nm.contains("covered bridge")) return BridgeStructure.COVERED;
            if (nm.contains("arch")) return BridgeStructure.ARCH;
        }
        String mat = s.material != null ? s.material.toLowerCase(java.util.Locale.ROOT) : "";
        String sub = s.subType != null ? s.subType.toLowerCase(java.util.Locale.ROOT) : "";
        boolean isPed = "footway".equals(sub) || "cycleway".equals(sub)
            || "path".equals(sub) || "pedestrian".equals(sub) || "steps".equals(sub);
        if (isPed) {
            if ("wood".equals(mat) || "timber".equals(mat)) return BridgeStructure.BOARDWALK;
            if (("stone".equals(mat) || "brick".equals(mat)) && totalLen <= 18.0) return BridgeStructure.HUMPBACK;
            return BridgeStructure.PEDESTRIAN;
        }
        if (("stone".equals(mat) || "brick".equals(mat) || "masonry".equals(mat))
                || (s.startYear > 0 && s.startYear < 1900)) {
            if (totalLen >= 90.0) return BridgeStructure.VIADUCT;
            if (totalLen >= 16.0) return BridgeStructure.ARCH;
        }
        if (s.isRailBridge) {
            if ("wood".equals(mat)) return BridgeStructure.TRESTLE;
            if (totalLen >= 140.0) return BridgeStructure.VIADUCT;
            if (totalLen >= 55.0) return BridgeStructure.TRUSS;
            return BridgeStructure.BEAM;
        }
        if (totalLen >= 420.0 && hw >= 6.0) return BridgeStructure.SUSPENSION;
        if (totalLen >= 240.0 && hw >= 5.0) return BridgeStructure.CABLE_STAYED;
        if (totalLen >= 160.0 && maxRise >= BRIDGE_HEIGHT) return BridgeStructure.VIADUCT;
        if ("steel".equals(mat) && totalLen >= 50.0) return BridgeStructure.TRUSS;
        return BridgeStructure.BEAM;
    }

    // ── CROSSING GUARD STATE ──────────────────────────────────
    // Deck bands (y ranges) of OTHER bridges crossing the column
    // currently being placed. Set by placeBridge, honoured by
    // clearAboveDeck so neither deck erases the other.
    private final ThreadLocal<List<int[]>> deckGuard =
        ThreadLocal.withInitial(ArrayList::new);
    /** Rises (blocks above ground) of bridges crossing the
     *  current column — lets pillar placement dodge lower decks. */
    private final ThreadLocal<List<Integer>> crossingRises =
        ThreadLocal.withInitial(ArrayList::new);
    private final Set<Long> crossLogged =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<Long> geomLogged =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    private BridgeGeometryTest.BlockWriter osmGeomWriter(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx, int bz){
        return new BridgeGeometryTest.BlockWriter(){
            @Override public void set(int x,int y,int z,
                    BlockState state){
                if(x!=bx||z!=bz)return;
                if(y<chunk.getMinBuildHeight()
                        ||y>=chunk.getMaxBuildHeight())
                    return;
                pos.set(x,y,z);
                setOwned(chunk,pos,state,false);}
            @Override public int minY(){
                return chunk.getMinBuildHeight();}
            @Override public int maxY(){
                return chunk.getMaxBuildHeight();}};
    }

    private static boolean inGuardBands(
            int y,List<int[]> bands){
        for(int[] b:bands)
            if(y>=b[0]&&y<=b[1])return true;
        return false;}

    // ── CONNECTOR BRIDGES (interchange ramps) ─────────────────
    // Way 850869297: bridge, railway=subway, service=siding, NO
    // layer tag — but its first node sits ON Line 3 (layer=2) and
    // its last node ON Line 2 (layer=4). It is the ramp between
    // the two decks. Untagged it defaulted to rise 8: below both,
    // connected to neither. Evidence rule again — the deck height
    // comes from the bridges it TOUCHES: anchor each endpoint to
    // the layered bridge sharing that node, then interpolate the
    // deck linearly along the way (+16 at one end -> +32 at the
    // other). An endpoint with no anchor ramps from ground (0).
    private final java.util.concurrent.ConcurrentHashMap<Long,int[]>
        connectorAnchorCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private int[] connectorAnchors(
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> allBridges){
        int[] c=connectorAnchorCache.get(s.osmId);
        if(c!=null)return c;
        int[] r=new int[]{
            endpointAnchorRise(s.startNode(),s,allBridges),
            endpointAnchorRise(s.endNode(),s,allBridges)};
        // RUN-10 FIX: cache only COMPLETE results. An anchor can
        // be "missing" merely because the neighbour bridge is not
        // in this chunk's local list yet — 850869297 got 16b->0b
        // frozen because Line 2 (611277268) arrived two minutes
        // later. Absence is PENDING, never truth: incomplete
        // results are recomputed until both ends resolve.
        if(r[0]>=0&&r[1]>=0)
            connectorAnchorCache.put(s.osmId,r);
        return r;}

    /** Rise (blocks) of another bridge sharing this node's
     *  coordinates, or -1. The shared node may be ANYWHERE in the
     *  other way (junctions are usually mid-way). Unlayered
     *  neighbours anchor at the default deck height, so ordinary
     *  road bridges split into several ways stay level across
     *  segment boundaries too. */
    private int endpointAnchorRise(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> allBridges){
        if(n==null||allBridges==null)return -1;
        final double EPS=2e-6; // ~0.2 m: same OSM node
        int best=-1;
        for(OsmStructureIndex.OsmStructure b:allBridges){
            if(b.osmId==s.osmId)continue;
            if(n.lat<b.minLat-EPS||n.lat>b.maxLat+EPS
                ||n.lon<b.minLon-EPS||n.lon>b.maxLon+EPS)
                continue;
            for(OsmStructureIndex.OsmNode bn:b.nodes)
                if(Math.abs(bn.lat-n.lat)<EPS
                        &&Math.abs(bn.lon-n.lon)<EPS){
                    best=Math.max(best,
                        OsmLayerRules.effectiveBridgeLayer(
                            b.layer)*BRIDGE_HEIGHT);
                    break;}
        }
        return best;}

    // ================================================================
    // BRIDGE COMMON HELPERS
    // ================================================================

    private void placeDeckSurface(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int deckY,int maxY,OsmStructureIndex.OsmStructure s,double dist,double hw){if(deckY>maxY)return;pos.set(bx,deckY,bz);if(s.isRailBridge){setOwned(chunk, pos,ROAD_GRAVEL,false);if(dist<0.8&&deckY+1<=maxY){pos.set(bx,deckY+1,bz);setOwned(chunk, pos,RAIL,false);}}else{setOwned(chunk, pos,roadSurf(s.subType,s.surface),false);if(config.buildingDetail>=2&&isMain(s.subType)&&markingsExistNow()){if(dist<0.3){pos.set(bx,deckY,bz);setOwned(chunk, pos,ROAD_MARKING_YELLOW,false);}else if(Math.abs(dist-hw)<0.4){pos.set(bx,deckY,bz);setOwned(chunk, pos,ROAD_MARKING_WHITE,false);}}}}
    private void clearAboveDeck(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int deckY,int maxY,boolean isRail,int clearHeight){
        // Headroom carve for THIS deck — but a crossing bridge's
        // deck band overhead is not "obstruction", it is the other
        // bridge. Skip guarded y-bands (see placeBridge).
        List<int[]> guard=deckGuard.get();
        int from=isRail?deckY+2:deckY+1;
        for(int h=from;h<=deckY+clearHeight;h++){
            if(h>maxY)break;
            if(inGuardBands(h,guard))continue;
            pos.set(bx,h,bz);
            if(!chunk.getBlockState(pos).isAir())
                setOwned(chunk, pos,AIR,false);}}
    private void fillRampSolid(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckBase,int deckRise,int maxRise){if(deckRise>0&&deckRise<maxRise)for(int y=sy;y<deckBase;y++){pos.set(bx,y,bz);BlockState e=chunk.getBlockState(pos);if(e.isAir())setOwned(chunk, pos,y<=0?Blocks.DEEPSLATE.defaultBlockState():Blocks.STONE.defaultBlockState(),false);}}
    private void placeStandardRailing(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,int maxY,int deckRise,BlockState railingBlock,BlockState deckBlock){if(deckRise>=2){if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk, pos,deckBlock,false);}if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk, pos,deckBlock,false);}if(deckY+1<=maxY){pos.set(bx,deckY+1,bz);setOwned(chunk, pos,railingBlock,false);}}else{pos.set(bx,sy,bz);setOwned(chunk, pos,SIDEWALK,false);clearSafe(chunk,pos,bx,bz,sy,1);}}
    private boolean isPillarBlocked(double lat,double lon,OsmStructureIndex.OsmStructure s,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways){
        for(OsmStructureIndex.OsmStructure road:roads){if(road.osmId==s.osmId)continue;if(road.distanceToLine(lat,lon)<=roadHWFor(road)*config.roadWidthScale)return true;}
        for(OsmStructureIndex.OsmStructure rail:railways){if(rail.osmId==s.osmId)continue;if(rail.distanceToLine(lat,lon)<=2.5)return true;}
        // A pillar may not land on a LOWER crossing bridge's deck
        // (upper metro line's pillar punching through the lower
        // line at an interchange). Real engineering puts the pier
        // beside the lower deck; we simply skip that column — the
        // next spacing slot lands clear of the crossing.
        int ownRise=OsmLayerRules.effectiveBridgeLayer(s.layer)*BRIDGE_HEIGHT;
        for(int r:crossingRises.get())
            if(r<ownRise)return true;
        return false;}
    private int pillarFootingY(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int fromY){int minY=chunk.getMinBuildHeight();int y=fromY;while(y>minY){pos.set(bx,y-1,bz);if(!isWaterOrAir(chunk.getBlockState(pos)))break;y--;}return y;}
    private void placeThickPillar(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckBase,int maxY,BlockState pillarBlock,boolean isMajor){int foot=pillarFootingY(chunk,pos,bx,bz,sy);for(int y=foot;y<=deckBase;y++){pos.set(bx,y,bz);if(isWaterOrAir(chunk.getBlockState(pos)))setOwned(chunk, pos,pillarBlock,false);}if(isMajor){int cx2=chunk.getPos().getMinBlockX(),cz2=chunk.getPos().getMinBlockZ();for(int dx=-1;dx<=0;dx++)for(int dz=-1;dz<=0;dz++){if(dx==0&&dz==0)continue;int nx=bx+dx,nz=bz+dz;int lx=nx-cx2,lz=nz-cz2;if(lx<0||lx>=16||lz<0||lz>=16)continue;int nFoot=pillarFootingY(chunk,pos,nx,nz,sy);for(int y=nFoot;y<=deckBase;y++){pos.set(nx,y,nz);if(isWaterOrAir(chunk.getBlockState(pos)))setOwned(chunk, pos,pillarBlock,false);}}}}
    private void placeStandardPillars(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckBase,int maxY,double dist,double hw,double totalLen,int deckRise,int maxRise,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing,BlockState pillarBlock){if(deckRise!=maxRise||totalLen<=10.0)return;if(Math.abs(dist-hw)>1.2)return;double along=distAlongLine(lat,lon,s,true);if((along%pillarSpacing)>=1.5)return;if(isPillarBlocked(lat,lon,s,roads,railways))return;int pilH=deckBase-sy;if(pilH<dynamicMinPillarHeight(deckBase,sy))return;placeThickPillar(chunk,pos,bx,bz,sy,deckBase,maxY,pillarBlock,false);}
    /**
     * Default beam pier. Three parts, all below the road:
     *   footing  — cobble pad, slightly wider than the deck
     *   shaft    — stone-brick legs at the edges (and centre
     *              on wide decks), never in the driving lane
     *   cap      — polished-andesite hammerhead under the
     *              full deck width
     */
    private void placeBeamPier(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,int deckBase,int maxY,
            double dist,double hw,double totalLen,
            int deckRise,int maxRise,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> roads,
            List<OsmStructureIndex.OsmStructure> railways,
            int pillarSpacing){
        if(deckRise!=maxRise||totalLen<=10.0)return;
        if(dist>hw+1.2)return;
        int span=Math.max(12,pillarSpacing);
        double along=distAlongLine(lat,lon,s,true);
        if((along%span)>=2.0)return;
        if(isPillarBlocked(lat,lon,s,roads,railways))return;
        int pilH=deckBase-sy;
        if(pilH<dynamicMinPillarHeight(deckBase,sy))return;
        int foot=pillarFootingY(chunk,pos,bx,bz,sy);
        int capTop=Math.min(maxY,deckBase);
        int capBot=Math.max(foot,deckBase-1);
        boolean onDeck=dist<=hw+0.05;
        boolean shaft=dist<0.9
            ||Math.abs(dist-hw)<1.2
            ||(hw>=5.0&&Math.abs(dist-hw*0.5)<0.9);
        if(dist<=hw+1.2){
            int fTop=Math.min(foot+1,capBot);
            for(int y=foot;y<=fTop;y++){
                pos.set(bx,y,bz);
                if(isWaterOrAir(chunk.getBlockState(pos)))
                    setOwned(chunk,pos,COBBLESTONE,false);}}
        if(shaft&&onDeck){
            int shaftTop=capBot-1;
            for(int y=foot+2;y<=shaftTop;y++){
                pos.set(bx,y,bz);
                if(isWaterOrAir(chunk.getBlockState(pos)))
                    setOwned(chunk,pos,BRIDGE_PILLAR,false);}}
        if(onDeck){
            for(int y=capBot;y<=capTop;y++){
                pos.set(bx,y,bz);
                setOwned(chunk,pos,POLISHED_ANDESITE,false);}}}

    // ================================================================
    // ALL BRIDGE TYPES
    // ================================================================

    /** True when a man_made=bridge outline (suspension / cable-
     *  stayed) already owns this column. Carriageway beam piers
     *  must not stand in the lake next to those pylons. */
    private boolean specialSpanOwnsSupports(
            double lat,double lon,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> allBridges){
        if(allBridges==null)return false;
        for(OsmStructureIndex.OsmStructure b:allBridges){
            if(b.osmId==s.osmId)continue;
            if(!"bridge".equals(b.subType))continue;
            if(b.bridgeStructure!=BridgeStructure.SUSPENSION
                    &&b.bridgeStructure!=BridgeStructure.CABLE_STAYED)
                continue;
            double bHw=b.explicitWidth>0
                ?Math.min(b.explicitWidth/2.0,30.0)
                :20.0;
            if(b.distanceToLine(lat,lon)<=bHw+2.0)
                return true;}
        return false;}
    /**
     * True when this column is on a highway-bridge parapet
     * and not in the traffic interior. False = skip pylons.
     * null = no carriageway nearby, use outline offset.
     */
    private Boolean carriagewayParapet(
            double lat,double lon,
            OsmStructureIndex.OsmStructure outline,
            List<OsmStructureIndex.OsmStructure> allBridges){
        if(allBridges==null)return null;
        boolean saw=false, edge=false, interior=false;
        for(OsmStructureIndex.OsmStructure b:allBridges){
            if(b.osmId==outline.osmId)continue;
            if(b.type!=OsmStructureIndex.StructureType.BRIDGE)
                continue;
            if("bridge".equals(b.subType))continue;
            double bHw=(b.explicitWidth>0
                ?Math.min(b.explicitWidth/2.0,30.0)
                :roadHW(b.subType!=null?b.subType:"secondary",
                    b.lanes))*config.roadWidthScale;
            double d=b.distanceToLine(lat,lon);
            if(d>bHw+8.0)continue;
            saw=true;
            if(d<=bHw-1.0)interior=true;
            if(Math.abs(d-bHw)<1.8)edge=true;}
        if(!saw)return null;
        return !interior && edge;}

    private void placeBridgeBeam(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing,List<OsmStructureIndex.OsmStructure> allBridges){
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            if(Math.abs(dist-hw)<0.6&&deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,5);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            if(!specialSpanOwnsSupports(lat,lon,s,allBridges))
                placeBeamPier(chunk,pos,bx,bz,sy,deckBase,maxY,dist,hw,totalLen,deckRise,maxRise,s,lat,lon,roads,railways,pillarSpacing);
        }else if(dist<=hw+1.5)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_RAILING,BRIDGE_DECK);
    }

    private void placeBridgeArch(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,double archSpan,int pillarSpacing){
        if(dist>hw+1.5)return;
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,5);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
        }else
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_RAILING,BRIDGE_DECK);
        if(deckRise!=maxRise||deckBase<=sy)return;
        double along=distAlongLine(lat,lon,s,true);
        double posInSpan=along%archSpan;
        boolean abutment=posInSpan<2.0||posInSpan>archSpan-2.0;
        boolean atSide=Math.abs(dist-hw)<1.5;
        if(abutment){
            placeBeamPier(chunk,pos,bx,bz,sy,deckBase,maxY,dist,hw,totalLen,deckRise,maxRise,s,lat,lon,roads,railways,Math.max(4,(int)archSpan));
            return;
        }
        if(dist>hw)return;
        double t=posInSpan/archSpan;
        double archFrac=4.0*t*(1.0-t);
        int maxArchDepth=Math.min(deckBase-sy,8);
        int archRise=(int)Math.round(archFrac*maxArchDepth);
        int archY=deckBase-1-archRise;
        if(atSide){
            if(archY>=sy&&archY<=maxY){
                pos.set(bx,archY,bz);
                if(isWaterOrAir(chunk.getBlockState(pos)))
                    setOwned(chunk,pos,BRIDGE_ARCH,false);}
            for(int y=archY+1;y<deckBase;y++){
                if(y<sy||y>maxY)continue;
                pos.set(bx,y,bz);
                if(isWaterOrAir(chunk.getBlockState(pos)))
                    setOwned(chunk,pos,BRIDGE_STONE,false);}
        }
    }

    private void placeBridgeTruss(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing){
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,7);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            placeBeamPier(chunk,pos,bx,bz,sy,deckBase,maxY,dist,hw,totalLen,deckRise,maxRise,s,lat,lon,roads,railways,pillarSpacing);
            if(deckRise==maxRise&&Math.abs(dist-hw)<1.0){
                int trussH=5;
                double along=distAlongLine(lat,lon,s,true);
                int ab=(int)along;
                for(int ty=1;ty<=trussH;ty++){
                    int trY=deckY+ty;if(trY>maxY)break;
                    pos.set(bx,trY,bz);
                    if(ab%2==0){setOwned(chunk,pos,BRIDGE_TRUSS,false);continue;}
                    if(ty==((ab/2)%trussH)+1)setOwned(chunk,pos,BRIDGE_TRUSS,false);}
                int topY=deckY+trussH;
                if(topY<=maxY){pos.set(bx,topY,bz);setOwned(chunk,pos,BRIDGE_TRUSS,false);}
            }
        }else if(dist<=hw+1.5)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_TRUSS,BRIDGE_DECK);
    }

    private void placeBridgeSuspension(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int towerH,int pillarSpacing){
        boolean atEdge=Math.abs(dist-hw)<1.2;
        boolean onDeck=dist<=hw;
        if(onDeck){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,towerH+2);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
        }else if(dist<=hw+1.5)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_CABLE,BRIDGE_DECK);
        if(deckRise!=maxRise)return;
        double along=distAlongLine(lat,lon,s,true);
        double q1=totalLen*0.20,q3=totalLen*0.80;
        boolean atTower=Math.abs(along-q1)<3.0||Math.abs(along-q3)<3.0;
        // pylons on the parapet, never in the lane
        if(atTower&&atEdge){
            int foot=pillarFootingY(chunk,pos,bx,bz,sy);
            int top=Math.min(maxY,deckY+towerH);
            for(int y=foot;y<=top;y++){
                pos.set(bx,y,bz);setOwned(chunk,pos,BRIDGE_TOWER,false);}
            if(top+1<=maxY){pos.set(bx,top+1,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
        }
        if(!atEdge)return;
        double nt=Math.abs(along-q1)<Math.abs(along-q3)?q1:q3;
        double hs=Math.max(1,totalLen*0.25);
        double t=Math.min(1.0,Math.abs(along-nt)/hs);
        double sf=Math.cosh(2.0*t-1.0)/Math.cosh(1.0);
        int sag=(int)Math.round((1.0-sf)*(towerH-2));
        int cableY=Math.max(deckY+1,deckY+towerH-sag);
        if(cableY<=maxY){pos.set(bx,cableY,bz);setOwned(chunk,pos,BRIDGE_CABLE,false);}
        if(along>q1&&along<q3&&((int)along)%2==0)
            for(int hy=deckY+1;hy<cableY;hy++){
                if(hy>maxY)break;
                pos.set(bx,hy,bz);
                if(chunk.getBlockState(pos).isAir())
                    setOwned(chunk,pos,BRIDGE_CABLE,false);}
    }

    private void placeBridgeCableStayed(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int towerH,int pillarSpacing){
        boolean atEdge=Math.abs(dist-hw)<1.2;
        boolean outer=Math.abs(dist-(hw+1.8))<1.2;
        boolean onDeck=dist<=hw;
        if(onDeck){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,towerH+2);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
        }else if(dist<=hw+2.2)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_CABLE,BRIDGE_DECK);
        if(deckRise!=maxRise)return;
        double along=distAlongLine(lat,lon,s,true);
        double[] pp=totalLen>180?new double[]{totalLen*0.33,totalLen*0.67}:new double[]{totalLen*0.5};
        boolean atTower=false;
        for(double pylonPos:pp)if(Math.abs(along-pylonPos)<3.0)atTower=true;
        // pylons sit OUTSIDE the roadway
        if(atTower&&outer){
            int foot=pillarFootingY(chunk,pos,bx,bz,sy);
            int top=Math.min(maxY,deckY+towerH);
            for(int y=foot;y<=top;y++){
                pos.set(bx,y,bz);setOwned(chunk,pos,BRIDGE_TOWER,false);}
            if(top+1<=maxY){pos.set(bx,top+1,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
        }
        if(atTower&&onDeck){
            // crossbeam over the road at tower
            int top=Math.min(maxY,deckY+towerH);
            if(top<=maxY){pos.set(bx,top,bz);setOwned(chunk,pos,BRIDGE_TOWER,false);}
            if(deckBase>sy){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_TOWER,false);}
        }
        if(!atEdge&&!outer)return;
        double np=pp[0];
        for(double p:pp)if(Math.abs(along-p)<Math.abs(along-np))np=p;
        double mcr=totalLen/(pp.length+1);
        double t=Math.min(1.0,Math.abs(along-np)/Math.max(1,mcr));
        int cableY=Math.max(deckY+1,Math.min(deckY+towerH,deckY+(int)Math.round((1.0-t)*(towerH-1))+1));
        if(cableY<=maxY){pos.set(bx,cableY,bz);setOwned(chunk,pos,BRIDGE_CABLE,false);}
        if(((int)along)%2==0)
            for(int hy=deckY+1;hy<cableY;hy++){
                if(hy>maxY)break;
                pos.set(bx,hy,bz);
                if(chunk.getBlockState(pos).isAir())
                    setOwned(chunk,pos,BRIDGE_CABLE,false);}
    }

    private void placeBridgeViaduct(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing){
        double spanLen=Math.max(10,pillarSpacing);
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,5);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
        }else if(dist<=hw+1.5)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,STONE_WALL,BRIDGE_STONE);
        if(deckRise!=maxRise||deckBase<=sy||dist>hw+1.2)return;
        double along=distAlongLine(lat,lon,s,true);
        double pis=along%spanLen;
        boolean pier=pis<2.0;
        if(pier){
            placeBeamPier(chunk,pos,bx,bz,sy,deckBase,maxY,dist,hw,totalLen,deckRise,maxRise,s,lat,lon,roads,railways,Math.max(4,(int)spanLen));
            return;
        }
        if(dist>hw)return;
        boolean atSide=Math.abs(dist-hw)<1.5;
        if(!atSide)return;
        double t=Math.sin(((pis-2.0)/Math.max(1,spanLen-4.0))*Math.PI);
        int ar=(int)Math.round(t*Math.min(4,deckBase-sy));
        for(int ay=0;ay<ar;ay++){
            int aY=deckBase-1-ay;
            if(aY<sy||aY>maxY)continue;
            pos.set(bx,aY,bz);
            if(isWaterOrAir(chunk.getBlockState(pos)))
                setOwned(chunk,pos,BRIDGE_ARCH,false);}
    }

    private void placeBridgePedestrian(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon){
        double phw=Math.max(hw,1.5);
        if(dist>phw+0.6)return;
        if(dist<=phw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,false,3);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            if(deckRise==maxRise&&Math.abs(dist-phw)<0.8){
                double along=distAlongLine(lat,lon,s,true);
                if((int)along%4<1){
                    int foot=pillarFootingY(chunk,pos,bx,bz,sy);
                    for(int y=foot;y<deckBase;y++){
                        pos.set(bx,y,bz);
                        if(isWaterOrAir(chunk.getBlockState(pos)))
                            setOwned(chunk,pos,OAK_LOG,false);}}}
        }else{
            if(deckRise>=2){
                if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
                if(deckY+1<=maxY){pos.set(bx,deckY+1,bz);setOwned(chunk,pos,OAK_FENCE,false);}}}
    }

    private void placeBridgeRope(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon){
        double rhw=Math.max(hw,1.0);
        if(dist>rhw+0.6)return;
        int sagOff=0;
        if(deckRise==maxRise&&totalLen>0){
            double along=distAlongLine(lat,lon,s,true);
            sagOff=-(int)Math.round(Math.sin((along/totalLen)*Math.PI)*2.0);}
        int sdY=Math.max(sy,deckY+sagOff);
        if(dist<=rhw){
            if(sdY<=maxY){pos.set(bx,sdY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            clearAboveDeck(chunk,pos,bx,bz,sdY,maxY,false,3);
            if(deckRise==maxRise){
                double along=distAlongLine(lat,lon,s,true);
                if((along<3.0||along>totalLen-3.0)&&dist<0.8)
                    for(int ty=1;ty<=3;ty++){
                        int tY=sdY+ty;if(tY>maxY)break;
                        pos.set(bx,tY,bz);setOwned(chunk,pos,OAK_LOG,false);}}
        }else{
            if(sdY<=maxY){pos.set(bx,sdY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            if(sdY+1<=maxY){pos.set(bx,sdY+1,bz);setOwned(chunk,pos,BRIDGE_ROPE,false);}}
    }

    private void placeBridgeAqueduct(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,int pillarSpacing){
        if(dist>hw+1.0)return;
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
            if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
            if(deckY+1<=maxY){
                pos.set(bx,deckY+1,bz);
                if(dist<hw*0.6)setOwned(chunk,pos,BRIDGE_WATER,false);
                else if(Math.abs(dist-hw)<0.5)setOwned(chunk,pos,BRIDGE_STONE,false);}
            clearAboveDeck(chunk,pos,bx,bz,deckY+1,maxY,false,2);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            placeBeamPier(chunk,pos,bx,bz,sy,deckBase,maxY,dist,hw,totalLen,deckRise,maxRise,s,lat,lon,List.of(),List.of(),pillarSpacing);
        }else{
            if(deckRise>=2){
                if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
                if(deckY+1<=maxY){pos.set(bx,deckY+1,bz);setOwned(chunk,pos,STONE_WALL,false);}}}
    }

    private void placeBridgeMovable(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int towerH){
        boolean onDeck=dist<=hw;
        boolean outer=Math.abs(dist-(hw+2.0))<1.2;
        boolean atEdge=Math.abs(dist-hw)<1.2;
        if(onDeck){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            double along=distAlongLine(lat,lon,s,true);
            boolean isCentre=along>totalLen*0.35&&along<totalLen*0.65;
            if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,isCentre?YELLOW_CONCRETE:roadSurf(s.subType,s.surface),false);}
            int mH=Math.min(towerH,10);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,mH);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            if(deckRise==maxRise&&isCentre&&dist<hw*0.3)
                for(int ty=1;ty<=3;ty++){
                    int tY=deckY+ty;if(tY>maxY)break;
                    pos.set(bx,tY,bz);setOwned(chunk,pos,GRAY_CONCRETE,false);}
        }else if(dist<=hw+1.5)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_RAILING,BRIDGE_DECK);
        if(deckRise!=maxRise)return;
        double along=distAlongLine(lat,lon,s,true);
        boolean nT1=Math.abs(along-totalLen*0.33)<4.0,nT2=Math.abs(along-totalLen*0.67)<4.0;
        int mH=Math.min(towerH,10);
        // lift towers outside the roadway
        if((nT1||nT2)&&outer){
            int foot=pillarFootingY(chunk,pos,bx,bz,sy);
            int top=Math.min(maxY,deckY+mH);
            for(int y=foot;y<=top;y++){
                pos.set(bx,y,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
            for(int arm=mH-1;arm<=mH;arm++){
                int aY=deckY+arm;if(aY>maxY)break;
                pos.set(bx,aY,bz);setOwned(chunk,pos,BRIDGE_TRUSS,false);}
        }
        if((nT1||nT2)&&onDeck){
            int top=Math.min(maxY,deckY+mH);
            if(top<=maxY){pos.set(bx,top,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
        }
    }

    private void placeBridgeBoardwalk(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon){
        double bwHw=Math.max(hw,1.5);
        if(dist>bwHw+0.3)return;
        int bwDY=sy+1;if(bwDY>maxY)return;
        if(dist<=bwHw){
            pos.set(bx,bwDY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);
            clearAboveDeck(chunk,pos,bx,bz,bwDY,maxY,false,3);
            double along=distAlongLine(lat,lon,s,true);
            if((int)along%4==0&&Math.abs(dist-bwHw)<0.8){
                int foot=pillarFootingY(chunk,pos,bx,bz,sy);
                for(int y=foot;y<bwDY;y++){
                    pos.set(bx,y,bz);
                    if(isWaterOrAir(chunk.getBlockState(pos)))
                        setOwned(chunk,pos,OAK_LOG,false);}}
        }
    }

    private void placeBridgeCantilever(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing){
        boolean onDeck=dist<=hw;
        boolean outer=Math.abs(dist-(hw+1.8))<1.2;
        boolean atEdge=Math.abs(dist-hw)<1.2;
        if(onDeck){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_DECK,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,6);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
        }else if(dist<=hw+2.2)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,BRIDGE_RAILING,BRIDGE_DECK);
        if(deckRise!=maxRise||deckBase<=sy)return;
        double along=distAlongLine(lat,lon,s,true);
        double p1=totalLen*0.25,p2=totalLen*0.75;
        double np=Math.abs(along-p1)<Math.abs(along-p2)?p1:p2;
        double dtp=Math.abs(along-np);
        double hs=totalLen*0.25;
        double taper=1.0-Math.min(1.0,dtp/hs);
        int sd=(int)Math.round(taper*Math.min(6,deckBase-sy));
        if(dtp<3.0&&outer){
            int foot=pillarFootingY(chunk,pos,bx,bz,sy);
            for(int y=foot;y<=deckBase;y++){
                pos.set(bx,y,bz);
                if(isWaterOrAir(chunk.getBlockState(pos)))
                    setOwned(chunk,pos,BRIDGE_PILLAR,false);}
        }
        if(dtp<3.0&&onDeck){
            pos.set(bx,deckBase,bz);setOwned(chunk,pos,POLISHED_ANDESITE,false);
        }
        if(atEdge&&sd>0)
            for(int dy=0;dy<sd;dy++){
                int uY=deckBase-1-dy;
                if(uY<sy||uY>maxY)continue;
                pos.set(bx,uY,bz);
                if(isWaterOrAir(chunk.getBlockState(pos)))
                    setOwned(chunk,pos,BRIDGE_TRUSS,false);}
    }

    private void placeBridgeCovered(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing){
        if(dist>hw+1.0)return;
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            placeBeamPier(chunk,pos,bx,bz,sy,deckBase,maxY,dist,hw,totalLen,deckRise,maxRise,s,lat,lon,roads,railways,pillarSpacing);
            if(deckRise==maxRise){
                boolean isEdge=Math.abs(dist-hw)<1.0;
                double along=distAlongLine(lat,lon,s,true);
                int ab=(int)along;
                if(isEdge){
                    for(int wy=1;wy<=3;wy++){
                        int wY=deckY+wy;if(wY>maxY)break;
                        pos.set(bx,wY,bz);
                        if(wy==2&&ab%4>=1&&ab%4<=2)setOwned(chunk,pos,AIR,false);
                        else setOwned(chunk,pos,BRIDGE_WOOD,false);}
                }else{
                    for(int wy=1;wy<=4;wy++){
                        int aY=deckY+wy;if(aY>maxY)break;
                        pos.set(bx,aY,bz);setOwned(chunk,pos,AIR,false);}
                }
                int roofRise=(int)Math.round((1.0-dist/Math.max(0.5,hw))*2);
                int roofY=deckY+4+roofRise;
                if(roofY<=maxY){pos.set(bx,roofY,bz);setOwned(chunk,pos,DARK_OAK_PLANKS,false);}
            }
        }
    }

    private void placeBridgeLowWaterCrossing(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,double dist,double hw,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon){
        double lwcHw=Math.max(hw,2.0);
        if(dist>lwcHw)return;
        if(sy<=maxY){pos.set(bx,sy,bz);setOwned(chunk,pos,SMOOTH_STONE,false);}
        for(int cy=1;cy<=2;cy++){
            if(sy+cy>maxY)break;
            pos.set(bx,sy+cy,bz);
            BlockState e=chunk.getBlockState(pos);
            if(!e.isAir()&&!isWaterBlock(e))setOwned(chunk,pos,AIR,false);}
    }

    private void placeBridgeTrestle(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing){
        if(dist<=hw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            placeDeckSurface(chunk,pos,bx,bz,deckY,maxY,s,dist,hw);
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,s.isRailBridge,4);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            if(deckRise==maxRise&&deckBase>sy){
                double along=distAlongLine(lat,lon,s,true);
                int bs2=Math.max(5,pillarSpacing/3);
                double pis=along%bs2;
                if(pis<1.5){
                    boolean post=Math.abs(dist-hw)<1.0||dist<0.8;
                    if(post){
                        int foot=pillarFootingY(chunk,pos,bx,bz,sy);
                        for(int y=foot;y<deckBase;y++){
                            pos.set(bx,y,bz);
                            if(isWaterOrAir(chunk.getBlockState(pos)))
                                setOwned(chunk,pos,OAK_LOG,false);}}
                    pos.set(bx,deckBase,bz);setOwned(chunk,pos,STRIPPED_OAK_LOG,false);
                }
            }
        }else if(dist<=hw+1.5)
            placeStandardRailing(chunk,pos,bx,bz,sy,deckY,deckBase,maxY,deckRise,OAK_FENCE,BRIDGE_WOOD);
    }

    private void placeBridgeFloating(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,double dist,double hw,double totalLen,double dfn,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon){
        double fhw=Math.max(hw,2.0);
        if(dist>fhw+0.5)return;
        if(dist<=fhw){
            if(sy<=maxY){pos.set(bx,sy,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            double along=distAlongLine(lat,lon,s,true);
            if(((int)along)%5==0&&dist<fhw-0.5&&sy-1>=chunk.getMinBuildHeight()){
                pos.set(bx,sy-1,bz);
                if(isWaterBlock(chunk.getBlockState(pos))||chunk.getBlockState(pos).isAir())
                    setOwned(chunk,pos,BRIDGE_PONTOON,false);}
            clearAboveDeck(chunk,pos,bx,bz,sy,maxY,false,3);
        }else{
            if(sy<=maxY){pos.set(bx,sy,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            if(sy+1<=maxY){pos.set(bx,sy+1,bz);setOwned(chunk,pos,BRIDGE_ROPE,false);}}
    }

    private void placeBridgeSimpleSuspension(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,int towerH){
        double rhw=Math.max(hw,1.5);
        if(dist>rhw+0.6)return;
        double along=distAlongLine(lat,lon,s,true);
        int sagOff=0;
        if(totalLen>0)
            sagOff=-(int)Math.round(Math.sin((along/totalLen)*Math.PI)*Math.min(4,towerH/4));
        int sdY=Math.max(sy,deckY+sagOff);
        if(dist<=rhw){
            if(sdY<=maxY){pos.set(bx,sdY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            clearAboveDeck(chunk,pos,bx,bz,sdY,maxY,false,4);
            // end posts only, on the edges
            if((along<4.0||along>totalLen-4.0)&&Math.abs(dist-rhw)<0.8){
                int pH=Math.min(6,towerH/3);
                for(int ty=1;ty<=pH;ty++){
                    int tY=sdY+ty;if(tY>maxY)break;
                    pos.set(bx,tY,bz);setOwned(chunk,pos,OAK_LOG,false);}}
            if(Math.abs(dist-rhw)<0.6){
                int rY=sdY+2;
                if(rY<=maxY){pos.set(bx,rY,bz);setOwned(chunk,pos,BRIDGE_ROPE,false);}}
        }else{
            if(sdY<=maxY){pos.set(bx,sdY,bz);setOwned(chunk,pos,BRIDGE_WOOD,false);}
            if(sdY+1<=maxY){pos.set(bx,sdY+1,bz);setOwned(chunk,pos,BRIDGE_ROPE,false);}}
    }

    private void placeBridgeHumpback(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon,List<OsmStructureIndex.OsmStructure> roads,List<OsmStructureIndex.OsmStructure> railways,int pillarSpacing){
        if(dist>hw+1.5)return;
        double along=distAlongLine(lat,lon,s,true);
        double af=Math.sin((along/Math.max(1,totalLen))*Math.PI);
        int ar=(int)Math.round(af*Math.min(6,maxRise+2));
        int hdY=sy+ar;if(hdY>maxY)return;
        if(dist<=hw){
            pos.set(bx,hdY,bz);setOwned(chunk,pos,BRIDGE_STONE,false);
            boolean atSide=Math.abs(dist-hw)<1.2;
            for(int fy=sy;fy<hdY;fy++){
                if(fy>maxY)break;
                pos.set(bx,fy,bz);
                BlockState e=chunk.getBlockState(pos);
                if(isWaterOrAir(e)){
                    double ff=1.0-af;
                    if(atSide&&fy<sy+(int)(ff*(hdY-sy))+1)
                        setOwned(chunk,pos,BRIDGE_ARCH,false);}}
            clearAboveDeck(chunk,pos,bx,bz,hdY,maxY,s.isRailBridge,3);
        }else{
            if(hdY<=maxY){pos.set(bx,hdY,bz);setOwned(chunk,pos,BRIDGE_STONE,false);}
            if(hdY+1<=maxY){pos.set(bx,hdY+1,bz);setOwned(chunk,pos,STONE_WALL,false);}}
    }

    private void placeBridgeClapper(ChunkAccess chunk,BlockPos.MutableBlockPos pos,int bx,int bz,int sy,int deckY,int deckBase,double dist,double hw,double totalLen,double dfn,int maxRise,int deckRise,int maxY,OsmStructureIndex.OsmStructure s,double lat,double lon){
        double chw=Math.max(hw,2.0);
        if(dist>chw+0.3)return;
        if(dist<=chw){
            if(deckBase>sy&&deckBase<=maxY){pos.set(bx,deckBase,bz);setOwned(chunk,pos,SMOOTH_STONE,false);}
            if(deckY<=maxY){pos.set(bx,deckY,bz);setOwned(chunk,pos,SMOOTH_STONE,false);}
            clearAboveDeck(chunk,pos,bx,bz,deckY,maxY,false,3);
            fillRampSolid(chunk,pos,bx,bz,sy,deckBase,deckRise,maxRise);
            if(deckRise==maxRise&&deckBase>sy){
                double along=distAlongLine(lat,lon,s,true);
                if((int)along%5==0&&Math.abs(dist-chw)<1.0){
                    int foot=pillarFootingY(chunk,pos,bx,bz,sy);
                    for(int y=foot;y<deckBase;y++){
                        pos.set(bx,y,bz);
                        if(isWaterOrAir(chunk.getBlockState(pos)))
                            setOwned(chunk,pos,COBBLESTONE,false);}
                    pos.set(bx,deckBase,bz);setOwned(chunk,pos,SMOOTH_STONE,false);}
            }
        }
    }

    // ================================================================
    // BRIDGE INFLUENCE
    // ================================================================

    private enum BridgeInfluence{NONE,OWN_WAY,RAMP,UNDER}

    private BridgeInfluence getBridgeInfluence(
            OsmStructureIndex.OsmStructure bridge,
            double lat,double lon,long wayOsmId,
            double roadWidthScale){
        double bHw=roadHW(
            bridge.subType!=null
            ?bridge.subType:"secondary",
            bridge.lanes)*roadWidthScale;
        if(bridge.distanceToLine(lat,lon)>bHw+1.5)
            return BridgeInfluence.NONE;
        double totalLen=bridgeTotalLength(bridge);
        double dfn=Math.min(
            distAlongLine(lat,lon,bridge,true),
            distAlongLine(lat,lon,bridge,false));
        int maxRise=OsmLayerRules
            .effectiveBridgeLayer(bridge.layer)
            *BRIDGE_HEIGHT;
        int deckRise=computeDeckRise(
            dfn,totalLen,maxRise);
        if(deckRise==0)return BridgeInfluence.NONE;
        if(bridge.osmId!=0&&wayOsmId!=0
                &&bridge.osmId==wayOsmId)
            return BridgeInfluence.OWN_WAY;
        if(deckRise<maxRise)
            return BridgeInfluence.RAMP;
        return BridgeInfluence.UNDER;}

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
            if(b.containsPoint(lat,lon))
                return true;
        return false;}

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
            if (!b.containsPoint(lat, lon)) continue;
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

    private int computeDeckRise(double distFromNearest,
            double totalLength,int maxRise){
        if(totalLength<=10.0)return 0;
        double rampLengthM=Math.min(
            totalLength*0.3,35.0);
        double segM=rampLengthM/maxRise;
        if(distFromNearest>=rampLengthM)return maxRise;
        return Math.max(0,Math.min(maxRise-1,
            (int)(distFromNearest/segM)));}

    // ================================================================
    // ROAD / RAILWAY / TUNNEL / PASSAGE
    // ================================================================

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
        SurfaceCovers.placeAvalancheGalleryOverlay(
            osmColumnWriter(chunk,pos,bx,bz),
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
            if(r.indoorUpperLevel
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
            for(OsmStructureIndex.OsmStructure bridge:
                    bridges){
                BridgeInfluence inf=getBridgeInfluence(
                    bridge,lat,lon,best.osmId,
                    config.roadWidthScale);
                switch(inf){
                    case OWN_WAY,RAMP->{return;}
                    case UNDER,NONE->{}}}
            if(best.type==OsmStructureIndex
                    .StructureType.FOOTWAY
                ||best.type==OsmStructureIndex
                    .StructureType.CYCLEWAY){
                placeFootway(chunk,pos,bx,bz,sy,
                    best,bridges,lat,lon);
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
                            ROAD_MARKING_WHITE,false);}}}
            applyAvalancheGalleryIfNeeded(
                chunk,pos,bx,bz,sy,best,
                lat,lon,hw,false);
            return;}

        if(bestSw!=null){
            activeStructure.set(bestSw);
            boolean underBridge=false;
            for(OsmStructureIndex.OsmStructure bridge:
                    bridges){
                BridgeInfluence inf=getBridgeInfluence(
                    bridge,lat,lon,bestSw.osmId,
                    config.roadWidthScale);
                switch(inf){
                    case OWN_WAY,RAMP->{return;}
                    case UNDER->underBridge=true;
                    case NONE->{}}}
            if(!underBridge){
                pos.set(bx,sy,bz);
                setOwned(chunk, pos,SIDEWALK,false);
                clearSafe(chunk,pos,bx,bz,sy,1);}}}

    private void placeRailway(ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            List<OsmStructureIndex.OsmStructure> bridges,
            List<OsmStructureIndex.OsmStructure>
                surfaceWays,
            boolean waterAbove,
            double lat,double lon){
        if(s.indoorUpperLevel)return;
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
        for(OsmStructureIndex.OsmStructure bridge:
                bridges){
            BridgeInfluence inf=getBridgeInfluence(
                bridge,lat,lon,s.osmId,
                config.roadWidthScale);
            switch(inf){
                case OWN_WAY,RAMP->{return;}
                default->{}}}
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
            if(dist<0.8){
                pos.set(bx,sy+1,bz);
                setOwned(chunk, pos,RAIL,false);}
            else if(!s.buildingPassage)
                clearSafe(chunk,pos,bx,bz,sy,1);}
        applyAvalancheGalleryIfNeeded(
            chunk,pos,bx,bz,sy,s,lat,lon,2.5,true);}

    // ── BUILDING STAIR PLAN CACHE ─────────────────────────────────────────
    private static final int[] NO_BUILDING_STAIR_PLAN = new int[]{Integer.MIN_VALUE};
    private final java.util.concurrent.ConcurrentHashMap<Long, int[]> buildingStairPlanCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, int[]> buildingPlanYCache =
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



    private SurfaceCovers.ColumnWriter osmColumnWriter(
            ChunkAccess chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz){
        return new SurfaceCovers.ColumnWriter(){
            @Override public void set(int y,BlockState st){
                pos.set(bx,y,bz);
                setOwned(chunk,pos,st,false);}
            @Override public BlockState get(int y){
                pos.set(bx,y,bz);
                return chunk.getBlockState(pos);}
            @Override public int minY(){
                return chunk.getMinBuildHeight();}
            @Override public int maxY(){
                return chunk.getMaxBuildHeight();}};
    }











    private static boolean isStepsWay(
            OsmStructureIndex.OsmStructure s){
        return s!=null&&s.subType!=null
            &&"steps".equalsIgnoreCase(s.subType.trim());}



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
            if(w.osmId==self.osmId)continue;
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
                if(Math.abs(wn.lat-n.lat)<EPS
                        &&Math.abs(wn.lon-n.lon)<EPS)
                    return true;}
        return false;}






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
        if (isBuriedRoute(s)) return 0;
        if (s.underground && s.type==OsmStructureIndex.StructureType.BUILDING_PART)return 2;
        if (s.tunnel || s.underground) {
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

    public void placeSingleBlock(LevelChunk chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure>
            allStructures){
        var lights=new RouteBatch();
        placeSingleBlock(chunk,pos,bx,bz,surfaceY,s,lat,lon,allStructures,lights);
        if(allStructures!=null){
            int ground=findSolidGround(chunk,pos,bx,bz,surfaceY);
            for(var route:allStructures)if(isBuriedRoute(route)){
                activeStructure.set(route);
                repairBuriedRouteCore(chunk,pos,route,routeWork(route,allStructures,lights),lights,
                    bx,bz,ground,lat,lon);
            }
        }
        activeStructure.remove();
        finishUndergroundLighting(chunk,lights);
    }
    private record IndoorFloor(OsmStructureIndex.OsmStructure owner,BlockState floor,BlockState rail,int rank){}
    static final class RouteBatch {
        private final java.util.Map<UndergroundRooms.Detail,IndoorFloor> indoor=new java.util.HashMap<>();
        private final java.util.IdentityHashMap<OsmStructureIndex.OsmStructure,UndergroundGrade> grades=new java.util.IdentityHashMap<>();
        private final java.util.Map<BlockPos,LampSite> sites=new java.util.LinkedHashMap<>();
        private final java.util.Set<BlockPos> carvedBores=new java.util.HashSet<>();
        private final java.util.IdentityHashMap<OsmStructureIndex.OsmStructure,RouteWork> work=new java.util.IdentityHashMap<>();
        private final java.util.IdentityHashMap<OsmStructureIndex.OsmStructure,RouteProfile> profiles=
            new java.util.IdentityHashMap<>();
    }
    void placeSingleBlock(LevelChunk chunk,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int surfaceY,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure>
            allStructures,RouteBatch batch){
        activeStructure.set(s);
        int groundY=findSolidGround(chunk,pos,
            bx,bz,surfaceY);
        if(isBuriedRoute(s)){
            var profile=routeWork(s,allStructures,batch);
            routeColumn(chunk,pos,s,profile,batch,bx,bz,groundY,lat,lon);
            return;
        }
        if(hasBasement(s) || (s.underground && (s.type==OsmStructureIndex.StructureType.BUILDING
                || s.type==OsmStructureIndex.StructureType.BUILDING_PART))){
            if(config.buildings)buriedColumn(chunk,pos,s,buriedPlan(s,allStructures),allStructures,batch,bx,bz,groundY,lat,lon);
            if(s.underground)return;
        }
        if(s.underground){
            if(isBuriedBarrierFeature(s) && isBuriedFeatureEnabled(s))
                buriedBarrierColumn(chunk,pos,s,groundY,bx,bz,lat,lon);
            if(allStructures!=null)for(var route:allStructures)if(isBuriedRoute(route)){
                activeStructure.set(route);
                repairBuriedRouteCore(chunk,pos,route,routeWork(route,allStructures,batch),batch,
                    bx,bz,groundY,lat,lon);
            }
            activeStructure.set(s);
            return; // Never leak unsupported underground features back onto the surface.
        }
        int bridgeY=findWaterSurface(chunk,pos,
            bx,bz,Math.max(surfaceY,groundY));
        boolean waterCol=bridgeY>groundY;
        List<OsmStructureIndex.OsmStructure>
            roads=new ArrayList<>(),
            bridges=new ArrayList<>(),
            railways=new ArrayList<>(),
            surfaceWays=new ArrayList<>(),
            aboveGroundBuildings=new ArrayList<>();
        for(OsmStructureIndex.OsmStructure r:
                allStructures)
            switch(r.type){
                case ROAD,FOOTWAY,CYCLEWAY->{
                    if(r.indoorUpperLevel||isBuriedRoute(r))break;
                    roads.add(r);
                    surfaceWays.add(r);}
                case BRIDGE->{
                    bridges.add(r);
                    surfaceWays.add(r);}
                case RAILWAY->{
                    if(r.indoorUpperLevel||isBuriedRoute(r))break;
                    railways.add(r);
                    surfaceWays.add(r);}
                case BUILDING,BUILDING_PART->
                    {if(!r.underground)aboveGroundBuildings.add(r);}
                default->{}
            }
        activeChunkBuildings.set(aboveGroundBuildings);
        activeChunkRailways.set(railways);
        try{
        switch(s.type){
            case BUILDING->{
                boolean underBridge=
                    isUnderBridgeZone(
                        lat,lon,bridges);
                boolean hasCoveringPart=false;
                for(OsmStructureIndex.OsmStructure bp
                        :aboveGroundBuildings){
                    if(bp.type==OsmStructureIndex
                            .StructureType.BUILDING_PART
                            &&bp.containsPoint(lat,lon)){
                        hasCoveringPart=true;break;}}
                if(config.buildings
                        &&!hasCoveringPart
                        &&(!underBridge
                        ||isTransportationBuilding(s))
                        &&!hasBuildingAbove(chunk,pos,
                            bx,bz,groundY))
                    placeBuilding(chunk,pos,bx,bz,
                        groundY,s,lat,lon,roads,
                        bridges);}
            case BUILDING_PART->{
                boolean underBridge=
                    isUnderBridgeZone(
                        lat,lon,bridges);
                boolean hasGroundPartOrHull=false;
                if(s.minHeightBlocks()>0){
                    for(OsmStructureIndex.OsmStructure other
                            :aboveGroundBuildings){
                        if(other==s)continue;
                        if(other.minHeightBlocks()==0
                                &&other.containsPoint(lat,lon)){
                            hasGroundPartOrHull=true;break;}}}
                if(config.buildings
                        &&(!underBridge
                        ||isTransportationBuilding(s)))
                    placeBuildingPart(chunk,pos,bx,bz,
                        groundY,s,lat,lon,roads,
                        bridges,hasGroundPartOrHull);}
            case BRIDGE->{
                if(config.bridges)
                    placeBridge(chunk,pos,bx,bz,
                        bridgeY,s,lat,lon,roads,
                        railways,bridges);}
            case ROAD->{
                if(config.roads&&!s.indoorUpperLevel){
                    if(!waterCol)
                        placeRoadNearest(chunk,
                            pos,bx,bz,groundY,roads,
                            bridges,lat,lon);}}
            case FOOTWAY,CYCLEWAY->{
                if(config.roads&&!s.indoorUpperLevel){
                    if(!waterCol&&isStepsWay(s))
                        placeSurfaceSteps(chunk,pos,
                            bx,bz,-1,-1,null,s,
                            bridges,surfaceWays,
                            lat,lon);
                    else if(!waterCol)
                        placeFootway(chunk,pos,
                            bx,bz,groundY,s,bridges,
                            lat,lon);}}
            case RAILWAY->{
                if(config.railways&&!s.indoorUpperLevel){
                    if(!waterCol)
                        placeRailway(chunk,pos,bx,bz,
                            groundY,s,bridges,
                            surfaceWays,
                            waterCol,lat,lon);}}
            case WALL->{
                if(config.walls)
                    placeLinearBarrier(chunk,pos,bx,bz,
                        groundY,s,lat,lon,
                        STONE_WALL,2);}
            case FENCE,BARRIER->{
                if(config.walls)
                    placeLinearBarrier(chunk,pos,bx,bz,
                        groundY,s,lat,lon,
                        OAK_FENCE,1);}
            case HEDGE->{
                if(config.walls)
                    placeLinearBarrier(chunk,pos,bx,bz,
                        groundY,s,lat,lon,
                        OAK_LEAVES,2);}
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
                        groundY,s,lat,lon);}
            case NODE_FEATURE->{
                if(config.streetLights)
                    placeNodeFeature(chunk,pos,bx,bz,
                        groundY,s,lat,lon,roads,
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
                if(config.streetLights)
                    placePylon(chunk,pos,bx,bz,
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
            activeChunkRailways.remove();}}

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
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,MAST_FRAME,1);
                    else if("jersey_barrier".equals(bs))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,STONE_WALL,1);
                    else if("pipeline".equals(bs))
                        placeLinearBarrier(chunk,pos,bx,bz,sy,s,lat,lon,POLISHED_ANDESITE,1);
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
                if(config.streetLights)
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
                if(config.streetLights)
                    placePylon(chunk,pos,bx,bz,sy,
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
                    if (cand != null && (cand.type == OsmStructureIndex.StructureType.ROAD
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
            if (y >= stepY + 1 && y <= stepY + SurfaceCovers.STAIR_AIR_CLEARANCE) {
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
        return SurfaceCovers.makeStairState(blk, uphillFacing);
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



    private int endpointBridgeDeckRise(
            OsmStructureIndex.OsmNode n,
            OsmStructureIndex.OsmStructure self,
            List<OsmStructureIndex.OsmStructure> bridges) {
        if (n == null || bridges == null) return -1;
        final double EPS = 6e-6;
        int best = -1;
        for (OsmStructureIndex.OsmStructure b : bridges) {
            if (b.osmId == self.osmId) continue;
            if (n.lat < b.minLat - EPS || n.lat > b.maxLat + EPS
                    || n.lon < b.minLon - EPS || n.lon > b.maxLon + EPS) {
                continue;
            }
            for (OsmStructureIndex.OsmNode bn : b.nodes) {
                if (Math.abs(bn.lat - n.lat) < EPS
                        && Math.abs(bn.lon - n.lon) < EPS) {
                    int rise = OsmLayerRules.effectiveBridgeLayer(b.layer) * BRIDGE_HEIGHT;
                    best = Math.max(best, rise);
                    break;
                }
            }
        }
        return best;
    }

    /**
     * Places above-ground {@code highway=steps} across all 3 surface/elevated regimes,
     * always enforcing 4 full blocks of open air clearance ({@code stepY + 1 .. stepY + 4}):
     * <ol>
     *   <li>Footbridge stairs connecting ground to an elevated {@code BRIDGE} deck;</li>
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
        if (s.indoorUpperLevel) return;
        if (s.nodes == null || s.nodes.length < 2) return;

        int sy = (solidYs != null && lx >= 0 && lx < 16 && lz >= 0 && lz < 16)
            ? solidYs[lx][lz]
            : findSolidGround(chunk, pos, bx, bz, tdf.classify(bx, bz).surfaceY);
        int maxY = chunk.getMaxBuildHeight() - 2;
        int minY = chunk.getMinBuildHeight() + 2;

        double baseHW = s.explicitWidth > 0
            ? Math.max(1.1, Math.min(s.explicitWidth / 2.0, 4.0))
            : (s.escalator ? 1.2 : 1.3);
        double hw = baseHW * config.roadWidthScale;

        int bStartRise = endpointBridgeDeckRise(s.startNode(), s, bridges);
        int bEndRise = endpointBridgeDeckRise(s.endNode(), s, bridges);
        double[] lb = OsmLayerRules.parseLevelBounds(s.levelTag);
        boolean hasLevelSpan = lb != null && (lb[1] - lb[0]) >= 0.45 && lb[1] > 0.0;
        boolean hasBridgeEnd = bStartRise > 0 || bEndRise > 0;

        // ── Regimes 1 & 2: Elevated Footbridge Stairs & Multi-Level Floor-to-Floor Stairs ──
        if (hasBridgeEnd || hasLevelSpan) {
            int startRise, endRise;
            if (hasBridgeEnd) {
                startRise = Math.max(0, bStartRise);
                endRise = Math.max(0, bEndRise);
                if (startRise == endRise) {
                    boolean up = s.inclineTag == null
                        || !"down".equalsIgnoreCase(s.inclineTag.trim());
                    if (up) startRise = 0; else endRise = 0;
                }
            } else {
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
                    ? SurfaceCovers.makeStairState(Blocks.POLISHED_ANDESITE_STAIRS, uphillDir)
                    : stepStairState(baseMat, uphillDir))
                : (s.escalator ? POLISHED_ANDESITE : baseMat);
            pos.set(bx, stepY, bz);
            setOwned(chunk, pos, tread, false);

            // 4 full blocks of open air clearance above every step (punches upper floor slabs cleanly)
            for (int y = stepY + 1;
                    y <= Math.min(maxY, stepY + SurfaceCovers.STAIR_AIR_CLEARANCE);
                    y++) {
                pos.set(bx, y, bz);
                BlockState cur = chunk.getBlockState(pos);
                if (!cur.isAir() && !isWaterBlock(cur)) {
                    setOwned(chunk, pos, AIR, false);
                }
            }
            return;
        }

        // ── Regime 3: Outdoor Hillside / Park / Monument Steps ──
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
            clearSafe(chunk, pos, bx, bz, sy, SurfaceCovers.STAIR_AIR_CLEARANCE);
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
        if(s.indoorUpperLevel)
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
                if (r.indoorUpperLevel) continue;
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
            if (r.indoorUpperLevel) continue;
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
        if (rule == null) return;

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
                if (rw.distanceToLine(n.lat, n.lon) < 0.85) {
                    double[] tan = wayUnitTangentWorld(rw, n.lat, n.lon);
                    targetBx = (int) Math.floor(rawX - tan[1] * 1.35);
                    targetBz = (int) Math.floor(rawZ + tan[0] * 1.35);
                    break;
                }
            }
        }

        if (hasTdf || rule.snapToRoadsideCurb() || "rail_switch".equalsIgnoreCase(rule.subType())) {
            if (bx != targetBx || bz != targetBz) return;
        } else {
            double dL = (lat - n.lat) * 111320.0;
            double dN = (lon - n.lon) * 111320.0 * Math.cos(Math.toRadians(lat));
            if (dL * dL + dN * dN > 0.56) return;
        }

        boolean allowInStationOrCanopy = rule.allowOnRailway()
            || "subway_entrance_marker".equalsIgnoreCase(rule.subType())
            || isOnlyInsideStationOrCanopy(lat, lon);
        if (allowInStationOrCanopy) {
            if (isBlockedBySolidBuildingAt(c, p, bx, bz, sy, lat, lon)) return;
        } else {
            if (isInsideAboveGroundBuilding(lat, lon) || hasBuildingAbove(c, p, bx, bz, sy)) return;
        }

        if (rule.avoidRoadCarriageway() && !rule.snapToRoadsideCurb() && roads != null) {
            for (OsmStructureIndex.OsmStructure r : roads) {
                if (r.indoorUpperLevel) continue;
                if (r.type != OsmStructureIndex.StructureType.ROAD) continue;
                double hw = roadHWFor(r) * config.roadWidthScale;
                if (r.distanceToLine(lat, lon) <= hw - 0.35) {
                    return;
                }
            }
        }
        if (!rule.allowOnRailway() && railways != null) {
            for (OsmStructureIndex.OsmStructure r : railways) {
                if (r.distanceToLine(lat, lon) <= 1.2) return;
            }
        }
        List<BlockState> stack = rule.verticalStates();
        if (stack.isEmpty()) return;

        int baseY = sy + 1;
        if (!rule.allowOnRailway()) {
            p.set(bx, sy + 1, bz);
            BlockState atSy1 = c.getBlockState(p);
            if (atSy1 == PLATFORM_SURFACE
                    || (isOnlyInsideStationOrCanopy(lat, lon) && isBuildingBlock(atSy1))) {
                baseY = sy + 2;
            }
        }

        Direction wayFacing = rule.autoOrientToWay()
            ? resolveNodeWayFacing(s, lat, lon, roads, railways, rule.allowOnRailway())
            : null;

        if (rule.groundPadState() != null && baseY - 1 >= c.getMinBuildHeight()) {
            p.set(bx, baseY - 1, bz);
            setOwned(c, p, rule.groundPadState(), false);
        }
        int my = c.getMaxBuildHeight() - 2;
        for (int i = 0; i < stack.size(); i++) {
            int y = baseY + i;
            if (y > my) break;
            p.set(bx, y, bz);
            setOwned(c, p, orientNodeBlockState(stack.get(i), wayFacing), false);
        }
    }

    // ================================================================
    // EXTENDED COVERAGE PLACEMENT
    // (natural / man_made / aeroway / power / leisure extras)
    // ================================================================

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

    /** power=tower|pole — pylon lattice column. */
    private void placePylon(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int bx,int bz,int sy,
            OsmStructureIndex.OsmStructure s,
            double lat,double lon){
        if(s.nodes.length==0)return;
        double cosLat=Math.cos(Math.toRadians(lat));
        double dL=(lat-s.nodes[0].lat)*111320.0;
        double dN=(lon-s.nodes[0].lon)*111320.0*cosLat;
        if(Math.sqrt(dL*dL+dN*dN)>1.0)return;
        if(hasBuildingAbove(c,p,bx,bz,sy))return;
        int hgt="pole".equals(s.subType)?8:22;
        int my=c.getMaxBuildHeight()-2;
        for(int y=1;y<=hgt&&sy+y<=my;y++){
            p.set(bx,sy+y,bz);
            setOwned(c, p,MAST_FRAME,false);}}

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
        if(s.indoorUpperLevel)return;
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
                case "gabled","gambrel"->RoofType.GABLED;
                case "hipped","half-hipped"->RoofType.HIPPED;
                case "pyramidal"->RoofType.PYRAMIDAL;
                case "dome","round"->RoofType.DOME;
                case "onion"->RoofType.ONION;
                case "mansard"->RoofType.MANSARD;
                case "skillion","lean_to","mono_pitched"->RoofType.SKILLION;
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