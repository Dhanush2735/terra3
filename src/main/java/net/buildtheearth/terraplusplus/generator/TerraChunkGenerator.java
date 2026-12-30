// ============================================================
// FILE: TerraChunkGenerator.java
// FIX: Removed instant road placement from refresh passes.
//      Roads now generate with buildings in pass 2 via
//      OsmStructureGenerator.generateStructuresFromList().
//      Loaded chunks behave identically to unloaded chunks.
//      Client chunk resync via ClientboundLevelChunkWithLightPacket
//      after structure placement so nothing is invisible.
//      Removed: placeRoadBlockDirect, road separation in
//      refreshChunkForYear, road filtering in
//      refreshBuildingsForChunk, road logic in
//      placeWorldCoverVegetation.
//      All prior fixes retained.
// ============================================================
package net.buildtheearth.terraplusplus.generator;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.historical.*;
import net.buildtheearth.terraplusplus.generator.osm.*;
import net.buildtheearth.terraplusplus.generator.water.*;
import net.minecraft.core.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.apache.logging.log4j.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class TerraChunkGenerator extends ChunkGenerator {

    private static final Logger LOGGER =
        LogManager.getLogger("Terra++Generator");

    public static final Codec<TerraChunkGenerator> CODEC =
        RecordCodecBuilder.create(i -> i.group(
            BiomeSource.CODEC.fieldOf("biome_source")
                .forGetter(g -> g.biomeSource),
            Codec.STRING.optionalFieldOf("projection","bte")
                .forGetter(g -> g.projectionName),
            Codec.INT.optionalFieldOf("zoom",15)
                .forGetter(g -> g.zoom),
            TerraWorldConfig.CODEC
                .optionalFieldOf("world_config",
                    TerraWorldConfig.DEFAULT)
                .forGetter(g -> g.worldConfig),
            // Axis 6: which universe this dimension hosts.
            Codec.STRING.optionalFieldOf("universe",
                    UniverseTransforms.PRIME)
                .forGetter(g -> g.universeId),
            net.buildtheearth.terraplusplus.config.WorldWayPatch.CODEC
                .optionalFieldOf("studio_way_edits",net.buildtheearth.terraplusplus.config.WorldWayPatch.EMPTY)
                .forGetter(g -> g.studioPatch)
        ).apply(i, TerraChunkGenerator::new));

    // ── CONSTANTS ─────────────────────────────────────────────
    private static final int SL =
        TerraDensityFunctions.SEA_LEVEL;
    private static final int MY =
        TerraDensityFunctions.MIN_Y;
    private static final int XY =
        TerraDensityFunctions.MAX_Y;
    private static final int GD =
        TerraDensityFunctions.GEN_DEPTH;
    private static final double WEM =
        TerraDensityFunctions.DRY_LAND_MIN_ELEV;
    private static final int B=24,G=16+B*2,MD=1,
        LD=1800,LT=100;
    private static final int BSWD=40,BSWR=8,FMAW=200;
    private static final long WATER_TILE_WAIT_MS=12000L;
    private static final double
        DEPRESSION_THRESHOLD_RIVER=3.0;
    private static final double
        DEPRESSION_THRESHOLD_LAKE=5.0;
    private static final int LAKE_MIN_CELLS=6;
    private static final long
        WATER_RETRY_MAX_AGE_MS=300_000L;
    private static final long
        STRUCTURE_FETCH_TIMEOUT_MS=8000L;
    /** FAST-TELEPORT FIX (run 13): chunk generation used to
     *  block up to 8s PER SOURCE inside applyBiomeDecoration
     *  waiting for downloads — destination chunks could not
     *  reach FULL until Overpass answered, so /tpll waited on
     *  the network (126s in run 13) while the terrain itself
     *  was ready in 1s. Generation now waits at most this long
     *  (covers disk/memory hits + a warm fast-API fetch); on a
     *  miss the appetizer serves resident Overture data and the
     *  proven swap machinery (117/117 in run 13) upgrades the
     *  chunk when the main course lands. */
    public static final long GEN_STRUCT_WAIT_MS=1500L;
    /** ORDER->APPETIZER LATENCY FIX: the generation-path
     *  appetizer polled at 0ms — but /tpll's prefetch puts the
     *  Overture tiles in flight ~2-3s before chunks decorate,
     *  so a 0ms poll missed tiles that were SECONDS from
     *  landing and the chunk generated bare. Decoration runs on
     *  Worker-Main async threads (not the server thread), so a
     *  short bounded wait is legal there — the old code blocked
     *  8s on these very threads. getStructuresForArea already
     *  dispatches all missing tiles in parallel and plates
     *  whatever is resident at the deadline (partial serve).
     *  Server-thread polls (fetchStructuresCachedOnly) stay 0ms. */
    public static final long GEN_APPETIZER_WAIT_MS=1500L;
    private static final int
        PRESENCE_EMPTY=0,
        PRESENCE_TERRAIN=1,
        PRESENCE_DECORATED=2;
    private static final int[]
        BDX={-1,1,0,0,-1,-1,1,1};
    private static final int[]
        BDZ={0,0,-1,1,-1,1,-1,1};

        // ADD alongside REFRESH_PER_TICK:
    private static final int
        // Post-jump work must not turn one server tick into a large source and
        // vegetation burst. Nearby chunks are ordered first; throughput stays
        // bounded while the queue drains over subsequent ticks.
        REFRESH_PER_TICK_BURST = 12;

    // ── BLOCK STATES ──────────────────────────────────────────
    private static final BlockState
        BEDROCK  =Blocks.BEDROCK.defaultBlockState(),
        DEEPSLATE=Blocks.DEEPSLATE.defaultBlockState(),
        STONE    =Blocks.STONE.defaultBlockState(),
        DIRT     =Blocks.DIRT.defaultBlockState(),
        GRAVEL   =Blocks.GRAVEL.defaultBlockState(),
        CLAY     =Blocks.CLAY.defaultBlockState(),
        SAND     =Blocks.SAND.defaultBlockState(),
        SANDSTONE=Blocks.SANDSTONE.defaultBlockState(),
        WATER    =Blocks.WATER.defaultBlockState(),
        LAVA     =Blocks.LAVA.defaultBlockState(),
        SNOW     =Blocks.SNOW.defaultBlockState(),
        GRASS    =Blocks.GRASS_BLOCK.defaultBlockState(),
        AIR      =Blocks.AIR.defaultBlockState(),
        SEAGRASS =Blocks.SEAGRASS.defaultBlockState(),
        TSGL=Blocks.TALL_SEAGRASS.defaultBlockState()
            .setValue(DoublePlantBlock.HALF,
                DoubleBlockHalf.LOWER),
        TSGU=Blocks.TALL_SEAGRASS.defaultBlockState()
            .setValue(DoublePlantBlock.HALF,
                DoubleBlockHalf.UPPER),
        DBUSH =Blocks.DEAD_BUSH.defaultBlockState(),
        CACTUS=Blocks.CACTUS.defaultBlockState(),
        COARSE_DIRT=
            Blocks.COARSE_DIRT.defaultBlockState(),
        RED_SAND=Blocks.RED_SAND.defaultBlockState(),
        TUFF    =Blocks.TUFF.defaultBlockState(),
        MUD     =Blocks.MUD.defaultBlockState();

    // ── BUILT_UP SURFACE BLOCKS ───────────────────────────────
    private static final BlockState
        BUILTUP_GRASS =
            Blocks.GRASS_BLOCK.defaultBlockState(),
        BUILTUP_COARSE=
            Blocks.COARSE_DIRT.defaultBlockState(),
        BUILTUP_DPATH =
            Blocks.DIRT_PATH.defaultBlockState(),
        BUILTUP_TUFF  =
            Blocks.TUFF.defaultBlockState();

    // ── BUILT_UP ERA BOUNDARIES ───────────────────────────────
    private static final int
        BUILTUP_DENSE_FOREST_END =-1000,
        BUILTUP_THIN_FOREST_END  =    0,
        BUILTUP_SPARSE_TREES_END =  500,
        BUILTUP_GRASSLAND_END    = 1000,
        BUILTUP_COARSE_DIRT_END  = 1500,
        BUILTUP_DIRT_PATH_END    = 1800,
        BUILTUP_TUFF_START       = 1900;

    // ── FIELDS ────────────────────────────────────────────────
    private final String projectionName;
    private final int zoom;
    /** Axis 6: universe id hosted by this generator/dimension. */
    private final net.buildtheearth.terraplusplus.config.WorldWayPatch studioPatch;
    public String studioChanges(){return studioPatch.json();}
    public TerraChunkGenerator withStudioChanges(net.buildtheearth.terraplusplus.config.WorldWayPatch patch){
        return new TerraChunkGenerator(biomeSource,projectionName,zoom,worldConfig,universeId,patch);
    }
    private final String universeId;
    public String getUniverseId(){ return universeId; }
    private volatile TerraWorldConfig worldConfig;
    private volatile boolean configResolved=false;
    private volatile TerraDensityFunctions df;
    private volatile RiverLakeEngine rle;
    private volatile AsyncWaterManager asyncWaterManager;
    private volatile TerraBiomeProvider terraBiomes;
    private volatile OsmStructureIndex structureIndex;
    private volatile OsmStructureGenerator
        structureGenerator;
    private volatile MicrosoftIndex overtureIndex;
    private volatile SourceCooperativeIndex vidaIndex;
    private volatile AsyncStructureManager asyncManager;
    private volatile StructurePlacementQueue
        placementQueue;
    private volatile EsaWorldCoverIndex worldCover;
    private volatile OhmStructureIndex ohmIndex;
    private volatile HistoricalStructureManager
        historicalManager;

    private final AtomicInteger dbgCnt  =
        new AtomicInteger();
    private final AtomicInteger biomeDbg=
        new AtomicInteger();
    private final AtomicInteger surfDbg =
        new AtomicInteger();
    private final AtomicInteger esaWaitDbg=
        new AtomicInteger();
    private final AtomicInteger shoreDbg=
        new AtomicInteger();
    private final AtomicInteger coastWaitDbg=
        new AtomicInteger();
    private final AtomicInteger elevWaitDbg=
        new AtomicInteger();
    private final AtomicInteger esaBiomeWaitDbg=
        new AtomicInteger();
    private final AtomicInteger biomeTimeDbg=
        new AtomicInteger();
    private final AtomicInteger coastSrcDbg=
        new AtomicInteger();
    private final AtomicInteger shoreSmoothDbg=
        new AtomicInteger();
    private final AtomicInteger reachDbg=
        new AtomicInteger();

    private final ConcurrentHashMap<Long,Boolean>
        terrChunks=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long,Boolean>
        strChunks=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long,long[]>
        waterRetryChunks=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long,
        List<OhmStructureIndex.OhmStructure>>
        upcomingCache=new ConcurrentHashMap<>();

    // Stores fetched structures per chunk so all passes
    // share one fetch
    private final ConcurrentHashMap<Long,
        List<OsmStructureIndex.OsmStructure>>
        refreshStructureCache=new ConcurrentHashMap<>();

    // One historical refresh can span ticks: vegetation/water is applied in
    // pass 1 and structures in pass 2. Keep the exact writes until pass 2
    // commits the complete ownership record.
    private final ConcurrentHashMap<Long,
        List<GeneratedBlockOwnershipIndex.OwnedBlock>> refreshOwnershipCache=
        new ConcurrentHashMap<>();

    /**
     * Per chunk, captured in runClearing and read in markDone:
     *   [0] = 1 when the chunk was ALREADY on the current year before this
     *         rebuild started (i.e. the rebuild was not needed),
     *   [1] = how many blocks it owned before the clear.
     *
     * markDone paints such a chunk brown (REBUILT_LOSS) when the rebuild ends
     * with fewer blocks than it started with. Without this the chunk was
     * stamped lime COMPLETE even when a good chunk had been flattened, which is
     * what newworld13 showed.
     */
    private final ConcurrentHashMap<Long,int[]> rebuildGuard =
        new ConcurrentHashMap<>();
    /** how often a chunk was held stale for repair (bounds the retry loop) */
    private static final ConcurrentHashMap<Long,Integer> brownHolds =
        new ConcurrentHashMap<>();
    /** chunks that were rebuilt over their own finished result and lost blocks */
    public static final AtomicInteger rebuildLoss = new AtomicInteger();
    public static int rebuildLossCount() { return rebuildLoss.get(); }

    /**
     * Chunks whose structure pass was refused for being below standard. The
     * engine reads this through the worker and restarts them from CLEARING, so
     * the partial result is removed instead of being written on top of.
     */
    private final Set<Long> rebuildRestart =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<List<GeneratedBlockOwnershipIndex.OwnedBlock>>
        historicalWriteCapture = new ThreadLocal<>();


    private static void beginHistoricalWriteCapture() {
        historicalWriteCapture.set(new ArrayList<>());
    }

    private static List<GeneratedBlockOwnershipIndex.OwnedBlock> endHistoricalWriteCapture() {
        List<GeneratedBlockOwnershipIndex.OwnedBlock> writes = historicalWriteCapture.get();
        historicalWriteCapture.remove();
        return writes == null ? List.of() : writes;
    }

    /** Historical code must use this instead of direct level.setBlock(). The
     * wrapper records exact final states only while a refresh transaction is
     * active, so normal gameplay and generation are never claimed as owned. */
    private static void setHistoricalBlock(net.minecraft.server.level.ServerLevel level,
            BlockPos pos, BlockState state, int flags) {
        level.setBlock(pos, state, flags);
        List<GeneratedBlockOwnershipIndex.OwnedBlock> writes = historicalWriteCapture.get();
        if (writes != null) writes.add(new GeneratedBlockOwnershipIndex.OwnedBlock(
            pos.asLong(), Block.getId(state)));
    }

    /**
     * Every PLANT write (logs, leaves, shrubs, grass, crops, vines, bamboo)
     * goes through here so it is recorded as owned, exactly like a building
     * block. Until 2026-12-29 the planters used a raw level.setBlock(), so
     * trees and grass were in no notebook and no jump could ever remove them:
     * measured 40,052 unclaimed plant blocks in newworld10 (275 claimed).
     *
     * Recorded into whichever capture is open:
     *   refresh  -> the thread-local historical capture (merged by pass 2)
     *   generate -> the structure generator's ownership capture (merged by the
     *               structure path / buildSurface)
     */
    private static void setPlaced(WorldGenLevel lvl,
            BlockPos pos, BlockState state) {
        BlockPos fixed = pos.immutable();
        lvl.setBlock(fixed, state, 3);
        long packed = fixed.asLong();
        int id = Block.getId(state);
        List<GeneratedBlockOwnershipIndex.OwnedBlock> cap =
            historicalWriteCapture.get();
        if (cap != null) {
            cap.add(new GeneratedBlockOwnershipIndex.OwnedBlock(packed, id));
            return;
        }
        TerraChunkGenerator g = activeInstance;
        if (g != null) {
            var sg = g.getStructureGenerator();
            if (sg != null) sg.recordOwned(packed, id);
        }
    }

    private static volatile String activeSource="both";
    public static void setActiveSource(String s){
        activeSource=s;}
    public static String getActiveSource(){
        return activeSource;}

    // ── LOADED CHUNK REFRESH — TWO PASS ──────────────────────
    // Pass 1: vegetation only (10/tick)
    //         Clears trees at structure footprints
    //         No road placement
    // Pass 2: ALL structures — roads + buildings together
    //         via OsmStructureGenerator (2/tick)
    //         Client resync via chunk packet after placement
    private static final ConcurrentLinkedQueue<ChunkPos>
        refreshQueue=new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<ChunkPos>
        structureRefreshQueue=
            new ConcurrentLinkedQueue<>();
    private static final Set<Long>
        queuedVegRefresh=ConcurrentHashMap.newKeySet();
    private static final Set<Long>
        queuedStructRefresh=ConcurrentHashMap.newKeySet();
    // A chunk may become structurally ready before its vegetation pass has
    // obtained source data.  Do not let pass 2 mark it current in that order:
    // doing so permanently skips pass 1 and leaves old trees/ground behind.
    // This is deliberately runtime-only; after a restart chunkYear makes an
    // interrupted refresh stale again and the two phases restart safely.
    private static final Set<Long>
        vegetationPhaseComplete=ConcurrentHashMap.newKeySet();

    // Diagnostic-only duplicate detector. It does not block placement: it
    // records whether the same feature signature is successfully sent to the
    // same chunk more than once in one time-jump generation.
    private static final ConcurrentHashMap<String, Long>
        successfulPlacementSignatures = new ConcurrentHashMap<>();
    private static final int PLACEMENT_TEST_MAX = 200_000;

    // ── REFRESH ENGINE (unified pipeline; replaces the dual-queue
    //    system when enabled). Toggle for A/B migration safety.
    public static volatile boolean USE_REFRESH_ENGINE = true;
    // ── APPETIZER PROTOCOL (cold-start progressive serve) ──
    // OSM pending -> serve fast sources provisionally, swap on
    // OSM arrival. Toggle for A/B safety, same as the engine.
    public static volatile boolean APPETIZER_SERVING = true;
    private volatile net.buildtheearth.terraplusplus.generator
        .historical.RefreshEngine refreshEngine;

    public net.buildtheearth.terraplusplus.generator.historical
            .RefreshEngine getRefreshEngine() {
        if (refreshEngine == null) synchronized (this) {
            if (refreshEngine == null)
                refreshEngine = new net.buildtheearth.terraplusplus
                    .generator.historical.RefreshEngine(
                        new EngineWorker(), 6);
        }
        return refreshEngine;
    }

    /** Adapter: the engine drives, these proven methods place. */
    private final class EngineWorker implements
            net.buildtheearth.terraplusplus.generator.historical
                .RefreshEngine.ChunkWorker {
        @Override public List<?> peekData(
                net.minecraft.server.level.ServerLevel level,
                ChunkPos pos) {
            try {
                if (!worldConfig.hasAnyStructures())
                    return java.util.List.of();
                LevelChunk ch = level.getChunk(pos.x, pos.z);
                return fetchStructuresCachedOnly(level, ch);
            } catch (Exception e) { return null; }
        }
        @Override public void requestData(
                net.minecraft.server.level.ServerLevel level,
                ChunkPos pos) {
            // fetchStructuresCachedOnly already queues the async
            // retry on a miss; nothing more needed here.
        }
        @Override public void escalateData(
                net.minecraft.server.level.ServerLevel level,
                ChunkPos pos) {
            // Tile wanted >10s: push a prefetch straight at the
            // structure index (single-tile fast path, endpoint
            // rotation included) instead of waiting for the async
            // manager's own retry cadence.
            try {
                var d = getDf();
                if (d == null) return;
                double[] gc = d.toGeo(pos.getMinBlockX() + 8,
                    pos.getMinBlockZ() + 8);
                if (gc == null) return;
                getStructureIndex().prefetchTiles(
                    gc[1] - 0.006, gc[1] + 0.006,
                    gc[0] - 0.006, gc[0] + 0.006);
            } catch (Exception ignored) {}
        }
        @Override public boolean runClearing(
                net.minecraft.server.level.ServerLevel level,
                ChunkPos pos, List<?> data) {
            try {
                LevelChunk ch = level.getChunk(pos.x, pos.z);
                @SuppressWarnings("unchecked")
                List<OsmStructureIndex.OsmStructure> structs =
                    (List<OsmStructureIndex.OsmStructure>) data;
                // BEFORE anything is removed, remember two things about the
                // chunk: was it already on the current year (i.e. is this
                // rebuild unnecessary), and how much did it own?
                //
                // newworld13: 9 chunks that had already finished a full pass
                // were cleared and rebuilt a second time, and 62 chunks ended
                // with fewer owned blocks than they started with - the largest
                // went 2333 -> 183. The old status was still lime COMPLETE, so
                // the world claimed the rebuild was fine. This capture is what
                // lets markDone() tell the difference and paint it brown.
                int yearBefore = PersistentChunkRefreshIndex
                    .getChunkYear(level, pos.x, pos.z);
                // merge, not put: a retry re-enters here and must NOT reset the
                // facts the first pass learned. Refusing a rebuild invalidates
                // the year, so a plain put() made the second attempt believe the
                // chunk had never been built for this year - which switched the
                // standard off exactly on the retry it was meant to police
                // (neworld15: the yellow > orange > brown columns).
                final int sameYearFlag = yearBefore ==
                    net.buildtheearth.terraplusplus.generator.historical
                        .TerraTimeManager.getCurrentYear() ? 1 : 0;
                final int ownedAtEntry = GeneratedBlockOwnershipIndex
                    .ownedCount(level, pos);
                rebuildGuard.merge(ck(pos.x, pos.z),
                    new int[]{sameYearFlag, ownedAtEntry, -1, 0},
                    (previous, fresh) -> {
                        previous[2] = -1;   // this pass has not written yet
                        return previous;    // keep sameYear, ownedBefore, refusals
                    });
                // One-time catch-up before the clear: plants standing in this
                // chunk were never recorded (40,052 of them in newworld10), so
                // without this the old-year trees and grass survive the jump.
                GeneratedBlockOwnershipIndex.adoptPlants(level, pos);
                if (!GeneratedBlockOwnershipIndex
                        .clearOwnedBlocks(level, pos))
                    return false;
                PersistentChunkRefreshIndex
                    .markChunkRefreshing(pos.x, pos.z);
                beginHistoricalWriteCapture();
                boolean ok = refreshChunkForYear(level, ch, structs);
                List<GeneratedBlockOwnershipIndex.OwnedBlock> writes =
                    endHistoricalWriteCapture();
                if (!ok) return false;
                long k = ck(pos.x, pos.z);
                refreshOwnershipCache.put(k, writes);
                if (structs != null && !structs.isEmpty())
                    refreshStructureCache.put(k, structs);
                int[] guardEntry = rebuildGuard.get(k);
                if (guardEntry != null) guardEntry[2] = writes.size();
                clearBoundaryOrphans(level, pos.x, pos.z);
                return true;
            } catch (Exception e) {
                endHistoricalWriteCapture();
                return false;
            }
        }
        @Override public boolean runStructures(
                net.minecraft.server.level.ServerLevel level,
                ChunkPos pos, List<?> data) {
            try {
                LevelChunk ch = level.getChunk(pos.x, pos.z);
                return refreshStructuresForChunk(level, ch);
            } catch (Exception e) { return false; }
        }
        @Override public boolean takeRestartFlag(ChunkPos pos) {
            return rebuildRestart.remove(ck(pos.x, pos.z));
        }
        @Override public void markDone(
                net.minecraft.server.level.ServerLevel level,
                ChunkPos pos) {
            PersistentChunkRefreshIndex
                .markChunkRefreshed(level, pos.x, pos.z);
            // Before the numbers below are read: whatever this chunk's record
            // says should be standing, and IS standing, but that no notebook
            // lists, gets an owner now. Otherwise it is debris nobody can clear
            // and the counts below under-report what the chunk really holds.
            try {
                GeneratedBlockOwnershipIndex
                    .adoptAttributedBlocks(level, pos);
            } catch (Exception e) {
                LOGGER.debug("ADOPT [{},{}] skipped: {}", pos.x, pos.z,
                    e.getMessage());
            }
            int owned = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
            int[] guard = rebuildGuard.remove(ck(pos.x, pos.z));
            net.buildtheearth.terraplusplus.generator.historical
                .ChunkStatusMarkers.Status status =
                net.buildtheearth.terraplusplus.generator.historical
                    .ChunkStatusMarkers.Status.COMPLETE;
            // How much did this chunk hold BEFORE this rebuild cleared it, and
            // how much does the placement record say it ever held?
            //
            // The record (OsmBlockAttributionIndex) never shrinks, so it is an
            // upper bound, not a target. But when a rebuild ends with less than
            // HALF of that bound, the chunk did not get rebuilt - it got
            // flattened, and the old code still painted it lime COMPLETE
            // because "owned > 0".
            //
            // newworld13: 62 chunks lost blocks this way, the worst 2333 -> 183.
            int ownedBefore = guard == null ? 0 : guard[1];
            int wroteThisPass = guard == null ? -1 : guard[2];
            int expected = ownedBefore;
            try {
                expected = Math.max(expected,
                    net.buildtheearth.terraplusplus.generator.osm
                        .OsmBlockAttributionIndex
                        .recordedBlocks(level, pos.x, pos.z));
            } catch (Exception ignored) {}
            // GRAY: this pass wrote blocks but the ownership list came out empty,
            // so nothing owns them. They will stand forever and the next jump
            // will stack a second copy on top of them.
            if (owned == 0 && wroteThisPass > 0) {
                rebuildLoss.incrementAndGet();
                net.buildtheearth.terraplusplus.generator.historical
                    .ChunkStatusMarkers.set(level, pos, status.ORPHANED);
                net.buildtheearth.terraplusplus.generator.historical
                    .StrippedChunkLedger.record(level, pos.x, pos.z,
                        net.buildtheearth.terraplusplus.generator.historical
                            .StrippedChunkLedger.ORPHANED,
                        Math.max(wroteThisPass, expected),
                        net.buildtheearth.terraplusplus.generator.historical
                            .TerraTimeManager.getCurrentYear());
                LOGGER.warn(
                    "REBUILD_ORPHANED [{},{}]: {} blocks were placed but the"
                    + " ownership list is empty - nothing owns them, the next"
                    + " jump will stack. Painted gray.",
                    pos.x, pos.z, wroteThisPass);
                return;
            }
            // BROWN: the chunk ends up holding less than half of what it held
            // (or of what the placement record says was built there).
            if (expected >= 50 && owned * 2 < expected) {
                rebuildLoss.incrementAndGet();
                net.buildtheearth.terraplusplus.generator.historical
                    .ChunkStatusMarkers.set(level, pos, status.REBUILT_LOSS);
                net.buildtheearth.terraplusplus.generator.historical
                    .StrippedChunkLedger.record(level, pos.x, pos.z,
                        net.buildtheearth.terraplusplus.generator.historical
                            .StrippedChunkLedger.BROKEN,
                        expected,
                        net.buildtheearth.terraplusplus.generator.historical
                            .TerraTimeManager.getCurrentYear());
                LOGGER.warn(
                    "REBUILD_LOSS [{},{}]: marked done with {} blocks, but it"
                    + " owned {} before the clear and the record says {}. Same"
                    + " year rebuild={} - this chunk was flattened, not rebuilt."
                    + " Painted brown.",
                    pos.x, pos.z, owned, ownedBefore, expected,
                    guard != null && guard[0] == 1);
                // ADDED 2026-12-30: brown is not "done". A chunk that lost most
                // of its content is kept STALE so the next repair pass rebuilds
                // it instead of the save pretending it is finished. Bounded by
                // terra.refresh.brownHoldAttempts so a chunk that cannot be
                // rebuilt does not keep the queue below zero forever.
                int holds = brownHolds.merge(ck(pos.x, pos.z), 1, Integer::sum);
                int holdCap = Math.max(0, Integer.getInteger(
                    "terra.refresh.brownHoldAttempts", 3));
                if (holds <= holdCap && Boolean.parseBoolean(
                        System.getProperty("terra.refresh.holdBrownStale", "true"))) {
                    PersistentChunkRefreshIndex.invalidateChunk(
                        level, pos.x, pos.z);
                    LOGGER.warn("REBUILD_LOSS_HELD [{},{}]: kept stale for a"
                        + " full rebuild (hold {}/{}). Run /terra refresh repair"
                        + " to rebuild it now.", pos.x, pos.z, holds, holdCap);
                }
                return;
            }
            // Healthy again: it is no longer on the straggler list.
            brownHolds.remove(ck(pos.x, pos.z));
            net.buildtheearth.terraplusplus.generator.historical
                .StrippedChunkLedger.remove(level, pos.x, pos.z);
            net.buildtheearth.terraplusplus.generator.historical
                .ChunkStatusMarkers.set(level, pos,
                    owned > 0 ? status.COMPLETE : status.EMPTY);
        }
    }

    public static volatile TerraChunkGenerator
        activeInstance=null;
    /**
     * Half-width of the OSM/Overture structure prefetch window, in degrees.
     *
     * OSM tiles are 0.01 deg, so 0.005 covers the chunk's own tile plus the
     * immediate neighbours it will spill into - enough to hide latency without
     * flooding Overpass. Larger values were rejected: the rate limiter is
     * shared, and over-fetching starves the tile the player is standing on.
     */
    private static final double STRUCT_PREFETCH_DEG=0.005;

    private static final int REFRESH_PER_TICK=10;
    private static final int STRUCT_REFRESH_PER_TICK=2;
    private static final int TIMEJUMP_IMMEDIATE_RADIUS = 20;
    private static final int TIMEJUMP_IMMEDIATE_MAX = 256;
    private static final int TIMEJUMP_BOUNDARY_RING_MAX = 128;
    private static final int TIMEJUMP_BOUNDARY_LOADS_PER_TICK = 2;
    private static final ConcurrentLinkedQueue<ChunkPos> timeJumpBoundaryRing = new ConcurrentLinkedQueue<>();
    private static volatile boolean timeJumpBoundaryAwaiting = false;
        public static volatile int
        postJumpRescanCountdown = 0;

    // ── CONSTRUCTORS ──────────────────────────────────────────
    public TerraChunkGenerator(BiomeSource bs,String pn,
            int z,TerraWorldConfig wc,String universe){
        this(bs,pn,z,wc,universe,net.buildtheearth.terraplusplus.config.WorldWayPatch.EMPTY);
    }
    private TerraChunkGenerator(BiomeSource bs,String pn,int z,TerraWorldConfig wc,String universe,
            net.buildtheearth.terraplusplus.config.WorldWayPatch patch){
        super(bs);
        studioPatch=patch;
        projectionName=pn;zoom=z;worldConfig=wc;
        universeId=UniverseTransforms.get(universe).id();
        // The PRIME generator is the shared singleton other
        // systems reach through activeInstance; exotic-universe
        // dimensions must not steal it.
        if(UniverseTransforms.PRIME.equals(universeId)
                ||activeInstance==null)
            activeInstance=this;
        LOGGER.info("TerraChunkGenerator: proj={} zoom={}"
            +" Y=[{},{}] universe={} cfg={}",
            pn,z,MY,XY,universeId,wc);
        final long stationWayId=500394344L;
        LOGGER.info("[World Studio] station layer trace build=trace-v1");
        LOGGER.info("[World Studio] station way {} layer edit: present={} value={}",
            stationWayId,patch.hasTagOverride(stationWayId,"layer"),
            patch.tagOverrideValue(stationWayId,"layer"));
    }
    public TerraChunkGenerator(BiomeSource bs,String pn,
            int z,TerraWorldConfig wc){
        this(bs,pn,z,wc,UniverseTransforms.PRIME);}
    public TerraChunkGenerator(BiomeSource bs,String pn,
            int z){
        this(bs,pn,z,TerraWorldConfig.DEFAULT);}
    public TerraChunkGenerator(BiomeSource bs,String pn){
        this(bs,pn,15);}
    public TerraWorldConfig getWorldConfig(){
        resolveConfig();return worldConfig;}

    // ── REFRESH QUEUE PUBLIC API ──────────────────────────────
    private static long rk(int cx,int cz){
        return((long)cx<<32)|(cz&0xFFFFFFFFL);}

    private static boolean qv(ChunkPos cp){
        long k=rk(cp.x,cp.z);
        if(!queuedVegRefresh.add(k))return false;
        // A newly scheduled year invalidates a completion from an earlier
        // refresh generation. Internal retry paths do not call qv(), so they
        // retain their completed prerequisite.
        vegetationPhaseComplete.remove(k);
        refreshQueue.add(cp);
        return true;}

    private static boolean qs(ChunkPos cp){
        long k=rk(cp.x,cp.z);
        if(!queuedStructRefresh.add(k))return false;
        structureRefreshQueue.add(cp);
        return true;}

    /** A time jump supersedes every pre-jump queue entry. Keeping those
     * entries made qv()/qs() reject the newly sorted nearby work, so old spawn
     * chunks consumed the budget while the player's loaded chunks waited. */
    public static void resetRefreshQueuesForTimeJump() {
        if (activeInstance != null
                && activeInstance.refreshEngine != null)
            activeInstance.refreshEngine.clear();
        refreshQueue.clear();
        structureRefreshQueue.clear();
        queuedVegRefresh.clear();
        queuedStructRefresh.clear();
        vegetationPhaseComplete.clear();
        successfulPlacementSignatures.clear();
        timeJumpBoundaryRing.clear();
        timeJumpBoundaryAwaiting = false;
        TerraChunkGenerator instance = activeInstance;
        if (instance != null) {
            instance.refreshStructureCache.clear();
            instance.refreshOwnershipCache.clear();
            // Prevent an old async placement entry from racing the new
            // historical transaction after a time jump.
            //
            // CHANGED 2026-12-30: the discarded entries used to be thrown away
            // without a trace. Each one is a chunk that was mid-placement, so it
            // could end up cleared with its buildings never written - the
            // signature measured in newworld16 (Secunderabad West station broken
            // into two pieces, 6 chunks, 5068 blocks gone). The chunks are now
            // remembered and rebuilt instead of being forgotten.
            java.util.List<int[]> dropped =
                instance.getPlacementQueue().discardActiveForTimeJumpEntries();
            for (int[] p : dropped) rememberJumpDroppedChunk(p[0], p[1]);
        }
    }

    /** Chunks whose queued placement a time jump discarded: they must be rebuilt. */
    private static final java.util.Set<Long> jumpDroppedChunks =
        java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static void rememberJumpDroppedChunk(int cx, int cz) {
        jumpDroppedChunks.add((((long) cx) << 32) | (cz & 0xffffffffL));
        if (jumpDroppedChunks.size() <= 64)
            LOGGER.info("TIMEJUMP_DROPPED_PLACEMENT [{},{}]: its structures were"
                + " still queued - marked for a full rebuild", cx, cz);
    }

    public static void captureTimeJumpBoundaryRing(net.minecraft.server.level.ServerLevel level) {
        if (level == null) return;
        // CHANGED 2026-12-30: this used to collect chunks that were NOT loaded,
        // and processTimeJumpBoundaryRing then force-loaded each one with
        // level.getChunk() to refresh it. That is the mod deciding, on its own,
        // to time-jump terrain the player was nowhere near - and the chunks it
        // pulled in had no structure data, so they came back empty. Now the ring
        // only ever contains chunks that are ALREADY loaded and stale, close to
        // a player. Nothing is loaded by the mod.
        Set<Long> unique = new HashSet<>();
        List<ChunkPos> candidates = new ArrayList<>();
        for (ChunkPos base : PersistentChunkRefreshIndex.getLoadedChunkSnapshot(level))
            for (int dx=-1; dx<=1; dx++) for (int dz=-1; dz<=1; dz++) {
                if (dx==0 && dz==0) continue;
                int x=base.x+dx, z=base.z+dz;
                if (!level.hasChunk(x,z)) continue;              // never ours to load
                if (!PersistentChunkRefreshIndex.needsRefresh(level, x, z)) continue;
                if (!nearAnyPlayer(level, x, z, 16)) continue;    // stay local
                if (unique.add(rk(x,z))) candidates.add(new ChunkPos(x,z));
            }
        candidates.sort(java.util.Comparator.comparingLong(cp -> {
            long best=Long.MAX_VALUE;
            for(ServerPlayer p:level.players()) { long dx=(long)cp.x-p.chunkPosition().x, dz=(long)cp.z-p.chunkPosition().z; best=Math.min(best,dx*dx+dz*dz); }
            return best;
        }));
        timeJumpBoundaryRing.clear();
        for (int i=0;i<Math.min(TIMEJUMP_BOUNDARY_RING_MAX,candidates.size());i++) timeJumpBoundaryRing.offer(candidates.get(i));
        timeJumpBoundaryAwaiting=!timeJumpBoundaryRing.isEmpty();
        LOGGER.info("TIMEJUMP_BOUNDARY_RING captured={} queued={}", candidates.size(), timeJumpBoundaryRing.size());
    }

    public static void processTimeJumpBoundaryRing(net.minecraft.server.level.ServerLevel level) {
        if (!timeJumpBoundaryAwaiting || level==null || !PersistentChunkRefreshIndex.isTimeJumpAuditComplete()) return;
        for (int i=0;i<TIMEJUMP_BOUNDARY_LOADS_PER_TICK;i++) {
            ChunkPos pos=timeJumpBoundaryRing.poll();
            if(pos==null){timeJumpBoundaryAwaiting=false;break;}
            // NEVER level.getChunk() here. Loading a chunk to refresh it is the
            // mod deciding to work on terrain nobody is standing on.
            if (!level.hasChunk(pos.x,pos.z)) { boundarySkipped++; continue; }
            if (!nearAnyPlayer(level, pos.x, pos.z, 16)) { boundarySkipped++; continue; }
            try {
                PersistentChunkRefreshIndex.invalidateChunk(level,pos.x,pos.z);
                scheduleSingleChunkRefresh(level,pos);
                boundaryDone++;
            }
            catch(Exception e){LOGGER.debug("TIMEJUMP_BOUNDARY_RING [{},{}]: {}",pos.x,pos.z,e.getMessage());}
        }
        if(!timeJumpBoundaryAwaiting) LOGGER.info("TIMEJUMP_BOUNDARY_RING complete refreshed={} skipped_unloaded_or_far={}", boundaryDone, boundarySkipped);
    }

    private static int boundaryDone=0, boundarySkipped=0;

    // ── STRAGGLER RE-QUEUE ────────────────────────────────────
    /**
     * Chunks that a previous refresh left damaged (see StrippedChunkLedger) are
     * remembered on disk, so a save cannot lose them. BROKEN ones are re-queued
     * here as soon as they are loaded and a player is close enough.
     *
     * ORPHANED ones are deliberately NOT re-queued: their blocks still stand but
     * nothing owns them, and rebuilding on top of that is what stacks a second
     * copy. They are listed in the report for an adopt/blocks repair instead.
     */
    private static long lastStrippedPass = 0L;
    /** chunk key -> {automatic attempts, last attempt ms} */
    private static final Map<Long, long[]> stragglerAttempts =
        new ConcurrentHashMap<>();
    public static void requeueStrippedChunks(
            net.minecraft.server.level.ServerLevel level) {
        if (level == null || activeInstance == null) return;
        if (net.buildtheearth.terraplusplus.generator.historical
                .ManualJumpStep.isSuspended()) return;
        long now = System.currentTimeMillis();
        if (now - lastStrippedPass < 2_000L) return;
        lastStrippedPass = now;
        // Chunks a jump caught mid-placement come first, and they are not
        // rate-limited: they are known-broken, not suspected.
        drainJumpDroppedChunks(level);
        List<int[]> entries =
            net.buildtheearth.terraplusplus.generator.historical
                .StrippedChunkLedger.list();
        if (entries.isEmpty()) return;
        int queued = 0;
        final int maxAuto = Math.max(0, Integer.getInteger(
            "terra.refresh.stragglerAttempts", 1));
        final long gapMs = Math.max(1_000L, Long.getLong(
            "terra.refresh.stragglerGapMs", 60_000L));
        for (int[] e : entries) {
            if (queued >= 8) break;
            if (e[2] != net.buildtheearth.terraplusplus.generator.historical
                    .StrippedChunkLedger.BROKEN) continue;
            int x = e[0], z = e[1];
            if (!level.hasChunk(x, z)) continue;        // never loads a chunk
            if (!nearAnyPlayer(level, x, z, 16)) continue;
            // One automatic rebuild per chunk per session, at least a minute
            // apart. neworld15 rebuilt the same brown chunks again and again
            // because the ledger kept them: that is the fighting wool.
            long key = (((long) x) << 32) | (z & 0xffffffffL);
            long[] tried = stragglerAttempts.get(key);
            if (tried != null) {
                if (tried[0] >= maxAuto) continue;
                if (now - tried[1] < gapMs) continue;
            }
            stragglerAttempts.put(key, new long[]{
                tried == null ? 1 : tried[0] + 1, now});
            if (!PersistentChunkRefreshIndex.needsRefresh(level, x, z))
                PersistentChunkRefreshIndex.invalidateChunk(level, x, z);
            scheduleSingleChunkRefresh(level, new ChunkPos(x, z));
            queued++;
        }
        if (queued > 0)
            LOGGER.info("STRAGGLER requeue: {} damaged chunk(s) put back in the"
                + " queue ({} known)", queued, entries.size());
    }

    /** Rebuild every chunk a time jump caught mid-placement. */
    private static void drainJumpDroppedChunks(
            net.minecraft.server.level.ServerLevel level) {
        if (jumpDroppedChunks.isEmpty()) return;
        int queued = 0, kept = 0;
        java.util.Iterator<Long> it = jumpDroppedChunks.iterator();
        while (it.hasNext()) {
            long key = it.next();
            int x = (int) (key >> 32);
            int z = (int) key;
            if (!level.hasChunk(x, z)) { kept++; continue; }  // never loads one
            if (!nearAnyPlayer(level, x, z, 20)) { kept++; continue; }
            it.remove();
            if (!PersistentChunkRefreshIndex.needsRefresh(level, x, z))
                PersistentChunkRefreshIndex.invalidateChunk(level, x, z);
            // A full restart: the chunk may have been cleared before the jump.
            scheduleSingleChunkRefresh(level, new ChunkPos(x, z));
            queued++;
        }
        if (queued > 0)
            LOGGER.info("TIMEJUMP_DROPPED_REBUILD: {} interrupted chunk(s) put"
                + " back in the queue ({} waiting for their area to load)",
                queued, kept);
    }

    /**
     * Force a full CLEARING -> STRUCTURES rebuild of every chunk the ledger
     * remembers as damaged, ignoring the once-per-session straggler cap.
     *
     * This is the repair handbrake: after a bad jump the damaged chunks are on
     * disk, and without this the only way back is to walk into them and hope the
     * automatic single attempt has not already been spent.
     */
    public static String forceRepairStripped(
            net.minecraft.server.level.ServerLevel level, int radius) {
        if (level == null || activeInstance == null) return "no world / no generator";
        List<int[]> entries =
            net.buildtheearth.terraplusplus.generator.historical
                .StrippedChunkLedger.list();
        if (entries.isEmpty()) return "no damaged chunks on record";
        var player = level.players().isEmpty() ? null : level.players().get(0);
        int queued = 0, unloaded = 0, far = 0, broken = 0, orphaned = 0;
        for (int[] e : entries) {
            int x = e[0], z = e[1];
            boolean isBroken = e[2] == net.buildtheearth.terraplusplus.generator
                .historical.StrippedChunkLedger.BROKEN;
            if (isBroken) broken++; else orphaned++;
            if (!isBroken) continue;                 // gray needs adopt, not rebuild
            if (player != null && Math.max(
                    Math.abs(x - player.chunkPosition().x),
                    Math.abs(z - player.chunkPosition().z)) > radius) { far++; continue; }
            if (!level.hasChunk(x, z)) { unloaded++; continue; }
            stragglerAttempts.remove((((long) x) << 32) | (z & 0xffffffffL));
            if (!PersistentChunkRefreshIndex.needsRefresh(level, x, z))
                PersistentChunkRefreshIndex.invalidateChunk(level, x, z);
            scheduleSingleChunkRefresh(level, new ChunkPos(x, z));
            queued++;
        }
        String msg = "REPAIR: " + queued + " chunk(s) re-queued"
            + " | ledger " + entries.size() + " (brown " + broken
            + " / gray " + orphaned + ")"
            + " | skipped: " + unloaded + " not loaded, " + far
            + " outside " + radius + " chunks";
        LOGGER.info(msg);
        return msg;
    }

    /** Is any player within r chunks (square) of this chunk? */
    private static boolean nearAnyPlayer(net.minecraft.server.level.ServerLevel level,
            int cx, int cz, int r) {
        var players = level.players();
        if (players.isEmpty()) return false;
        for (var p : players) {
            var pc = p.chunkPosition();
            if (Math.max(Math.abs(cx-pc.x), Math.abs(cz-pc.z)) <= r) return true;
        }
        return false;
    }

    // ══════════════════════════════════════════════════════════
    // MANUAL JUMP STAGES — driven by /terra jumpstep
    // Each one runs the same code the refresh engine runs, for ONE
    // chunk, and returns a report instead of swallowing the result.
    // ══════════════════════════════════════════════════════════

    private static String mj(long v) { return String.valueOf(v); }

    // Static entry points: the command layer has no generator reference, and
    // these stages need the instance caches, so they run through the active
    // generator (the same one the refresh engine uses).
    public static String manualInspect(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        return activeInstance == null ? "no active generator"
            : activeInstance.manualInspectOn(level, pos);
    }

    public static String manualClear(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        return activeInstance == null ? "no active generator"
            : activeInstance.manualClearOn(level, pos);
    }

    public static String manualPlace(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        return activeInstance == null ? "no active generator"
            : activeInstance.manualPlaceOn(level, pos);
    }

    public static String manualDone(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        return activeInstance == null ? "no active generator"
            : activeInstance.manualDoneOn(level, pos);
    }

    public static ChunkPos manualPick(
            net.minecraft.server.level.ServerLevel level, int radius) {
        if (level == null) return null;
        List<ChunkPos> candidates = PersistentChunkRefreshIndex
            .getVisitedChunksNearPlayers(level, radius);
        ChunkPos best = null;
        long bestD = Long.MAX_VALUE;
        var p = level.players().isEmpty() ? null : level.players().get(0);
        for (ChunkPos cp : candidates) {
            if (!level.hasChunk(cp.x, cp.z)) continue;
            if (!PersistentChunkRefreshIndex.needsRefresh(level, cp.x, cp.z))
                continue;
            long d = p == null ? 0
                : (long) (cp.x - p.chunkPosition().x) * (cp.x - p.chunkPosition().x)
                + (long) (cp.z - p.chunkPosition().z) * (cp.z - p.chunkPosition().z);
            if (d < bestD) { bestD = d; best = cp; }
        }
        if (best != null) ManualJumpStep.setTarget(best);
        return best;
    }

    public String manualInspectOn(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null) return "no chunk selected";
        boolean loaded = level.hasChunk(pos.x, pos.z);
        boolean stale = PersistentChunkRefreshIndex.needsRefresh(level, pos.x, pos.z);
        int owned = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
        int attributed = net.buildtheearth.terraplusplus.generator.osm
            .OsmBlockAttributionIndex.recordedBlocks(level, pos.x, pos.z);
        var cached = refreshStructureCache.get(ck(pos.x, pos.z));
        return "chunk " + pos.x + "," + pos.z
            + " | loaded=" + loaded
            + " | needsRefresh=" + stale
            + " | year=" + TerraTimeManager.getCurrentYear()
            + " | ownedBlocks=" + owned
            + " | attributedBlocks=" + attributed
            + " | structuresInCache=" + (cached == null ? "none" : cached.size());
    }

    public String manualClearOn(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null) return "no chunk selected";
        if (!level.hasChunk(pos.x, pos.z)) return "chunk not loaded - walk there first";
        long t0 = System.currentTimeMillis();
        try {
            LevelChunk ch = level.getChunk(pos.x, pos.z);
            int ownedBefore = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
            int attributed = net.buildtheearth.terraplusplus.generator.osm
                .OsmBlockAttributionIndex.recordedBlocks(level, pos.x, pos.z);
            List<OsmStructureIndex.OsmStructure> structs =
                refreshStructureCache.get(ck(pos.x, pos.z));
            boolean fromCache = structs != null;
            if (structs == null) structs = fetchStructuresCachedOnly(level, ch);

            boolean cleared = GeneratedBlockOwnershipIndex
                .clearOwnedBlocks(level, pos);
            PersistentChunkRefreshIndex.markChunkRefreshing(pos.x, pos.z);
            beginHistoricalWriteCapture();
            boolean ok = refreshChunkForYear(level, ch, structs);
            List<GeneratedBlockOwnershipIndex.OwnedBlock> writes =
                endHistoricalWriteCapture();
            if (ok) {
                refreshOwnershipCache.put(ck(pos.x, pos.z), writes);
                if (structs != null && !structs.isEmpty())
                    refreshStructureCache.put(ck(pos.x, pos.z), structs);
                clearBoundaryOrphans(level, pos.x, pos.z);
            }
            int ownedAfter = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
            String msg = "STAGE 1 (clear) " + pos.x + "," + pos.z
                + " | cleared=" + cleared
                + " | owned " + ownedBefore + " -> " + ownedAfter
                + " | surfaceWrites=" + writes.size()
                + " | structs=" + (structs == null ? "unavailable" : structs.size())
                + (fromCache ? " (cached)" : " (fetched)")
                + " | attributed=" + attributed
                + " | ok=" + ok
                + " | " + (System.currentTimeMillis() - t0) + "ms";
            net.buildtheearth.terraplusplus.generator.historical
                .ChunkStatusMarkers.set(level, pos.x, pos.z,
                    net.buildtheearth.terraplusplus.generator.historical
                        .ChunkStatusMarkers.Status.CLEARED);
            ManualJumpStep.setStage("cleared");
            ManualJumpStep.setLastResult(msg);
            return msg;
        } catch (Exception e) {
            return "STAGE 1 failed: " + e;
        }
    }

    public String manualPlaceOn(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null) return "no chunk selected";
        if (!level.hasChunk(pos.x, pos.z)) return "chunk not loaded - walk there first";
        long t0 = System.currentTimeMillis();
        try {
            LevelChunk ch = level.getChunk(pos.x, pos.z);
            boolean stale = PersistentChunkRefreshIndex
                .needsRefresh(level, pos.x, pos.z);
            int ownedBefore = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
            int attributed = net.buildtheearth.terraplusplus.generator.osm
                .OsmBlockAttributionIndex.recordedBlocks(level, pos.x, pos.z);
            boolean ok = refreshStructuresForChunk(level, ch);
            int ownedAfter = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
            ch.setUnsaved(true);
            boolean bug = !stale && ownedAfter == 0 && attributed > 0;
            String msg = "STAGE 2 (place) " + pos.x + "," + pos.z
                + " | needsRefreshAtEntry=" + stale
                + " | ok=" + ok
                + " | owned " + ownedBefore + " -> " + ownedAfter
                + " | attributed=" + attributed
                + " | " + (System.currentTimeMillis() - t0) + "ms"
                + (bug ? "  <-- EMPTY LOT: the chunk was not stale, so pass 2 "
                       + "skipped and nothing was placed" : "");
            net.buildtheearth.terraplusplus.generator.historical
                .ChunkStatusMarkers.set(level, pos.x, pos.z,
                    ownedAfter > 0
                        ? net.buildtheearth.terraplusplus.generator.historical
                            .ChunkStatusMarkers.Status.COMPLETE
                        : net.buildtheearth.terraplusplus.generator.historical
                            .ChunkStatusMarkers.Status.EMPTY);
            ManualJumpStep.setStage("placed");
            ManualJumpStep.setLastResult(msg);
            return msg;
        } catch (Exception e) {
            return "STAGE 2 failed: " + e;
        }
    }

    public String manualDoneOn(
            net.minecraft.server.level.ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null) return "no chunk selected";
        try {
            int owned = GeneratedBlockOwnershipIndex.ownedCount(level, pos);
            int attributed = net.buildtheearth.terraplusplus.generator.osm
                .OsmBlockAttributionIndex.recordedBlocks(level, pos.x, pos.z);
            if (owned == 0 && attributed > 0)
                return "STAGE 3 refused: 0 owned blocks but " + attributed
                    + " on record - that would stamp an empty lot. "
                    + "Run place again.";
            PersistentChunkRefreshIndex.markChunkRefreshed(level, pos.x, pos.z);
            ManualJumpStep.setStage("done");
            String msg = "STAGE 3 (done) " + pos.x + "," + pos.z
                + " | stamped year " + TerraTimeManager.getCurrentYear()
                + " | ownedBlocks=" + owned;
            ManualJumpStep.setLastResult(msg);
            return msg;
        } catch (Exception e) {
            return "STAGE 3 failed: " + e;
        }
    }

    public static void scheduleSingleChunkRefresh(
            net.minecraft.server.level.ServerLevel level,
            ChunkPos cp){
        if (net.buildtheearth.terraplusplus.generator.historical
                .ManualJumpStep.isSuspended()) return;
        if(activeInstance==null||level==null
                ||!level.hasChunk(cp.x,cp.z))return;
        PersistentChunkRefreshIndex.markChunkRefreshQueued(cp.x, cp.z);
        if (USE_REFRESH_ENGINE) {
            activeInstance.getRefreshEngine().submit(cp,
                net.buildtheearth.terraplusplus.generator
                    .historical.RefreshEngine.Reason.CHUNK_LOAD);
            return;
        }
        qv(cp);
        if(activeInstance.getWorldConfig()
                .hasAnyStructures())
            qs(cp);
    }

    public static void scheduleVegRefreshOnly(
            net.minecraft.server.level.ServerLevel level,
            ChunkPos cp){
        if(activeInstance==null||level==null)return;
        var chunk=level.getChunkSource()
            .getChunk(cp.x,cp.z,false);
        if(chunk==null)return;
        PersistentChunkRefreshIndex.markChunkRefreshQueued(cp.x, cp.z);
        qv(cp);}

    public static void scheduleLoadedChunkRefresh(
            net.minecraft.server.level.ServerLevel level){
        if (net.buildtheearth.terraplusplus.generator.historical
                .ManualJumpStep.isSuspended()) return;
        if(activeInstance==null||level==null)return;
        int va=0,sa=0,deferred=0;
        List<ChunkPos> refreshOrder = PersistentChunkRefreshIndex
                .getLoadedChunkSnapshot(level);
        // A ConcurrentHashMap snapshot has arbitrary order. Refresh the
        // nearest player area first so a time jump becomes visibly coherent
        // without making distant loaded chunks compete for source work.
        refreshOrder.sort(java.util.Comparator.comparingLong(cp -> {
            long best = Long.MAX_VALUE;
            for (ServerPlayer player : level.players()) {
                long dx = (long) cp.x - player.chunkPosition().x;
                long dz = (long) cp.z - player.chunkPosition().z;
                best = Math.min(best, dx * dx + dz * dz);
            }
            return best;
        }));
        for(ChunkPos cp: refreshOrder){
            if(!level.hasChunk(cp.x,cp.z))continue;
            long nearest = Long.MAX_VALUE;
            for (ServerPlayer player : level.players()) {
                long dx = (long) cp.x - player.chunkPosition().x;
                long dz = (long) cp.z - player.chunkPosition().z;
                nearest = Math.min(nearest, dx * dx + dz * dz);
            }
            if (!level.players().isEmpty()
                    && nearest > (long) TIMEJUMP_IMMEDIATE_RADIUS * TIMEJUMP_IMMEDIATE_RADIUS) {
                PersistentChunkRefreshIndex.markChunkDeferred(cp.x, cp.z);
                deferred++;
                continue;
            }
            if (va >= TIMEJUMP_IMMEDIATE_MAX
                    || (activeInstance.getWorldConfig().hasAnyStructures()
                    && sa >= TIMEJUMP_IMMEDIATE_MAX)) {
                PersistentChunkRefreshIndex.markChunkDeferred(cp.x, cp.z);
                deferred++;
                continue;
            }
            PersistentChunkRefreshIndex.markChunkRefreshQueued(cp.x, cp.z);
            if (USE_REFRESH_ENGINE) {
                if (activeInstance.getRefreshEngine().submit(cp,
                        net.buildtheearth.terraplusplus.generator
                            .historical.RefreshEngine.Reason.TIME_JUMP))
                    va++;
                continue;
            }
            if(qv(cp))va++;
            if(activeInstance.getWorldConfig()
                    .hasAnyStructures()
                    &&qs(cp))sa++;
        }
        // TIMEJUMP DRAIN FIX: a jump just queued a burst of
        // chunks the player is actively waiting on — let the
        // engine drain at burst budget for the next minute
        // instead of 8ms/tick politeness.
        if (USE_REFRESH_ENGINE && va > 0)
            activeInstance.getRefreshEngine().burst();
        LOGGER.info(
            "Scheduled refresh: +{}veg +{}struct deferred={}"
            +" loadedNow={} queued={}",
            va,sa,deferred,
            PersistentChunkRefreshIndex
                .getLoadedChunkCount(),
            getRefreshQueueSize());}

    public static boolean hasRefreshPending(){
        if (USE_REFRESH_ENGINE && activeInstance != null
                && activeInstance.refreshEngine != null
                && !activeInstance.refreshEngine.isIdle())
            return true;
        return !refreshQueue.isEmpty()
            ||!structureRefreshQueue.isEmpty();}

    public static int getRefreshQueueSize(){
        int engine = (USE_REFRESH_ENGINE
            && activeInstance != null
            && activeInstance.refreshEngine != null)
            ? activeInstance.refreshEngine.depth() : 0;
        return engine + refreshQueue.size()
            +structureRefreshQueue.size();}

    // ── TREE/VEGETATION CHECK ─────────────────────────────────
    private static boolean isTreeOrVegetation(
            BlockState s){
        if(s==null||s.isAir())return false;
        return isTreeBlock(s)
            ||s.is(Blocks.GRASS)
            ||s.is(Blocks.TALL_GRASS)
            ||s.is(Blocks.FERN)
            ||s.is(Blocks.LARGE_FERN)
            ||s.is(Blocks.DEAD_BUSH)
            ||s.is(Blocks.DANDELION)
            ||s.is(Blocks.POPPY)
            ||s.is(Blocks.CORNFLOWER)
            ||s.is(Blocks.AZURE_BLUET)
            ||s.is(Blocks.MOSS_CARPET)
            ||s.is(Blocks.SUGAR_CANE)
            ||s.is(Blocks.WHEAT)
            ||s.is(Blocks.FARMLAND)
            ||s.is(Blocks.BAMBOO)
            ||s.is(Blocks.VINE);}

    // ── STRUCTURE FOOTPRINT CHECK ─────────────────────────────
    private static boolean isInsideAnyStructure(
            double lat,double lon,
            List<OsmStructureIndex.OsmStructure> structs){
        if(structs==null||structs.isEmpty())
            return false;
        for(var s:structs){
            if(s.tunnel||s.underground)
                continue;
            if(s.nodes==null||s.nodes.length<2)
                continue;
            if(lat<s.minLat-0.0002
                    ||lat>s.maxLat+0.0002
                    ||lon<s.minLon-0.0002
                    ||lon>s.maxLon+0.0002)
                continue;
            if(s.isArea&&s.nodes.length>=3){
                if(s.containsPoint(lat,lon))
                    return true;
            }else{
                if(isNearLine(lat,lon,s.nodes,
                        getLineMargin(s.type)))
                    return true;
            }
        }
        return false;}

    private static double getLineMargin(
            OsmStructureIndex.StructureType type){
        return switch(type){
            case ROAD->0.00006;
            case FOOTWAY,CYCLEWAY->0.00003;
            case RAILWAY->0.00004;
            default->0.00005;
        };}

    private static boolean isNearLine(
            double lat,double lon,
            OsmStructureIndex.OsmNode[] nodes,
            double margin){
        for(int i=0;i<nodes.length-1;i++){
            double d=OsmStructureIndex.OsmStructure
                .ptSegDist(lat,lon,
                    nodes[i].lat,nodes[i].lon,
                    nodes[i+1].lat,nodes[i+1].lon);
            if(d<margin)return true;
        }
        return false;}

    // ── ROAD TYPE CHECK ───────────────────────────────────────
    private static boolean isRoadType(
            OsmStructureIndex.StructureType type){
        return type==OsmStructureIndex
                .StructureType.ROAD
            ||type==OsmStructureIndex
                .StructureType.FOOTWAY
            ||type==OsmStructureIndex
                .StructureType.CYCLEWAY
            ||type==OsmStructureIndex
                .StructureType.RAILWAY;}

    // ── CLEAR TREES IN STRUCTURE FOOTPRINT ────────────────────
    private static void clearTreesInFootprint(
            net.minecraft.server.level.ServerLevel level,
            int bx,int groundY,int bz){
        BlockPos.MutableBlockPos pos=
            new BlockPos.MutableBlockPos();
        for(int y=groundY+1;
                y<=Math.min(groundY+60,XY-1);y++){
            pos.set(bx,y,bz);
            BlockState s=level.getBlockState(pos);
            if(s.isAir())continue;
            if(isTreeOrVegetation(s))
                setHistoricalBlock(level, pos,AIR,3);
            else break;
        }
        pos.set(bx,groundY,bz);
        BlockState surf=level.getBlockState(pos);
        if(surf.is(Blocks.DIRT)){
            pos.set(bx,groundY+1,bz);
            if(level.getBlockState(pos).isAir()){
                pos.set(bx,groundY,bz);
                setHistoricalBlock(level, pos,GRASS,3);
            }
        }
    }

    // ── CLEAR CHUNK BOUNDARY ORPHANS ──────────────────────────
    private static void clearBoundaryOrphans(net.minecraft.server.level.ServerLevel level,int chunkX,int chunkZ) {
        // Fixed Layer-2.1 ring is captured once at time jump; no recursive discovery.
    }

    // ── SEND CHUNK TO CLIENT ──────────────────────────────────
    // Called ONCE after all structures are fully placed.
    // Walks entire chunk surface and sends block updates
    // for ALL non-air blocks in the structure height range.
    // This is NOT per-block during placement — it is one
    // batch after everything is done, so no visual chaos.
    private static void sendChunkToClients(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk chunk){
        try{
            chunk.setUnsaved(true);

            // NOTE: the 16x16 WORLD_SURFACE scan that used to compute a
            // globalMinY/globalMaxY window is gone with the per-block loop.
            // The chunk packet carries every section, so there is nothing to
            // bound.

            // ONE packet for the whole chunk.
            //
            // This used to loop 16 x 16 x (span) and call
            // level.sendBlockUpdated() for every non-air block. With the
            // span of sy-2..sy+60 that is 15,872 block reads and up to
            // ~15,000 individual packets PER CHUNK -- and at 2 chunks/tick,
            // ~31,700 per tick, each also triggering lighting and neighbour
            // shape updates on the server thread. It was one of the two main
            // causes of "Can't keep up!".
            //
            // ClientboundLevelChunkWithLightPacket resends the entire chunk,
            // including block entities and light, in a single packet. The
            // file header claimed this was already being done; it was not.
            var pkt=new net.minecraft.network.protocol.game
                .ClientboundLevelChunkWithLightPacket(
                    chunk,level.getLightEngine(),null,null);
            int cx=chunk.getPos().x, cz=chunk.getPos().z;
            for(ServerPlayer p:level.players()){
                // Only players tracking this chunk. View distance is in
                // chunks, so compare in chunk space.
                int vd=level.getServer().getPlayerList()
                    .getViewDistance()+1;
                if(Math.abs((p.blockPosition().getX()>>4)-cx)<=vd
                        &&Math.abs((p.blockPosition().getZ()>>4)-cz)<=vd)
                    p.connection.send(pkt);
            }
        }catch(Exception e){
            LOGGER.debug(
                "sendChunkToClients [{},{}]: {}",
                chunk.getPos().x,chunk.getPos().z,
                e.getMessage());
        }
    }

    // ── FETCH STRUCTURES SHARED HELPER ────────────────────────
    /**
     * NON-BLOCKING structure lookup for the server tick thread.
     *
     * ROOT CAUSE OF "Can't keep up!":
     * drainRefreshQueue() runs inside ServerTickEvent, i.e. on the server main
     * thread, and called fetchStructuresForChunk(..., 8000) which ends in
     * CompletableFuture.get(8000 ms). A single cache miss therefore froze the
     * whole server for up to 8 s = 160 ticks of debt. With the post-jump burst
     * of 64 chunks/tick the theoretical worst case is 64 x 8 s = 512 s in ONE
     * tick, and the log shows exactly this shape: a time jump queues 1,216
     * chunks at 00:02:35 and by 00:02:56 the server is 2,933 ticks behind --
     * 106 s of new debt in 21 s of wall clock.
     *
     * This variant never waits. If the data is already in memory it is
     * returned; otherwise the tile is handed to AsyncStructureManager (which
     * already exists and already works -- the log shows "OSM retry success"
     * 2.3 s after a queued retry) and null is returned so the caller re-queues
     * the chunk. The chunk fills in a second or two later instead of stalling
     * the world.
     *
     * @return structures if cached, or null when not ready yet
     */
    private List<OsmStructureIndex.OsmStructure>
            fetchStructuresCachedOnly(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch){
        try{
            var d=getDf();
            if(d==null||!d.isProjectionLoaded())return null;
            double[] gc=d.toGeo(
                ch.getPos().getMinBlockX()+8,
                ch.getPos().getMinBlockZ()+8);
            if(gc==null||Double.isNaN(gc[0])
                    ||Double.isNaN(gc[1]))return List.of();

            double mnLa=gc[1],mxLa=gc[1];
            double mnLo=gc[0],mxLo=gc[0];
            for(double[] g:new double[][]{
                d.toGeo(ch.getPos().getMinBlockX(),
                    ch.getPos().getMinBlockZ()),
                d.toGeo(ch.getPos().getMinBlockX()+15,
                    ch.getPos().getMinBlockZ()),
                d.toGeo(ch.getPos().getMinBlockX(),
                    ch.getPos().getMinBlockZ()+15),
                d.toGeo(ch.getPos().getMinBlockX()+15,
                    ch.getPos().getMinBlockZ()+15)})
                if(g!=null&&!Double.isNaN(g[0])
                        &&!Double.isNaN(g[1])){
                    mnLa=Math.min(mnLa,g[1]);
                    mxLa=Math.max(mxLa,g[1]);
                    mnLo=Math.min(mnLo,g[0]);
                    mxLo=Math.max(mxLo,g[0]);}

            // Historical refresh must use the same OHM → OSM → VIDA →
            // Microsoft accepted result as async placement, never raw OSM.
            if (worldConfig.timeEnabled) {
                AsyncStructureManager async = getAsyncManager();
                List<OsmStructureIndex.OsmStructure> accepted = async
                        .getCompletedStructures((mnLa + mxLa) / 2,
                                (mnLo + mxLo) / 2,
                                mnLa, mxLa, mnLo, mxLo);
                if (accepted != null) return accepted;
                async.queueRetry((mnLa + mxLa) / 2,
                        (mnLo + mxLo) / 2, ch.getPos().x, ch.getPos().z);
                // ── APPETIZER (live path — RUN-12 FIX) ──────────
                // The original appetizer branch lived in
                // fetchStructuresForChunk, which lost its last
                // caller in the RefreshEngine migration: runs
                // 10-12 had tiles resident (26 cached) yet zero
                // APPETIZER lines, because THIS method is what
                // EngineWorker.peekData actually calls. Server
                // thread, so budget=0: plate only what prefetch
                // already made resident, never wait. Year filter
                // mirrors the cached path below — at 3000 BCE an
                // appetizer of modern buildings would be wrong.
                // RUN-13 FIX (churn): only serve when the OSM
                // tile is genuinely NOT resident. Run 13 proved
                // the serve->swap cycle works (117/117) but all
                // serves happened AFTER OSM arrived (async merge
                // still combining) — each was instantly swapped
                // by presenceCheck = pointless double placement.
                // areTilesLoaded is a pure map lookup.
                // RUN-16 FIX (deleted roads/buildings): the
                // appetizer must NEVER be served as REFRESH
                // data for a chunk that already has content.
                // The refresh pipeline wipes first and
                // re-places from whatever this method returns —
                // during the post-jump burst the merge was
                // often still combining, so decorated chunks
                // got wiped and re-placed with a handful of
                // Overture silhouettes (and the corrective
                // swap deferred). Appetizer is for EMPTY
                // plates only: presence < DECORATED. A
                // decorated chunk parks in NEEDS_DATA until
                // the complete merge exists — no data, no wipe.
                if (APPETIZER_SERVING
                        && getChunkPresence(ch) < PRESENCE_DECORATED
                        && !getStructureIndex().areTilesLoaded(
                            mnLa, mxLa, mnLo, mxLo)) {
                    var ovOsm = net.buildtheearth.terraplusplus
                        .generator.osm.OvertureOsmIndex
                        .getInstance().getStructuresForArea(
                            mnLa, mxLa, mnLo, mxLo, 0);
                    if(ovOsm!=null&&!studioPatch.empty())ovOsm=ovOsm.stream().filter(candidateWay->!getStructureIndex().reservedFallback(candidateWay)).toList();
                    if (ovOsm != null && !ovOsm.isEmpty()) {
                        int year = TerraTimeManager.getCurrentYear();
                        List<OsmStructureIndex.OsmStructure> vis =
                            new ArrayList<>(ovOsm.size());
                        for (var s : ovOsm)
                            if (HistoricalDateParser.isVisibleAt(
                                    s.startYear, s.endYear,
                                    year, true))
                                vis.add(s);
                        if (!vis.isEmpty()) {
                            net.buildtheearth.terraplusplus
                                .generator.historical
                                .ProvisionalServing.markServed(
                                    ch.getPos().x, ch.getPos().z,
                                    (mnLa + mxLa) / 2,
                                    (mnLo + mxLo) / 2, vis.size());
                            return vis;
                        }
                    }
                }
                return null;
            }

            // Are the OSM tiles already resident? areTilesLoaded() is a pure
            // map lookup and never touches the network.
            if(!getStructureIndex().areTilesLoaded(
                    mnLa,mxLa,mnLo,mxLo)){
                getAsyncManager().queueRetry(
                    (mnLa+mxLa)/2,(mnLo+mxLo)/2,
                    ch.getPos().x,ch.getPos().z);
                // APPETIZER (live path, non-time worlds): same
                // 0ms resident-only serve as the timeEnabled
                // branch above. RUN-12 FIX.
                if (APPETIZER_SERVING) {
                    var ovOsm = net.buildtheearth.terraplusplus
                        .generator.osm.OvertureOsmIndex
                        .getInstance().getStructuresForArea(
                            mnLa, mxLa, mnLo, mxLo, 0);
                    if(ovOsm!=null&&!studioPatch.empty())ovOsm=ovOsm.stream().filter(candidateWay->!getStructureIndex().reservedFallback(candidateWay)).toList();
                    if (ovOsm != null && !ovOsm.isEmpty()) {
                        net.buildtheearth.terraplusplus
                            .generator.historical
                            .ProvisionalServing.markServed(
                                ch.getPos().x, ch.getPos().z,
                                (mnLa + mxLa) / 2,
                                (mnLo + mxLo) / 2, ovOsm.size());
                        return new ArrayList<>(ovOsm);
                    }
                }
                return null;
            }

            // ── NOT RESIDENT IS NOT "EMPTY" (2026-12-30) ──────
            // This method promises null when the data is not ready, and the
            // index below can only answer from memory. A tile that was never
            // fetched (or was evicted, e.g. after a restart) is skipped by
            // collectFromKeys, so the answer for a chunk full of buildings came
            // back as an EMPTY LIST - indistinguishable from a field. The
            // refresh engine accepted that as "data ready, nothing to place",
            // cleared the chunk and stamped it done: the station that generated
            // perfectly while the player was away was wiped the moment the
            // player came close. Return null (retry) while a needed tile is
            // absent; a tile that is present but bad is still a real answer.
            if (getStructureIndex() == null
                    || !getStructureIndex().hasResidentTiles(
                        mnLa, mxLa, mnLo, mxLo)) {
                return null;
            }

            // Cache-resident path: getStructuresForChunk (no "Blocking")
            // reads memory only.
            List<OsmStructureIndex.OsmStructure> all=
                new ArrayList<>();
            var os=getStructureIndex()
                .getStructuresForChunk(
                    mnLa,mxLa,mnLo,mxLo,worldConfig);
            if(os!=null&&!os.isEmpty())all.addAll(os);

            // ── YEAR FILTER ──────────────────────────────────
            // MUST mirror fetchStructuresForChunk, which routes through
            // HistoricalStructureManager and therefore applies
            // HistoricalDateParser.isVisibleAt() to every structure.
            //
            // This method reads the RAW OSM index, which is year-agnostic.
            // Without the filter below every building rendered regardless of
            // the current year, so teleporting at 3000 BCE produced a modern
            // city in the surrounding chunks while the rest of the world was
            // correctly empty. Regression introduced when this non-blocking
            // path was added; the blocking path it replaced always had the
            // timeEnabled branch.
            if(worldConfig.timeEnabled&&!all.isEmpty()){
                int year=TerraTimeManager.getCurrentYear();
                List<OsmStructureIndex.OsmStructure> visible=
                    new ArrayList<>(all.size());
                for(var s:all)
                    if(HistoricalDateParser.isVisibleAt(
                            s.startYear,s.endYear,year,true))
                        visible.add(s);
                return visible;
            }
            return all;
        }catch(Exception e){
            return null;
        }
    }

    private List<OsmStructureIndex.OsmStructure>
            fetchStructuresForChunk(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch,long timeoutMs){
        try{
            var d=getDf();
            if(d==null||!d.isProjectionLoaded())
                return null;
            double[] gc=d.toGeo(
                ch.getPos().getMinBlockX()+8,
                ch.getPos().getMinBlockZ()+8);
            if(gc==null||Double.isNaN(gc[0])
                    ||Double.isNaN(gc[1]))
                return List.of();
            double mnLa=gc[1],mxLa=gc[1];
            double mnLo=gc[0],mxLo=gc[0];
            for(double[] g:new double[][]{
                d.toGeo(ch.getPos().getMinBlockX(),
                    ch.getPos().getMinBlockZ()),
                d.toGeo(ch.getPos().getMinBlockX()+15,
                    ch.getPos().getMinBlockZ()),
                d.toGeo(ch.getPos().getMinBlockX(),
                    ch.getPos().getMinBlockZ()+15),
                d.toGeo(ch.getPos().getMinBlockX()+15,
                    ch.getPos().getMinBlockZ()+15)})
                if(g!=null&&!Double.isNaN(g[0])
                        &&!Double.isNaN(g[1])){
                    mnLa=Math.min(mnLa,g[1]);
                    mxLa=Math.max(mxLa,g[1]);
                    mnLo=Math.min(mnLo,g[0]);
                    mxLo=Math.max(mxLo,g[0]);}
            List<OsmStructureIndex.OsmStructure> all=
                new ArrayList<>();
            boolean osmPending=false;
            if(worldConfig.timeEnabled){
                var merged=getHistoricalManager()
                    .getStructuresForChunk(
                        mnLa,mxLa,mnLo,mxLo,
                        timeoutMs);
                if(merged==null){
                    // APPETIZER PROTOCOL: OSM/OHM still cooking.
                    // Old behaviour: return null -> bare chunk
                    // until async retry. New: serve the fast
                    // sources NOW, mark provisional; the OSM
                    // arrival hook swaps in the main course.
                    osmPending=true;
                }else if(!merged.visible.isEmpty())
                    all.addAll(merged.visible);
            }else{
                String src=activeSource;
                if("osm".equals(src)
                        ||"both".equals(src)){
                    var os=getStructureIndex()
                        .getStructuresForChunkBlocking(
                            mnLa,mxLa,mnLo,mxLo,
                            worldConfig,timeoutMs);
                    if(os==null){
                        osmPending=true; // appetizer path below
                    }else if(!os.isEmpty())all.addAll(os);
                }
                // ── TIER 3: VIDA (after OSM, before Microsoft) ──
                List<SourceCooperativeIndex.VidaBuilding>
                    vidaAccepted=new ArrayList<>();
                if(("vida".equals(src)
                        ||"both".equals(src))
                        &&worldConfig.vidaBuildings)
                    try{
                        var vb=getVidaIndex()
                            .getBuildingsForChunkBlocking(
                                mnLa,mxLa,mnLo,mxLo,
                                timeoutMs,null);
                        if(vb!=null){
                            // Remove this dataset's positional bias against
                            // OSM before any comparison. Measured per region
                            // at runtime; see SourceAlignment.
                            var vPrints=new ArrayList<
                                FootprintAlignment.Print>(vb.size());
                            for(var b:vb)
                                vPrints.add(FootprintAlignment.Print.of(b));
                            var vShift=SourceAlignment.shiftFor(
                                "vida",(mnLa+mxLa)/2,(mnLo+mxLo)/2,
                                vPrints,all);
                            for(var raw:vb){
                                var b=raw.shifted(vShift.dLat,vShift.dLon);
                                if(getStructureIndex().reserved(b))continue;
                                if(SourceCooperativeIndex
                                        .overlapsExisting(b,all))
                                    continue;
                                // ML footprints sometimes land on the
                                // carriageway; OSM has no building there to
                                // compare against, so reject by road geometry.
                                if(FootprintAlignment.sitsOnRoad(
                                        FootprintAlignment.Print.of(b),all))
                                    continue;
                                vidaAccepted.add(b);
                                all.add(b.toOsmStructure());}}
                    }catch(Exception e){
                        LOGGER.debug("VIDA fetch [{},{}]: {}",
                            ch.getPos().x,ch.getPos().z,
                            e.getMessage());}
                if(("overture".equals(src)
                        ||"both".equals(src))
                        &&worldConfig.overtureBuildings)
                    try{
                        var ov=getMicrosoftIndex();
                        if(ov.isEnabled()){
                            var ob=ov
                                .getBuildingsForChunkBlocking(
                                    mnLa,mxLa,mnLo,mxLo,
                                    timeoutMs);
                            if(ob!=null&&!ob.isEmpty()){
                                // Microsoft has its own, different bias.
                                var mPrints=new ArrayList<
                                    FootprintAlignment.Print>(ob.size());
                                for(var b:ob)
                                    mPrints.add(
                                        FootprintAlignment.Print.of(b));
                                var mShift=SourceAlignment.shiftFor(
                                    "overture",(mnLa+mxLa)/2,(mnLo+mxLo)/2,
                                    mPrints,all);
                                for(var raw:ob){
                                    var b=raw.shifted(
                                        mShift.dLat,mShift.dLon);
                                        if(getStructureIndex().reserved(b))continue;
                                    // Lowest tier: yield to
                                    // OSM and to VIDA.
                                    if(overlaps(b,all))
                                        continue;
                                    if(SourceCooperativeIndex
                                            .overlapsVida(
                                                b,vidaAccepted))
                                        continue;
                                    if(FootprintAlignment.sitsOnRoad(
                                            FootprintAlignment.Print.of(b),
                                            all))
                                        continue;
                                    all.add(
                                        b.toOsmStructure());}}
                        }
                    }catch(Exception e){
                        LOGGER.debug(
                            "FetchStruct [{},{}]: {}",
                            ch.getPos().x,
                            ch.getPos().z,
                            e.getMessage());
                    }
            }

            // ── APPETIZER (cold-start progressive serve) ──────
            // OSM tile still cooking: serve the fast sources NOW
            // (appetizer hierarchy: VIDA/Google > Microsoft; the
            // Overture(OSM) GeoParquet tier upgrades this later)
            // and record the chunk as provisional. When the OSM
            // tile lands, AsyncStructureManager fires the swap.
            // Warm areas never reach here (OSM answers from disk
            // instantly), so this is strictly a cold-start path.
            if(osmPending){
                if(!APPETIZER_SERVING)
                    return null;   // feature off: old behaviour
                int before=all.size();
                try{
                    // OVERTURE(OSM) — appetizer tier 1. The
                    // real Overture: OSM-derived planet tiles,
                    // fast even on a truly cold first visit
                    // (run 9 proved MSFT/VIDA are NOT: 40s/143s
                    // cold, so OSM won the race and the
                    // appetizer starved). Buildings AND roads.
                    // RUN-10 FIX: 1500ms starved from India —
                    // 2-3 range reads x ~400ms RTT x 3 themes.
                    // 6s bounded on a worker thread is legal
                    // (tier-2 rules) and OSM itself takes 15s+.
                    var ovOsm=net.buildtheearth.terraplusplus
                        .generator.osm.OvertureOsmIndex
                        .getInstance()
                        .getStructuresForArea(
                            mnLa,mxLa,mnLo,mxLo,6000);
                    if(ovOsm!=null&&!studioPatch.empty())ovOsm=ovOsm.stream().filter(candidateWay->!getStructureIndex().reservedFallback(candidateWay)).toList();
                    if(ovOsm!=null&&!ovOsm.isEmpty())
                        all.addAll(ovOsm);
                    // VIDA (Google) — appetizer tier 2
                    if(worldConfig.vidaBuildings){
                        var vb=getVidaIndex()
                            .getBuildingsForChunkBlocking(
                                mnLa,mxLa,mnLo,mxLo,
                                1500,null);
                        if(vb!=null)
                            for(var b:vb){
                            if(getStructureIndex().reserved(b))continue;
                                if(SourceCooperativeIndex
                                        .overlapsExisting(b,all))
                                    continue;
                                all.add(b.toOsmStructure());}
                    }
                    // Microsoft — appetizer tier 3
                    if(worldConfig.overtureBuildings){
                        var ov=getMicrosoftIndex();
                        if(ov.isEnabled()){
                            var ob=ov
                                .getBuildingsForChunkBlocking(
                                    mnLa,mxLa,mnLo,mxLo,1500);
                            if(ob!=null)
                                for(var b:ob){
                                if(getStructureIndex().reserved(b))continue;
                                    if(overlaps(b,all))continue;
                                    all.add(b.toOsmStructure());}
                        }
                    }
                }catch(Exception e){
                    LOGGER.debug("appetizer [{},{}]: {}",
                        ch.getPos().x,ch.getPos().z,
                        e.getMessage());
                }
                if(all.size()>before){
                    // Something to serve: track for the swap.
                    net.buildtheearth.terraplusplus.generator
                        .historical.ProvisionalServing
                        .markServed(ch.getPos().x,
                            ch.getPos().z,
                            (mnLa+mxLa)/2,(mnLo+mxLo)/2,
                            all.size()-before);
                    return all;
                }
                // Appetizer kitchen also empty/cold: behave
                // exactly as before (null = pending, async
                // retry owns it).
                return null;
            }
            return all;
        }catch(Exception e){
            LOGGER.debug("fetchStructs [{},{}]: {}",
                ch.getPos().x,ch.getPos().z,
                e.getMessage());
            return null;
        }
    }

    // ── MARK CHUNK WITH CURRENT YEAR ──────────────────────────
    private void markChunkCurrentYear(ChunkAccess ch){
        try{
            var server=ServerLifecycleHooks
                .getCurrentServer();
            if(server==null||server.overworld()==null
                    ||ch==null)return;
            PersistentChunkRefreshIndex
                .markChunkRefreshed(
                    server.overworld(),
                    ch.getPos().x,
                    ch.getPos().z);
        }catch(Exception e){
            LOGGER.debug(
                "markChunkCurrentYear [{},{}]: {}",
                ch!=null?ch.getPos().x:0,
                ch!=null?ch.getPos().z:0,
                e.getMessage());
        }
    }

    // ── DRAIN REFRESH QUEUE ───────────────────────────────────
    // Pass 1: vegetation only (10/tick)
    //         No road placement — roads handled in pass 2
    // Pass 2: ALL structures — roads + buildings together
    //         via OsmStructureGenerator (2/tick)
    //         Client chunk resync after placement
    public void drainRefreshQueue(
            net.minecraft.server.level.ServerLevel level){
        if (net.buildtheearth.terraplusplus.generator.historical
                .ManualJumpStep.isSuspended()) return;

        // Water source downloads complete on AsyncWaterManager workers. Only
        // this server-thread drain mutates blocks in the now-ready chunks.
        if (asyncWaterManager != null) {
            for (int i = 0; i < 2; i++) {
                ChunkPos waterPos = asyncWaterManager.pollReady();
                if (waterPos == null) break;
                try {
                    if (level.hasChunk(waterPos.x, waterPos.z))
                        scheduleSingleChunkRefresh(level, waterPos);
                } catch (Exception e) {
                    LOGGER.debug("Async water placement [{},{}]: {}",
                            waterPos.x, waterPos.z, e.getMessage());
                }
            }
        }

        // ── UNIFIED ENGINE PATH ───────────────────────────────
        // One owner, time-budgeted, push-based data readiness.
        // The legacy dual-queue path below remains for A/B
        // comparison (USE_REFRESH_ENGINE=false).
        if (USE_REFRESH_ENGINE) {
            getRefreshEngine().tick(level);
            return;
        }

        // ── PASS 1: VEGETATION ONLY ──────────────────────────
    int refreshLimit =
        TerraChunkGenerator
            .postJumpRescanCountdown > 0
        ? REFRESH_PER_TICK_BURST
        : REFRESH_PER_TICK;
    int vp = 0;
    while (vp < refreshLimit
            && !refreshQueue.isEmpty()) {
            ChunkPos pos=refreshQueue.poll();
            if(pos==null)break;
            queuedVegRefresh.remove(rk(pos.x,pos.z));
            try{
                if(!level.hasChunk(pos.x,pos.z)){
                    vp++;continue;}
                if(!PersistentChunkRefreshIndex
                        .needsRefresh(
                            level,pos.x,pos.z)){
                    vp++;continue;}
                LevelChunk ch=
                    level.getChunk(pos.x,pos.z);
                long k=ck(pos.x,pos.z);
                // Fetch structures for tree clearing in footprints only.
                //
                // NON-BLOCKING. This runs on the server tick thread, so it
                // must never wait on the network. On a cache miss the tile is
                // queued for async fetch and the chunk is re-queued, which is
                // what the two-pass refresh was designed for.
                List<OsmStructureIndex.OsmStructure>
                    structs=null;
                if(worldConfig.hasAnyStructures()){
                    structs=fetchStructuresCachedOnly(
                        level,ch);
                    if(structs==null){
                        // Not resident yet. Put the chunk back and move on;
                        // do NOT stall the tick waiting for it.
                        if(queuedVegRefresh.add(
                                rk(pos.x,pos.z)))
                            refreshQueue.offer(pos);
                        vp++;continue;
                    }
                    if(!structs.isEmpty())
                        refreshStructureCache.put(
                            k,structs);
                }

                // Vegetation pass — clears trees at
                // structure footprints, no road placement. Target source data
                // is resident now, so it is safe to remove old tracked blocks.
                if (!GeneratedBlockOwnershipIndex.clearOwnedBlocks(level, pos)) {
                    if (queuedVegRefresh.add(rk(pos.x,pos.z)))
                        refreshQueue.offer(pos);
                    PersistentChunkRefreshIndex.markChunkRefreshFailed(pos.x, pos.z);
                    vp++; continue;
                }
                PersistentChunkRefreshIndex.markChunkRefreshing(pos.x, pos.z);
                beginHistoricalWriteCapture();
                if (!refreshChunkForYear(level,ch,structs)) {
                    // Projection/data readiness failed. Keep the durable year
                    // stale and retry rather than losing this refresh entry.
                    if (queuedVegRefresh.add(rk(pos.x,pos.z)))
                        refreshQueue.offer(pos);
                    endHistoricalWriteCapture();
                    PersistentChunkRefreshIndex.markChunkRefreshFailed(pos.x, pos.z);
                    vp++; continue;
                }

                refreshOwnershipCache.put(k, endHistoricalWriteCapture());
                vegetationPhaseComplete.add(rk(pos.x,pos.z));
                if(!worldConfig.hasAnyStructures()) {
                    vegetationPhaseComplete.remove(rk(pos.x,pos.z));
                    if (GeneratedBlockOwnershipIndex.commit(level, pos,
                            refreshOwnershipCache.remove(k))) {
                        PersistentChunkRefreshIndex
                            .markChunkRefreshed(level,pos.x,pos.z);
                    } else {
                        if (queuedVegRefresh.add(rk(pos.x,pos.z)))
                            refreshQueue.offer(pos);
                        PersistentChunkRefreshIndex.markChunkRefreshFailed(pos.x, pos.z);
                    }
                }

                clearBoundaryOrphans(level,
                    pos.x,pos.z);

            }catch(Exception e){
                LOGGER.debug("VegRefresh [{},{}]: {}",
                    pos.x,pos.z,e.getMessage());
                endHistoricalWriteCapture();
                if (queuedVegRefresh.add(rk(pos.x,pos.z)))
                    refreshQueue.offer(pos);
                PersistentChunkRefreshIndex.markChunkRefreshFailed(pos.x, pos.z);
            }
            vp++;
        }

        // ── PASS 2: ALL STRUCTURES (ROADS + BUILDINGS) ───────
        {
            int sp=0;
            while(sp<STRUCT_REFRESH_PER_TICK
                    &&!structureRefreshQueue.isEmpty()){
                ChunkPos pos=
                    structureRefreshQueue.poll();
                if(pos==null)break;
                queuedStructRefresh
                    .remove(rk(pos.x,pos.z));
                try{
                    if(!level.hasChunk(pos.x,pos.z)){
                        sp++;continue;}
                    if(!PersistentChunkRefreshIndex
                            .needsRefresh(
                                level,pos.x,pos.z)){
                        sp++;continue;}
                    LevelChunk ch=
                        level.getChunk(pos.x,pos.z);
                    long refreshKey = rk(pos.x,pos.z);
                    // Pass 2 is not allowed to commit the durable year before
                    // pass 1 completed. This prevents a fast structure cache
                    // hit from skipping vegetation/tree cleanup.
                    if (!vegetationPhaseComplete.contains(refreshKey)) {
                        if (queuedStructRefresh.add(refreshKey))
                            structureRefreshQueue.offer(pos);
                        sp++; continue;
                    }
                    PersistentChunkRefreshIndex.markChunkRefreshing(pos.x, pos.z);
                    boolean ok=
                        refreshStructuresForChunk(
                            level,ch);
                    if(ok) {
                        vegetationPhaseComplete.remove(refreshKey);
                        PersistentChunkRefreshIndex
                            .markChunkRefreshed(
                                level,pos.x,pos.z);
                    } else {
                        if (queuedStructRefresh.add(refreshKey))
                            structureRefreshQueue.offer(pos);
                        PersistentChunkRefreshIndex.markChunkRefreshFailed(pos.x, pos.z);
                    }
                }catch(Exception e){
                    LOGGER.debug(
                        "StructRefresh [{},{}]: {}",
                        pos.x,pos.z,e.getMessage());
                    if (queuedStructRefresh.add(rk(pos.x,pos.z)))
                        structureRefreshQueue.offer(pos);
                    PersistentChunkRefreshIndex.markChunkRefreshFailed(pos.x, pos.z);
                }
                sp++;
            }
        }

        // Evict stale cache entries
        if(refreshStructureCache.size()>2048)
            refreshStructureCache.clear();
    }

    // ── HISTORICAL WATER SYNC FOR LOADED CHUNKS ───────────────
    // Converts stale water blocks to the correct surface block
    // for the current year. For built-up areas at modern years,
    // places TUFF directly. For natural areas, places GRASS.
    // Called at the top of refreshChunkForYear() before
    // vegetation or structure placement.

        public boolean syncHistoricalWaterPublic(
            net.minecraft.server.level.ServerLevel level,
            net.minecraft.world.level.chunk.LevelChunk ch) {
        if (!worldConfig.waterBodies) return true;
        return syncHistoricalWater(level, ch);
    }

    /** @return true only when all water source decisions needed by this chunk
     * are resident; false keeps the refresh transaction stale for retry. */
    public boolean syncHistoricalWater(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch) {
        try {
            var d = getDf();
            if (d == null || !d.isProjectionLoaded())
                return false;
            boolean pendingWater = false;

            var rle  = getRle();
            var esa  = getWorldCover();
            int cmx  = ch.getPos().getMinBlockX();
            int cmz  = ch.getPos().getMinBlockZ();
            int mb   = level.getMinBuildHeight();
            int currentYear =
                TerraTimeManager.getCurrentYear();
            BlockPos.MutableBlockPos pos =
                new BlockPos.MutableBlockPos();

            int placedColumns = 0;
            int drainedColumns = 0;
            int seaRepaired = 0;
            int seaFilled = 0;

            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    int bx = cmx + lx;
                    int bz = cmz + lz;

                    // ── DETECT WATER COLUMN ────────────
                    // Scan downward from the heightmap
                    // surface looking for water blocks
                    int sy;
                    try {
                        sy = ch.getHeight(
                            Heightmap.Types
                                .WORLD_SURFACE,
                            lx, lz);
                    } catch (Exception e) {
                        continue;
                    }

                    if (sy <= MY + 5
                            || sy >= XY - 5)
                        continue;

                    boolean hasWater   = false;
                    int waterTopY      = -1;
                    int waterBottomY   = -1;

                    for (int y = sy;
                            y >= Math.max(
                                mb, sy - 40);
                            y--) {
                        pos.set(bx, y, bz);
                        BlockState bs =
                            level.getBlockState(pos);
                        if (bs.is(Blocks.WATER)) {
                            hasWater = true;
                            if (waterTopY < 0)
                                waterTopY = y;
                            waterBottomY = y;
                        } else if (hasWater) {
                            // First solid block below
                            // water — this is the floor
                            break;
                        }
                    }

                    // Do not require existing water here. A time jump can make
                    // an OHM/OSM water feature appear on terrain that was land
                    // in the previous year.

                    // ── GEO LOOKUP ────────────────────
                    double[] geo = d.toGeo(bx, bz);
                    if (geo == null) continue;
                    double lon = geo[0], lat = geo[1];
                    if (Double.isNaN(lat)
                            || Double.isNaN(lon))
                        continue;

                    // ── SKIP PERMANENT OCEAN ──────────
                    // Never drain real ocean —
                    // only inland / historical water
                    double baseElev;
                    try {
                        baseElev =
                            d.getElevationFast(
                                lat, lon);
                    } catch (Exception e) {
                        continue;
                    }

                    if (baseElev <= WEM) continue;

                    try {
                        var col = d.classify(bx, bz);
                        if (col.type ==
                                TerraDensityFunctions
                                .TerrainType.OCEAN
                            || col.type ==
                                TerraDensityFunctions
                                .TerrainType
                                .SHALLOW_WATER) {
                            // SEA REPAIR: classify now says
                            // ocean, but this column was born as
                            // fake dry land before the coastline
                            // area arrived (missing-sea bug).
                            // Carve it into real sea. Columns
                            // that already hold water are real
                            // ocean — never touched. Only a
                            // MAPPED sea (or a below--500m deep
                            // verdict, which cannot be dry land)
                            // may carve: a shallow elevation-only
                            // guess could be a dry basin.
                            if (!hasWater
                                && (col.mappedSea
                                    || col.elevationMeters <= WEM)
                                && placeSeaRepairColumn(
                                    level, ch, bx, bz,
                                    lx, lz, col, mb))
                                seaRepaired++;
                            continue;
                        }
                        if (col.type ==
                                TerraDensityFunctions
                                .TerrainType.LAND
                            && col.mappedLand
                            && hasWater
                            && waterTopY >= SL - 1
                            && waterTopY <= SL) {
                            // SEA REPAIR FILL: the coastline
                            // map says LAND, but this column
                            // holds sea-level water — it was
                            // painted as sea by a backup map
                            // (ESA 10 m squares or the elevation
                            // guess) before the coastline map
                            // arrived, leaving teeth of water
                            // cutting into the beach (and teeth
                            // of land where the neighbours used
                            // the coastline map). Fill it back
                            // into real land at the classify
                            // height. Only a MAPPED land verdict
                            // may fill — never an elevation
                            // guess, which could be wrong about
                            // real sea. A mapped river/lake
                            // feature vetoes the fill and keeps
                            // its normal handling below.
                            boolean mappedFeature = false;
                            try {
                                var fw = rle.analyze(
                                    bx, bz, lat, lon, baseElev);
                                mappedFeature =
                                    fw != null && fw.isWater;
                            } catch (Exception ignored) {}
                            if (!mappedFeature
                                && placeSeaFillColumn(
                                    level, ch, bx, bz,
                                    lx, lz, col, waterBottomY, mb)) {
                                seaFilled++;
                                continue;
                            }
                        }
                    } catch (Exception e) {
                        continue;
                    }

                    // ── CHECK CURRENT-YEAR WATER ──────
                    // Never interpret an absent source tile as "no water".
                    // Trigger a non-blocking prefetch and leave this column
                    // unchanged until a later refresh can make a real decision.
                    boolean ohmCached = rle.getOhmWaterIndex().isTileCached(
                            rle.getOhmWaterIndex().getTileKeyPublic(lat, lon));
                    boolean osmCached = rle.getOsmWaterIndex().isTileCached(
                            rle.getOsmWaterIndex().getTileKeyPublic(lat, lon));
                    if (!ohmCached && !osmCached) {
                        // A missing source tile is PENDING, never proof of
                        // dry land. AsyncWaterManager retries it and requeues
                        // this chunk once a real OSM/OHM result is available.
                        getAsyncWaterManager().request(lat, lon, ch.getPos());
                        pendingWater = true;
                        continue;
                    }

                    WaterBodyInfo currentWater;
                    try {
                        currentWater = rle.analyze(bx, bz, lat, lon, baseElev);
                    } catch (Exception e) {
                        // Query failed — be cautious, do not alter terrain.
                        continue;
                    }

                    // Water exists in the target year: carve any previous
                    // elevation terrain and build its current mapped bed/water
                    // column. This also refreshes a body that already existed.
                    if (currentWater != null && currentWater.isWater) {
                        if (placeHistoricalMappedWater(level, ch, bx, bz, lx, lz,
                                currentWater, baseElev, mb)) placedColumns++;
                        continue;
                    }

                    // No current mapped water and no old water to remove.
                    if (!hasWater) continue;

                    // ── DECIDE REPLACEMENT BLOCK ──────
                    // For built-up areas at modern
                    // years → TUFF (road/urban surface)
                    // For everything else → GRASS
                    BlockState replacementTop;
                    BlockState replacementFill;

                    boolean isBuiltUp = false;
                    try {
                        var wc = esa.getClass(lat, lon);
                        if (wc == EsaWorldCoverIndex
                                .WorldCoverClass
                                .BUILT_UP) {
                            int h =
                                TerraDensityFunctions
                                .blockHash(bx, bz);
                            int devOffset =
                                (h % 401) - 200;
                            int effectiveYear =
                                currentYear - devOffset;
                            if (effectiveYear >=
                                    BUILTUP_TUFF_START) {
                                isBuiltUp = true;
                            }
                        }
                    } catch (Exception ignored) {}

                    if (isBuiltUp) {
                        // Modern built-up area —
                        // top surface is TUFF,
                        // fill below with STONE
                        replacementTop  = TUFF;
                        replacementFill = STONE;
                    } else {
                        // Natural area — top is GRASS,
                        // fill below with DIRT
                        replacementTop  = GRASS;
                        replacementFill = DIRT;
                    }

                    // ── CONVERT WATER COLUMN ──────────
                    // Bottom water block and everything
                    // below it that is aquatic veg →
                    // fill block.
                    // Top water block → top surface.
                    // Everything between → fill block.
                    // Any aquatic veg on the floor or
                    // just above → fill block.

                    for (int y = waterBottomY;
                            y <= waterTopY; y++) {
                        pos.set(bx, y, bz);
                        BlockState bs =
                            level.getBlockState(pos);

                        boolean isAquatic =
                            bs.is(Blocks.WATER)
                            || bs.is(Blocks.SEAGRASS)
                            || bs.is(
                                Blocks.TALL_SEAGRASS)
                            || bs.is(Blocks.KELP)
                            || bs.is(
                                Blocks.KELP_PLANT);

                        if (!isAquatic) continue;

                        if (y == waterTopY) {
                            // Top of the water column
                            // becomes the surface block
                            setHistoricalBlock(level,
                                pos,
                                replacementTop, 3);
                        } else {
                            // Everything below becomes
                            // fill material
                            setHistoricalBlock(level,
                                pos,
                                replacementFill, 3);
                        }
                    }

                    // Also clean one block above the
                    // top in case of kelp/seagrass
                    // that extended above waterTopY
                    for (int y = waterTopY + 1;
                            y <= waterTopY + 3; y++) {
                        pos.set(bx, y, bz);
                        BlockState bs =
                            level.getBlockState(pos);
                        if (bs.is(Blocks.WATER)
                                || bs.is(
                                    Blocks.SEAGRASS)
                                || bs.is(
                                    Blocks.TALL_SEAGRASS)
                                || bs.is(Blocks.KELP)
                                || bs.is(
                                    Blocks.KELP_PLANT))
                            setHistoricalBlock(level,
                                pos,
                                AIR, 3);
                        else break;
                    }

                    // Also clean one block below the
                    // bottom in case seagrass rooted
                    // into the floor block
                    if (waterBottomY - 1 >= mb) {
                        pos.set(bx,
                            waterBottomY - 1, bz);
                        BlockState bs =
                            level.getBlockState(pos);
                        if (bs.is(Blocks.SEAGRASS)
                                || bs.is(
                                    Blocks.TALL_SEAGRASS)
                                || bs.is(Blocks.KELP)
                                || bs.is(
                                    Blocks.KELP_PLANT))
                            setHistoricalBlock(level,
                                pos,
                                replacementFill, 3);
                    }

                    drainedColumns++;
                }
            }

            if (placedColumns + drainedColumns
                    + seaRepaired + seaFilled > 0) {
                // Force heightmap recalculation so
                // the vegetation pass sees the correct
                // surface Y after water conversion.
                // Without this, ch.getHeight() still
                // returns the old water surface Y and
                // placeBuiltUpProgression skips the
                // column entirely.
                try {
                    ch.setUnsaved(true);
                    // Rebuild heightmaps with a real top-down scan.
                    //
                    // The old code called heightmap.update(lx, 0, lz, STONE)
                    // per column. Vanilla Heightmap.update early-exits when
                    // y <= firstAvailable - 2, and terrain here sits hundreds
                    // of blocks above y=0, so every call returned false and
                    // the heightmap was NEVER rebuilt (audit FINDING 2).
                    // Consequence: after a time-jump water drain,
                    // ch.getHeight() kept returning the old water surface Y
                    // and placeBuiltUpProgression skipped the column.
                    //
                    // primeHeightmaps scans each column from the top section
                    // downward and sets the true first-opaque Y — exactly
                    // the rebuild the comment above always promised.
                    Heightmap.primeHeightmaps(ch,
                        java.util.EnumSet.of(
                            Heightmap.Types.WORLD_SURFACE,
                            Heightmap.Types.MOTION_BLOCKING,
                            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                            Heightmap.Types.OCEAN_FLOOR));
                } catch (Exception e) {
                    LOGGER.debug(
                        "Heightmap rebuild [{},{}]: {}",
                        ch.getPos().x, ch.getPos().z,
                        e.getMessage());
                }

                if (seaRepaired > 0)
                    LOGGER.info(
                        "SEA REPAIR [{},{}]: {} columns carved "
                        + "into real sea (fake-land coast healed)",
                        ch.getPos().x, ch.getPos().z,
                        seaRepaired);
                if (seaFilled > 0)
                    LOGGER.info(
                        "SEA REPAIR FILL [{},{}]: {} columns "
                        + "filled into real land (fake-sea "
                        + "coast healed)",
                        ch.getPos().x, ch.getPos().z,
                        seaFilled);
                LOGGER.debug(
                    "syncWater [{},{}]: placed={} drained={} "
                    + "seaRepaired={} "
                    + "(builtUp={}) year={}",
                    ch.getPos().x, ch.getPos().z,
                    placedColumns, drainedColumns,
                    seaRepaired,
                    isBuiltUpChunk(ch, esa, d),
                    currentYear);
            }
            return !pendingWater;

        } catch (Exception e) {
            LOGGER.debug(
                "syncHistoricalWater [{},{}]: {}",
                ch.getPos().x, ch.getPos().z,
                e.getMessage());
            return false;
        }
    }

    /**
     * SEA REPAIR: converts one fake-land column (born before the
     * coastline area arrived) into real sea. Safety rails: the
     * column must currently end in natural ground at about sea
     * level — anything built, planted with trees, or high is
     * left alone — and structure blocks are never removed.
     * Floor and water levels come from the classify() verdict
     * itself, so repair matches fresh generation.
     */
    private boolean placeSeaRepairColumn(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch, int bx, int bz, int lx, int lz,
            TerraDensityFunctions.TerrainColumn col, int mb) {
        try {
            int topBlockY = ch.getHeight(
                Heightmap.Types.WORLD_SURFACE, lx, lz) - 1;
            if (topBlockY <= mb + 4 || topBlockY > SL + 2)
                return false;
            BlockPos.MutableBlockPos pos =
                new BlockPos.MutableBlockPos();
            pos.set(bx, topBlockY, bz);
            BlockState top = level.getBlockState(pos);
            if (!(top.is(Blocks.GRASS_BLOCK)
                    || top.is(Blocks.DIRT)
                    || top.is(Blocks.COARSE_DIRT)
                    || top.is(Blocks.SAND)
                    || top.is(Blocks.RED_SAND)
                    || top.is(Blocks.GRAVEL)
                    || top.is(Blocks.CLAY)
                    || top.is(Blocks.MUD)
                    || top.is(Blocks.STONE)))
                return false;
            int floorY = Math.max(mb + 4,
                Math.min(SL - 2, col.surfaceY));
            // Bed: one gravel block at the floor (underwater
            // ground painting refines it later if at all).
            pos.set(bx, floorY, bz);
            if (!isStructBlock(level.getBlockState(pos)))
                setHistoricalBlock(level, pos, GRAVEL, 3);
            // Carve the fake land above the floor.
            for (int y = floorY + 1; y <= topBlockY; y++) {
                pos.set(bx, y, bz);
                BlockState bs = level.getBlockState(pos);
                if (!bs.isAir() && !isStructBlock(bs))
                    setHistoricalBlock(level, pos, AIR, 3);
            }
            // Fill real sea water up to sea level.
            for (int y = floorY + 1; y <= SL - 1; y++) {
                pos.set(bx, y, bz);
                if (!isStructBlock(level.getBlockState(pos)))
                    setHistoricalBlock(level, pos, WATER, 3);
            }
            return true;
        } catch (Exception e) {
            LOGGER.debug("Sea repair [{},{}]: {}",
                bx, bz, e.getMessage());
            return false;
        }
    }

    /**
     * SEA REPAIR FILL: converts one fake-sea column (painted as
     * sea by a backup map before the coastline map arrived)
     * back into real land, at the height classify() asks for.
     * Mirror of placeSeaRepairColumn with the same safety
     * rails: the column must be plain sea water over a natural
     * sea floor, with nothing built in or above the water —
     * anything else is left alone. Only shore-height land is
     * filled (surfaceY near sea level); a high verdict is
     * never turned into a pillar.
     */
    private boolean placeSeaFillColumn(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch, int bx, int bz, int lx, int lz,
            TerraDensityFunctions.TerrainColumn col,
            int waterBottomY, int mb) {
        try {
            int targetY = col.surfaceY;
            int maxFillY = col.mappedLand ? SL + 24 : SL + 4;
            if (targetY > maxFillY || targetY < mb + 5)
                return false;
            int floorY = waterBottomY - 1;
            if (floorY <= mb + 3) return false;
            if (targetY < floorY) targetY = floorY;
            BlockPos.MutableBlockPos pos =
                new BlockPos.MutableBlockPos();
            // Sea floor must be natural bed material.
            pos.set(bx, floorY, bz);
            BlockState floor = level.getBlockState(pos);
            if (!(floor.is(Blocks.GRAVEL)
                    || floor.is(Blocks.DIRT)
                    || floor.is(Blocks.SAND)
                    || floor.is(Blocks.RED_SAND)
                    || floor.is(Blocks.CLAY)
                    || floor.is(Blocks.STONE)
                    || floor.is(Blocks.MUD)
                    || floor.is(Blocks.BRAIN_CORAL_BLOCK)
                    || floor.is(Blocks.TUBE_CORAL_BLOCK)
                    || floor.is(Blocks.FIRE_CORAL_BLOCK)
                    || floor.is(Blocks.HORN_CORAL_BLOCK)
                    || floor.is(Blocks.BUBBLE_CORAL_BLOCK)))
                return false;
            // The whole water shaft (and just above the
            // surface) must be water or natural water plants —
            // any other block means something built: skip.
            for (int y = floorY + 1; y <= SL + 2; y++) {
                pos.set(bx, y, bz);
                BlockState bs = level.getBlockState(pos);
                if (bs.isAir()
                    || bs.is(Blocks.WATER)
                    || bs.is(Blocks.SEAGRASS)
                    || bs.is(Blocks.TALL_SEAGRASS)
                    || bs.is(Blocks.KELP)
                    || bs.is(Blocks.KELP_PLANT)
                    || bs.is(Blocks.BRAIN_CORAL)
                    || bs.is(Blocks.TUBE_CORAL)
                    || bs.is(Blocks.FIRE_CORAL)
                    || bs.is(Blocks.HORN_CORAL)
                    || bs.is(Blocks.BUBBLE_CORAL))
                    continue;
                return false;
            }
            // Build the land column up to the classify height.
            for (int y = floorY + 1; y < targetY; y++) {
                pos.set(bx, y, bz);
                setHistoricalBlock(level, pos, DIRT, 3);
            }
            pos.set(bx, targetY, bz);
            setHistoricalBlock(level, pos,
                targetY <= SL + 1 ? SAND : GRASS, 3);
            // Clear the sea above the new land (mirrors the
            // anti-flood rule fresh land painting applies).
            for (int y = targetY + 1; y <= SL + 1; y++) {
                pos.set(bx, y, bz);
                BlockState bs = level.getBlockState(pos);
                if (!bs.isAir() && !isStructBlock(bs))
                    setHistoricalBlock(level, pos, AIR, 3);
            }
            return true;
        } catch (Exception e) {
            LOGGER.debug("Sea repair fill [{},{}]: {}",
                bx, bz, e.getMessage());
            return false;
        }
    }

    /**
     * Applies a source-confirmed OHM/OSM water body to an existing chunk after
     * a time jump. Terrain is removed only within the feature's water column;
     * recognised structure blocks are retained (for example bridge decks).
     */
    private boolean placeHistoricalMappedWater(
            net.minecraft.server.level.ServerLevel level, LevelChunk chunk,
            int blockX, int blockZ, int localX, int localZ,
            WaterBodyInfo water, double elevation, int minBuildY) {
        try {
            int surfaceY = water.waterSurfaceY > 0 ? water.waterSurfaceY
                    : TerraDensityFunctions.elevMetersToSurfaceY(elevation, true);
            surfaceY = Math.max(minBuildY + 2, Math.min(XY - 1, surfaceY));
            int floorY = Math.max(minBuildY + 1,
                    surfaceY - Math.max(2, water.profileDepthBlocks()));
            int topY = Math.min(XY, Math.max(surfaceY,
                    chunk.getHeight(Heightmap.Types.WORLD_SURFACE, localX, localZ)));
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            // Remove the old elevation column, plants, and stale water above
            // the new floor. Structures are deliberately left in place.
            for (int y = floorY + 1; y <= topY; y++) {
                pos.set(blockX, y, blockZ);
                BlockState state = level.getBlockState(pos);
                if (!isStructBlock(state) && !state.isAir())
                    setHistoricalBlock(level, pos, AIR, 3);
            }

            int hash = TerraDensityFunctions.blockHash(blockX, blockZ);
            BlockState bed = water.isRiver()
                    ? (hash % 3 == 0 ? SAND : GRAVEL)
                    : (water.edgeFactor < 0.3 ? CLAY : GRAVEL);
            for (int y = Math.max(minBuildY + 1, floorY - 3); y <= floorY; y++) {
                pos.set(blockX, y, blockZ);
                if (!isStructBlock(level.getBlockState(pos)))
                    setHistoricalBlock(level, pos, bed, 3);
            }
            for (int y = floorY + 1; y <= surfaceY; y++) {
                pos.set(blockX, y, blockZ);
                if (!isStructBlock(level.getBlockState(pos)))
                    setHistoricalBlock(level, pos, WATER, 3);
            }
            return true;
        } catch (Exception e) {
            LOGGER.debug("Historical water placement [{},{}]: {}",
                    blockX, blockZ, e.getMessage());
            return false;
        }
    }

    // Small helper for the debug log only
    private boolean isBuiltUpChunk(
            LevelChunk ch,
            EsaWorldCoverIndex esa,
            TerraDensityFunctions d) {
        try {
            double[] gc = d.toGeo(
                ch.getPos().getMinBlockX() + 8,
                ch.getPos().getMinBlockZ() + 8);
            if (gc == null) return false;
            return esa.getClass(gc[1], gc[0])
                == EsaWorldCoverIndex
                    .WorldCoverClass.BUILT_UP;
        } catch (Exception e) {
            return false;
        }
    }

    // ── PASS 1: VEGETATION ONLY ───────────────────────────────
    private boolean refreshChunkForYear(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch) {
        return refreshChunkForYear(level, ch, null);
    }

    // Vegetation pass — no road placement.
    // Clears trees at structure footprints.
    // Places built-up progression INCLUDING inside
    // structure footprints so TUFF appears under roads.
    //
    // NEW: Runs syncHistoricalWater() first to drain
    // stale water blocks from previous year before
    // any vegetation or surface changes.
    private boolean refreshChunkForYear(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch,
            List<OsmStructureIndex.OsmStructure>
                structs) {
        if (ch == null) return false;
        try {
            // ── PASS 0: HISTORICAL WATER SYNC ─────────
            // Must run before vegetation so drained
            // areas get proper surface restoration
            // before trees/grass are placed on them.
            if (worldConfig.waterBodies && !syncHistoricalWater(level, ch)) {
                return false;
            }

            var esa = getWorldCover();
            if (!esa.isEnabled()) return true;
            var d = getDf();
            if (d == null || !d.isProjectionLoaded())
                return false;
            int cmx = ch.getPos().getMinBlockX();
            int cmz = ch.getPos().getMinBlockZ();
            int currentYear =
                TerraTimeManager.getCurrentYear();
            List<OhmStructureIndex.OhmStructure>
                upcoming = upcomingCache.getOrDefault(
                    ck(ch.getPos().x, ch.getPos().z),
                    List.of());
            BlockPos.MutableBlockPos pos =
                new BlockPos.MutableBlockPos();

            List<OsmStructureIndex.OsmStructure>
                allStructs = structs != null
                    ? structs : List.of();

            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    int bx = cmx + lx, bz = cmz + lz;
                    int sy = ch.getHeight(
                        Heightmap.Types.WORLD_SURFACE,
                        lx, lz);
                    if (sy <= SL || sy >= XY - 10)
                        continue;
                    double[] geo = d.toGeo(bx, bz);
                    if (geo == null) continue;
                    double lon = geo[0], lat = geo[1];
                    if (Double.isNaN(lat)
                            || Double.isNaN(lon))
                        continue;

                    int groundY = findGroundY(
                        level, bx, sy, bz);
                    if (groundY < 0) groundY = sy;

                    // Check if inside any structure
                    boolean inStructure =
                        isInsideAnyStructure(
                            lat, lon, allStructs);

                    // Get world cover class
                    var wc = esa.getClass(lat, lon);

                    // Handle built-up areas FIRST —
                    // even inside structure footprints
                    // so TUFF is placed under roads
                    if (wc == EsaWorldCoverIndex
                            .WorldCoverClass
                            .BUILT_UP) {
                        BlockState surf =
                            level.getBlockState(
                                new BlockPos(
                                    bx, groundY, bz));
                        if (isNaturalSurfaceBlock(
                                surf)) {
                            int h =
                                TerraDensityFunctions
                                .blockHash(bx, bz);
                            int devOffset =
                                (h % 401) - 200;
                            int effectiveYear =
                                currentYear
                                - devOffset;
                            if (effectiveYear >=
                                BUILTUP_SPARSE_TREES_END)
                                removeTreesAboveSurface(
                                    level, bx,
                                    groundY, bz);
                            pos.set(bx, groundY, bz);
                            placeBuiltUpProgression(
                                level, ch, pos,
                                bx, bz, groundY,
                                lat, lon, currentYear,
                                upcoming, List.of());
                        }
                        if (inStructure) {
                            clearTreesInFootprint(
                                level, bx,
                                groundY, bz);
                        }
                        continue;
                    }

                    // For non-built-up areas inside
                    // structure footprints: just
                    // clear trees, skip vegetation
                    if (inStructure) {
                        clearTreesInFootprint(
                            level, bx, groundY, bz);
                        continue;
                    }

                    // Skip non-vegetated areas
                    if (wc == EsaWorldCoverIndex
                            .WorldCoverClass.UNKNOWN
                        || wc == EsaWorldCoverIndex
                            .WorldCoverClass.WATER
                        || wc == EsaWorldCoverIndex
                            .WorldCoverClass.SNOW_ICE
                        || wc == EsaWorldCoverIndex
                            .WorldCoverClass.BARE)
                        continue;

                    BlockState surf =
                        level.getBlockState(
                            new BlockPos(
                                bx, groundY, bz));

                    if (!isNaturalSurfaceBlock(surf))
                        continue;

                    pos.set(bx, groundY + 1, bz);
                    BlockState above =
                        level.getBlockState(pos);
                    if (isYearSensitiveVegetation(
                            above))
                        setHistoricalBlock(level, pos, AIR, 3);

                    if (!level.getBlockState(pos)
                            .isAir())
                        continue;
                    if (!isPlantable(surf)) continue;

                    double temp =
                        estimateTempFromLat(lat);

                    if (wc == EsaWorldCoverIndex
                            .WorldCoverClass
                            .TREE_COVER
                        || wc == EsaWorldCoverIndex
                            .WorldCoverClass
                            .SHRUBLAND) {
                        double fd =
                            HistoricalStructureManager
                            .getForestDensity(
                                lat, lon, upcoming,
                                List.of(),
                                currentYear);
                        if (fd <= 0.0) continue;
                        if (fd < 1.0) {
                            int bh =
                                TerraDensityFunctions
                                .blockHash(bx, bz);
                            if ((bh % 100)
                                    >= (int)(fd * 100))
                                continue;
                        }
                    }

                    switch (wc) {
                        case TREE_COVER ->
                            placeTree(level,
                                bx, groundY, bz,
                                lat, lon, temp, surf);
                        case SHRUBLAND ->
                            placeShrub(level, pos,
                                bx, groundY, bz,
                                temp);
                        case GRASSLAND ->
                            placeGrassVeg(level, pos,
                                bx, groundY, bz,
                                temp);
                        case CROPLAND -> {
                            if (currentYear < -5000)
                                placeGrassVeg(level,
                                    pos, bx, groundY,
                                    bz, temp);
                            else
                                placeCrop(level, bx,
                                    groundY, bz);
                        }
                        case WETLAND ->
                            placeWetlandVeg(level,
                                pos, bx, groundY,
                                bz, temp);
                        case MANGROVES ->
                            placeMangrove(level,
                                bx, groundY, bz);
                        case MOSS_LICHEN -> {
                            int h =
                                TerraDensityFunctions
                                .blockHash(bx, bz);
                            if (h % 8 == 0) {
                                pos.set(bx,
                                    groundY + 1, bz);
                                if (level
                                    .getBlockState(pos)
                                    .isAir())
                                    setHistoricalBlock(level, pos,
                                        Blocks
                                        .MOSS_CARPET
                                        .defaultBlockState(),
                                        3);
                            }
                        }
                        default -> {}
                    }
                }
            }
            return true;
        } catch (Exception e) {
            LOGGER.debug(
                "refreshChunk [{},{}]: {}",
                ch.getPos().x, ch.getPos().z,
                e.getMessage());
            return false;
        }
    }

    // ── FIND REAL GROUND Y ────────────────────────────────────
private static int findGroundY(
        net.minecraft.server.level.ServerLevel level,
        int bx, int sy, int bz) {
    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    for (int y = sy; y >= sy - 60 && y >= MY; y--) {
        pos.set(bx, y, bz);
        BlockState s = level.getBlockState(pos);
        
        // If we hit water, this is NOT a valid ground for a structure
        if (s.is(Blocks.WATER)) return -1; 
        
        if (s.isAir()) continue;
        if (isTreeBlock(s)) continue;
        if (isNaturalSurfaceBlock(s)) return y;
        return sy;
    }
    return sy;
}

        // ── CLEAR GENERATED STRUCTURES ────────────────────────────
    // Removes all Terra-generated structure blocks from
    // a loaded chunk. Called before re-generating structures
    // so loaded chunks behave like unloaded chunks.
    // Only clears blocks that are structure materials —
    // terrain, water, vegetation left intact.
    private static void clearGeneratedStructures(
            net.minecraft.server.level.ServerLevel level,
            LevelChunk ch){
        int cmx=ch.getPos().getMinBlockX();
        int cmz=ch.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos=
            new BlockPos.MutableBlockPos();
        for(int lx=0;lx<16;lx++){
            for(int lz=0;lz<16;lz++){
                int bx=cmx+lx,bz=cmz+lz;
                int sy;
                try{
                    sy=ch.getHeight(
                        Heightmap.Types.WORLD_SURFACE,
                        lx,lz);
                }catch(Exception e){continue;}
                if(sy<=SL||sy>=XY-5)continue;

                // Find true ground — lowest non-structure
                // non-air block at or below surface
                int groundY=sy;
                for(int y=sy;y>=sy-30&&y>=MY;y--){
                    pos.set(bx,y,bz);
                    BlockState s=level.getBlockState(pos);
                    if(s.isAir())continue;
                    if(isGeneratedStructureBlock(s))
                        continue;
                    if(isNaturalSurfaceBlock(s)){
                        groundY=y;break;}
                    groundY=y;break;
                }

                // Clear everything above ground that
                // is a generated structure block
                for(int y=groundY;
                        y<=Math.min(sy+60,XY-1);y++){
                    pos.set(bx,y,bz);
                    BlockState s=level.getBlockState(pos);
                    if(s.isAir())continue;
                    if(isGeneratedStructureBlock(s)){
                        // Replace with air above ground
                        // Restore natural surface at
                        // ground level
                        if(y==groundY){
                            setHistoricalBlock(level, pos,GRASS,3);
                        }else{
                            setHistoricalBlock(level, pos,AIR,3);
                        }
                    }
                }
            }
        }
    }

    // ── GENERATED STRUCTURE BLOCK CHECK ───────────────────────
    // Returns true if a block was placed by
    // OsmStructureGenerator — roads, buildings, rails, etc.
    // Does NOT match natural terrain or vegetation blocks.
    private static boolean isGeneratedStructureBlock(
            BlockState s){
        if(s==null||s.isAir())return false;
        // Building materials
        if(s.is(Blocks.WHITE_CONCRETE))return true;
        if(s.is(Blocks.LIGHT_GRAY_CONCRETE))return true;
        if(s.is(Blocks.GRAY_CONCRETE))return true;
        if(s.is(Blocks.BLACK_CONCRETE))return true;
        if(s.is(Blocks.BROWN_CONCRETE))return true;
        if(s.is(Blocks.CYAN_CONCRETE))return true;
        if(s.is(Blocks.YELLOW_CONCRETE))return true;
        if(s.is(Blocks.RED_CONCRETE))return true;
        if(s.is(Blocks.ORANGE_CONCRETE))return true;
        if(s.is(Blocks.LIME_CONCRETE))return true;
        // Windows / glass
        if(s.is(Blocks.GLASS_PANE))return true;
        if(s.is(Blocks.LIGHT_BLUE_STAINED_GLASS))
            return true;
        // Doors
        if(s.is(Blocks.OAK_DOOR))return true;
        if(s.is(Blocks.IRON_DOOR))return true;
        if(s.is(Blocks.SPRUCE_DOOR))return true;
        // Decorative building
        if(s.is(Blocks.QUARTZ_BLOCK))return true;
        if(s.is(Blocks.SMOOTH_QUARTZ))return true;
        if(s.is(Blocks.QUARTZ_PILLAR))return true;
        if(s.is(Blocks.BRICKS))return true;
        if(s.is(Blocks.POLISHED_ANDESITE))return true;
        if(s.is(Blocks.POLISHED_DIORITE))return true;
        if(s.is(Blocks.SMOOTH_STONE))return true;
        // Rails
        if(s.is(Blocks.RAIL))return true;
        // Fences / walls / barriers
        if(s.is(Blocks.IRON_BARS))return true;
        if(s.is(Blocks.STONE_BRICK_WALL))return true;
        if(s.is(Blocks.COBBLESTONE_WALL))return true;
        if(s.is(Blocks.OAK_FENCE))return true;
        // Lights
        if(s.is(Blocks.LANTERN))return true;
        if(s.is(Blocks.SEA_LANTERN))return true;
        if(s.is(Blocks.GLOWSTONE))return true;
        // Roof / floor
        if(s.is(Blocks.OAK_PLANKS))return true;
        if(s.is(Blocks.SPRUCE_PLANKS))return true;
        if(s.is(Blocks.BIRCH_PLANKS))return true;
        if(s.is(Blocks.DARK_OAK_PLANKS))return true;
        if(s.is(Blocks.OAK_LOG))return true;
        if(s.is(Blocks.STRIPPED_OAK_LOG))return true;
        if(s.is(Blocks.STONE_BRICKS))return true;
        if(s.is(Blocks.COBBLESTONE))return true;
        // Road surfaces — these ARE structure blocks
        // when placed by OsmStructureGenerator
        // (gray/black concrete already covered above)
        if(s.is(Blocks.SMOOTH_STONE_SLAB))return true;
        if(s.is(Blocks.STONE_SLAB))return true;
        // Stairs used in buildings & subways
        if(s.is(Blocks.OAK_STAIRS))return true;
        if(s.is(Blocks.COBBLESTONE_STAIRS))return true;
        if(s.is(Blocks.STONE_BRICK_STAIRS))return true;
        if(s.getBlock() instanceof net.minecraft.world.level.block.StairBlock)return true;
        if(s.is(Blocks.RAIL))return true;
        return false;
    }

    /**
     * Deduplicates structures in a single chunk placement list by {@code (type, osmId)} (or
     * rounded bounding-box key for {@code osmId == 0} VIDA/Microsoft footprints), preserving
     * encounter order so overlapping tile fetches never re-place or log duplicate inputs.
     */
    public static List<OsmStructureIndex.OsmStructure> deduplicateStructures(
            List<OsmStructureIndex.OsmStructure> structures) {
        if (structures == null || structures.size() <= 1) return structures;
        Set<String> seen = new HashSet<>(structures.size() * 2);
        List<OsmStructureIndex.OsmStructure> out = new ArrayList<>(structures.size());
        for (OsmStructureIndex.OsmStructure s : structures) {
            if (s == null) continue;
            String key;
            if (s.osmId != 0L) {
                key = s.type.ordinal() + ":osm:" + s.osmId;
            } else {
                key = s.type.ordinal() + ":geo:"
                    + Math.round(s.minLat * 1_000_000d) + ":"
                    + Math.round(s.minLon * 1_000_000d) + ":"
                    + Math.round(s.maxLat * 1_000_000d) + ":"
                    + Math.round(s.maxLon * 1_000_000d);
            }
            if (seen.add(key)) {
                out.add(s);
            }
        }
        return out;
    }

    /** Log only real repeated successful placements in the same target chunk
     * and time-jump generation. This catches duplicate-building regressions
     * without treating a building spilling into a neighbour as a duplicate. */
    public static void placementDuplicateTest(ChunkPos chunk,
            List<OsmStructureIndex.OsmStructure> structures) {
        if (structures == null || structures.isEmpty()) return;
        if (successfulPlacementSignatures.size() > PLACEMENT_TEST_MAX)
            successfulPlacementSignatures.clear();
        long generation = PersistentChunkRefreshIndex.getGeneration();
        int year = TerraTimeManager.getCurrentYear();
        Set<String> batch = new HashSet<>();
        int repeated = 0;
        int dupInputs = 0;
        for (OsmStructureIndex.OsmStructure s : structures) {
            String feature;
            if (s.osmId != 0L) feature = "osm:" + s.osmId;
            else feature = "geo:" + Math.round(s.minLat * 1_000_000d) + ":"
                    + Math.round(s.minLon * 1_000_000d) + ":"
                    + Math.round(s.maxLat * 1_000_000d) + ":"
                    + Math.round(s.maxLon * 1_000_000d);
            String key = generation + ":" + year + ":" + chunk.x + ":" + chunk.z
                    + ":" + s.type + ":" + feature;
            if (!batch.add(key)) {
                dupInputs++;
                LOGGER.debug("PLACEMENT_TEST duplicate input chunk=[{},{}] feature={} type={}",
                        chunk.x, chunk.z, feature, s.type);
                continue;
            }
            Long first = successfulPlacementSignatures.putIfAbsent(key,
                    System.currentTimeMillis());
            if (first != null) {
                repeated++;
                // RUN-3 FINDING: the historical-refresh drain and the async
                // placement queue both legitimately re-place the same chunk
                // within one generation (the second pass overwrites cleanly;
                // world state is correct). Per-feature WARN spam (thousands
                // of lines) buried real errors, so repeats are now counted
                // and summarised at DEBUG; a genuine regression still shows
                // as a nonzero repeat count in the summary line below.
                LOGGER.debug("PLACEMENT_TEST repeat chunk=[{},{}] feature={} type={} firstAgeMs={}",
                        chunk.x, chunk.z, feature, s.type,
                        Math.max(0L, System.currentTimeMillis() - first));
            }
        }
        if (repeated > 0)
            LOGGER.info("PLACEMENT_TEST chunk=[{},{}] year={} gen={}: {} repeats of {} features (dual-path re-place; expected during refresh)",
                    chunk.x, chunk.z, year, generation, repeated, structures.size());
        if (repeated == 0)
            LOGGER.debug("PLACEMENT_TEST success chunk=[{},{}] features={} year={} generation={}",
                    chunk.x, chunk.z, batch.size(), year, generation);
    }

    /** Read-only post-refresh check. It reports vegetation/tree-like blocks
     * still inside target-year building/bridge footprints; it never deletes or
     * claims those blocks. Wood alone is only a suspect because it may be an
     * intentional building material. */
    private void possibleStaleBlockAudit(net.minecraft.server.level.ServerLevel level,
            LevelChunk chunk, List<OsmStructureIndex.OsmStructure> structures,
            TerraDensityFunctions density) {
        if (structures == null || structures.isEmpty()) return;
        int leaves = 0, vines = 0, logs = 0, columns = 0;
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int lx = 0; lx < 16; lx++) for (int lz = 0; lz < 16; lz++) {
            int bx = minX + lx, bz = minZ + lz;
            double[] geo = density.toGeo(bx, bz);
            if (geo == null || Double.isNaN(geo[0]) || Double.isNaN(geo[1])) continue;
            boolean targetFootprint = false;
            for (OsmStructureIndex.OsmStructure structure : structures) {
                if (structure.type != OsmStructureIndex.StructureType.BUILDING
                        && structure.type != OsmStructureIndex.StructureType.BUILDING_PART
                        && structure.type != OsmStructureIndex.StructureType.BRIDGE) continue;
                if (structure.nodes != null && structure.nodes.length >= 3
                        && structure.containsPoint(geo[1], geo[0])) {
                    targetFootprint = true;
                    break;
                }
            }
            if (!targetFootprint) continue;
            int surface = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
            int localLeaves = 0, localVines = 0, localLogs = 0;
            // Bounded vertical inspection: no full world scan on a server tick.
            for (int y = Math.max(level.getMinBuildHeight(), surface - 48);
                    y <= Math.min(XY - 1, surface + 24); y++) {
                pos.set(bx, y, bz);
                BlockState state = level.getBlockState(pos);
                if (state.is(Blocks.OAK_LEAVES) || state.is(Blocks.SPRUCE_LEAVES)
                        || state.is(Blocks.BIRCH_LEAVES) || state.is(Blocks.JUNGLE_LEAVES)
                        || state.is(Blocks.ACACIA_LEAVES) || state.is(Blocks.DARK_OAK_LEAVES)
                        || state.is(Blocks.MANGROVE_LEAVES) || state.is(Blocks.CHERRY_LEAVES)) localLeaves++;
                else if (state.is(Blocks.VINE)) localVines++;
                else if (state.is(Blocks.OAK_LOG) || state.is(Blocks.SPRUCE_LOG)
                        || state.is(Blocks.BIRCH_LOG) || state.is(Blocks.JUNGLE_LOG)
                        || state.is(Blocks.ACACIA_LOG) || state.is(Blocks.DARK_OAK_LOG)
                        || state.is(Blocks.MANGROVE_LOG) || state.is(Blocks.CHERRY_LOG)) localLogs++;
            }
            if (localLeaves + localVines + localLogs > 0) {
                columns++;
                leaves += localLeaves;
                vines += localVines;
                logs += localLogs;
            }
        }
        if (leaves > 0 || vines > 0 || logs > 0)
            LOGGER.warn("POSSIBLE_STALE_BLOCK_AUDIT chunk=[{},{}] year={} footprintColumns={} leaves={} vines={} treeLikeLogs={} (read-only; logs may be intentional building wood)",
                    chunk.getPos().x, chunk.getPos().z, TerraTimeManager.getCurrentYear(),
                    columns, leaves, vines, logs);
    }

// ── UPDATED Pass 2: ALL STRUCTURES (ROADS + BUILDINGS) ──
    /** Blocks this chunk held when pass 1 started, i.e. what its clear removed. */
    private int clearedThisTransaction(ChunkPos pos) {
        int[] g = rebuildGuard.get(ck(pos.x, pos.z));
        return g == null ? 0 : g[1];
    }

    /** How often this chunk has already been sent back to the start. */
    private int refusalCount(ChunkPos pos) {
        int[] g = rebuildGuard.get(ck(pos.x, pos.z));
        return g == null || g.length < 4 ? 0 : g[3];
    }

    private void noteRefusal(ChunkPos pos) {
        int[] g = rebuildGuard.get(ck(pos.x, pos.z));
        if (g != null && g.length >= 4) g[3]++;
    }

private boolean refreshStructuresForChunk(
        net.minecraft.server.level.ServerLevel level,
        LevelChunk ch) {
    if (ch == null) return false;
    if (!PersistentChunkRefreshIndex.needsRefresh(
            level, ch.getPos().x, ch.getPos().z)) {
        // This chunk is no longer marked stale. It may have been re-stamped
        // while this refresh was in flight - and pass 1 has ALREADY cleared it.
        // Returning true here reports success, the engine stamps the chunk as
        // done, and the world keeps an empty lot. That is the measured damage
        // (474 chunks in newworld8). So: if the chunk should own blocks but its
        // list is empty, force it stale again and report failure so the engine
        // retries it properly.
        int pxc = ch.getPos().x, pzc = ch.getPos().z;
        int attributed =
            net.buildtheearth.terraplusplus.generator.osm
                .OsmBlockAttributionIndex.recordedBlocks(level, pxc, pzc);
        int owned = GeneratedBlockOwnershipIndex
            .ownedCount(level, ch.getPos());
        if (attributed > 0 && owned <= 0) {
            LOGGER.warn("REBUILD_EMPTY [{},{}]: {} blocks on record but the "
                + "ownership list is empty - refusing to mark done, retrying",
                pxc, pzc, attributed);
            net.buildtheearth.terraplusplus.generator.historical
                .ChunkStatusMarkers.set(level, pxc, pzc,
                    net.buildtheearth.terraplusplus.generator.historical
                        .ChunkStatusMarkers.Status.REFUSED);
            PersistentChunkRefreshIndex.invalidateChunk(level, pxc, pzc);
            return false;
        }
        return true;
    }
    try {
        var d = getDf();
        if (d == null || !d.isProjectionLoaded())
            return false;
        long k = ck(ch.getPos().x, ch.getPos().z);
        // PEEK, do not remove. If placement below fails the chunk is retried,
        // and consuming the cache here meant the retry had to hit the network
        // again for data we already had.
        List<OsmStructureIndex.OsmStructure> all =
            refreshStructureCache.get(k);
        if (all == null) {
            // NON-BLOCKING: this runs on the server tick thread. A cache miss
            // returns false so the chunk stays queued and is retried once the
            // async fetch lands, instead of blocking the tick for 8 seconds.
            all = fetchStructuresCachedOnly(level, ch);
            if (all == null) return false;
        }
        if (all.isEmpty()) {
            // Pass 1 already cleared prior ownership and may have written
            // water/vegetation. Preserve those writes as this year's ledger.
            //
            // REVERTED 2026-12-30: this branch used to refuse when attribution
            // still listed blocks (REBUILD_EMPTY_RESULT). That was wrong.
            // attribution is a placement HISTORY - it never shrinks when a
            // clear removes a block - so attribution > 0 does not mean
            // "something is standing here that must be rebuilt". Refusing on it
            // made 140 chunks in newworld11 retry four times each for a year
            // that legitimately has nothing to place, then end EMPTY anyway.
            // A missing data source is signalled by the fetch returning null
            // (retry), not by an empty list (a real answer).
            //
            // ADDED 2026-12-30: an empty list is a real answer for a chunk that
            // HELD NOTHING. It is not a real answer for a chunk this very pass
            // just emptied - that is an empty reply where a real one (or null)
            // was due, and accepting it deletes the notebook and leaves the
            // cleared chunk stamped done. newworld16 lost the Secunderabad West
            // station that way. Such a chunk is refused and restarted instead.
            int clearedByPass1 = clearedThisTransaction(ch.getPos());
            int emptyRefusals = refusalCount(ch.getPos());
            int emptyCap = Math.max(0, Integer.getInteger(
                "terra.refresh.maxRefusals", 1));
            if (clearedByPass1 >= 50 && emptyRefusals < emptyCap) {
                noteRefusal(ch.getPos());
                LOGGER.warn("REBUILD_EMPTY_LIST [{},{}]: the structure list came"
                    + " back empty, but pass 1 had already cleared {} owned"
                    + " blocks. Refusing to stamp an empty lot - keeping the"
                    + " chunk stale and retrying.", ch.getPos().x, ch.getPos().z,
                    clearedByPass1);
                net.buildtheearth.terraplusplus.generator.historical
                    .ChunkStatusMarkers.set(level, ch.getPos().x, ch.getPos().z,
                        net.buildtheearth.terraplusplus.generator.historical
                            .ChunkStatusMarkers.Status.REFUSED);
                PersistentChunkRefreshIndex.invalidateChunk(
                    level, ch.getPos().x, ch.getPos().z);
                return false;
            }
            List<GeneratedBlockOwnershipIndex.OwnedBlock> transactionWrites =
                refreshOwnershipCache.remove(k);
            if (!GeneratedBlockOwnershipIndex.commit(level, ch.getPos(), transactionWrites))
                return false;
            ch.setUnsaved(true);
            return true;
        }

        net.buildtheearth.terraplusplus.generator.historical
            .ChunkStatusMarkers.set(level, ch.getPos().x, ch.getPos().z,
                net.buildtheearth.terraplusplus.generator.historical
                    .ChunkStatusMarkers.Status.PLACING);

        // Prior owned content was cleared when pass 1 began the transaction.
        // Pass 2 only appends its exact final writes before committing.
        int cmx = ch.getPos().getMinBlockX();
        int cmz = ch.getPos().getMinBlockZ();
        
        // Filter out structures that shouldn't be underwater
        // We do this by checking the column type before placement
 // Inside refreshStructuresForChunk loop:
for (int lx = 0; lx < 16; lx++) {
    for (int lz = 0; lz < 16; lz++) {
        int bx = cmx + lx, bz = cmz + lz;
        int sy = ch.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
        if (sy <= SL || sy >= XY - 10) continue;

        double[] geo = d.toGeo(bx, bz);
        if (geo == null || Double.isNaN(geo[0]) || Double.isNaN(geo[1]))
            continue;

        // Check the terrain classification
        var col = d.classify(bx, bz);
        boolean isWaterTerrain = 
            col.type == TerraDensityFunctions.TerrainType.OCEAN ||
            col.type == TerraDensityFunctions.TerrainType.SHALLOW_WATER ||
            col.type == TerraDensityFunctions.TerrainType.LAKE ||
            col.type == TerraDensityFunctions.TerrainType.RIVER;

        if (isInsideAnyStructure(geo[1], geo[0], all)) {
            // Find ground, but our updated findGroundY returns -1 if it hits water
            int groundY = findGroundY(level, bx, sy, bz);

            // SKIP if it's water terrain OR findGroundY hit water
            if (isWaterTerrain || groundY == -1) {
                continue; 
            }

            clearTreesInFootprint(level, bx, groundY, bz);
        }
    }
}

        // 4. Generate structures
        // Note: The OsmStructureGenerator needs to be aware of the water check.
        // We pass the TerrainInfo to the generator or rely on the generator's 
        // internal check which we should now ensure mirrors this logic.
        all = deduplicateStructures(all);
        OsmStructureGenerator structureGenerator = getStructureGenerator();
        structureGenerator.beginOwnershipCapture();
        boolean ok;
        List<GeneratedBlockOwnershipIndex.OwnedBlock> owned;
        try {
            ok = structureGenerator.generateStructuresFromList(level, ch, all);
        } finally {
            owned = structureGenerator.endOwnershipCapture();
        }

        if (!ok) return false;

        possibleStaleBlockAudit(level, ch, all, d);
        placementDuplicateTest(ch.getPos(), all);

        // ── DO NOT COMMIT A HALF-BUILT CHUNK (2026-12-30) ─────────
        // The commit below REPLACES the chunk's notebook - and an empty or tiny
        // list deletes it outright. Doing that after pass 1 has already cleared
        // the chunk is what turned a cut-short rebuild into a permanent hole:
        // no notebook means no later clear can find those blocks, and the chunk
        // is stamped done with <5% of what it held. newworld16: Secunderabad West
        // station, 6 chunks, 5068 blocks, 84 un-clearable y=637 leftovers.
        // The standard is checked here, BEFORE the record is overwritten.
        int clearedBeforeCommit = clearedThisTransaction(ch.getPos());
        int producedThisPass = owned == null ? 0 : owned.size();
        if (clearedBeforeCommit >= 50 && producedThisPass * 2 < clearedBeforeCommit) {
            int refusals = refusalCount(ch.getPos());
            int cap = Math.max(0, Integer.getInteger(
                "terra.refresh.maxRefusals", 1));
            if (refusals < cap) {
                noteRefusal(ch.getPos());
                LOGGER.warn("REBUILD_REFUSED_HALF [{},{}]: pass 2 produced {}"
                    + " blocks, pass 1 cleared {} - NOT committing that over the"
                    + " record. Chunk goes back to CLEARING.", ch.getPos().x,
                    ch.getPos().z, producedThisPass, clearedBeforeCommit);
                net.buildtheearth.terraplusplus.generator.historical
                    .ChunkStatusMarkers.set(level, ch.getPos().x, ch.getPos().z,
                        net.buildtheearth.terraplusplus.generator.historical
                            .ChunkStatusMarkers.Status.REFUSED);
                PersistentChunkRefreshIndex.invalidateChunk(
                    level, ch.getPos().x, ch.getPos().z);
                return false;
            }
            LOGGER.warn("REBUILD_HALF_ACCEPTED [{},{}]: pass 2 produced {} of the"
                + " {} cleared blocks; out of restarts ({}), committing so the"
                + " chunk is not stuck - it is marked brown for repair.",
                ch.getPos().x, ch.getPos().z, producedThisPass,
                clearedBeforeCommit, refusals);
        }

        // The durable ledger is committed only after the generator reports a
        // complete placement. A crash/retry therefore cannot mark a partial
        // structure as current-year content.
        List<GeneratedBlockOwnershipIndex.OwnedBlock> transactionWrites =
            refreshOwnershipCache.remove(k);
        if (transactionWrites == null) transactionWrites = new ArrayList<>();
        transactionWrites.addAll(owned);
        if (!GeneratedBlockOwnershipIndex.commit(level, ch.getPos(), transactionWrites))
            return false;

        // ── STANDARD HOLD (neworld14) ─────────────────────────
        // The guard higher up in this method refuses a rebuild that produces
        // NOTHING. It did not refuse one that produced 2% -- and those were
        // stamped COMPLETE: newworld13 lost 2333 -> 183, newworld14 flattened
        // 29 chunks to zero and left 63 more far below what they held.
        // The retry is held to the same standard as the guard, but ONLY when the
        // chunk was already on this year before the rebuild started, so a jump
        // to a genuinely sparser year is never blocked.
        {
            int px = ch.getPos().x, pz = ch.getPos().z;
            int[] std = rebuildGuard.get(ck(px, pz));
            if (std != null && std[0] == 1) {
                int ownedNow = GeneratedBlockOwnershipIndex.ownedCount(level, ch.getPos());
                int attributedNow = 0;
                try {
                    attributedNow = net.buildtheearth.terraplusplus.generator.osm
                        .OsmBlockAttributionIndex.recordedBlocks(level, px, pz);
                } catch (Exception ignored) {}
                int expectedNow = Math.max(std[1], attributedNow);
                // At most MAX_REFUSALS restarts per chunk for the whole session.
                // Without the cap the chunk is cleared and rebuilt over and over:
                // neworld15 had columns of yellow > orange > purple > refused
                // repeating three or four times, all within 11 chunks of the
                // player, because each refusal sent it back to CLEARING and the
                // straggler list then queued it again.
                final int maxRefusals = Math.max(0, Integer.getInteger(
                    "terra.refresh.maxRefusals", 1));
                if (expectedNow >= 50 && ownedNow * 2 < expectedNow
                        && std.length > 3 && std[3] < maxRefusals) {
                    std[3]++;
                    LOGGER.warn(
                        "REBUILD_BELOW_STANDARD [{},{}]: kept {} of the {} this"
                        + " chunk held (record {}). Refusing to mark it done -"
                        + " it goes back to the queue and is cleared from the"
                        + " start, not stamped COMPLETE.",
                        px, pz, ownedNow, std[1], attributedNow);
                    net.buildtheearth.terraplusplus.generator.historical
                        .ChunkStatusMarkers.set(level, px, pz,
                            net.buildtheearth.terraplusplus.generator.historical
                                .ChunkStatusMarkers.Status.REFUSED);
                    // Retry must re-clear: a STRUCTURES retry that runs on top of
                    // this partial result is exactly how blocks end up owned by
                    // nobody (the gray ORPHANED case).
                    rebuildRestart.add(ck(px, pz));
                    PersistentChunkRefreshIndex.invalidateChunk(level, px, pz);
                    return false;
                } else if (expectedNow >= 50 && ownedNow * 2 < expectedNow) {
                    LOGGER.warn(
                        "REBUILD_BELOW_STANDARD [{},{}]: kept {} of {} - already"
                        + " restarted {} time(s), so it is accepted now instead"
                        + " of being cleared again. It will be painted brown.",
                        px, pz, ownedNow, expectedNow, std[3]);
                }
            }
        }

        // Placement succeeded, so the cached structures are no longer needed.
        // (They are only released here; a failed placement keeps them so the
        // retry does not have to re-fetch from the network.)
        refreshStructureCache.remove(k);

        ch.setUnsaved(true);
        sendChunkToClients(level, ch);

        return true;
    } catch (Exception e) {
        LOGGER.debug("refreshStructures [{},{}]: {}",
            ch.getPos().x, ch.getPos().z, e.getMessage());
        return false;
    }
}

    // ── TREE REMOVAL ──────────────────────────────────────────
    private static void removeTreesAboveSurface(
            net.minecraft.server.level.ServerLevel level,
            int bx,int groundY,int bz){
        BlockPos.MutableBlockPos pos=
            new BlockPos.MutableBlockPos();
        for(int y=groundY+1;
                y<=Math.min(groundY+60,XY-1);y++){
            pos.set(bx,y,bz);
            BlockState s=level.getBlockState(pos);
            if(s.isAir())continue;
            if(isTreeBlock(s))
                setHistoricalBlock(level, pos,AIR,3);
            else break;
        }
    }

    private static boolean isTreeBlock(BlockState s){
        if(s==null||s.isAir())return false;
        return s.getBlock() instanceof LeavesBlock
            ||s.is(Blocks.OAK_LOG)
            ||s.is(Blocks.BIRCH_LOG)
            ||s.is(Blocks.SPRUCE_LOG)
            ||s.is(Blocks.JUNGLE_LOG)
            ||s.is(Blocks.ACACIA_LOG)
            ||s.is(Blocks.DARK_OAK_LOG)
            ||s.is(Blocks.MANGROVE_LOG)
            ||s.is(Blocks.BAMBOO)
            ||s.is(Blocks.VINE)
            ||s.is(Blocks.OAK_LEAVES)
            ||s.is(Blocks.BIRCH_LEAVES)
            ||s.is(Blocks.SPRUCE_LEAVES)
            ||s.is(Blocks.JUNGLE_LEAVES)
            ||s.is(Blocks.ACACIA_LEAVES)
            ||s.is(Blocks.DARK_OAK_LEAVES)
            ||s.is(Blocks.MANGROVE_LEAVES);}

    private static boolean isYearSensitiveVegetation(
            BlockState s){
        if(s==null||s.isAir())return false;
        return s.is(Blocks.GRASS)
            ||s.is(Blocks.TALL_GRASS)
            ||s.is(Blocks.FERN)
            ||s.is(Blocks.LARGE_FERN)
            ||s.is(Blocks.DEAD_BUSH)
            ||s.is(Blocks.DANDELION)
            ||s.is(Blocks.POPPY)
            ||s.is(Blocks.CORNFLOWER)
            ||s.is(Blocks.AZURE_BLUET)
            ||s.is(Blocks.MOSS_CARPET)
            ||s.is(Blocks.SUGAR_CANE)
            ||s.is(Blocks.WHEAT)
            ||s.is(Blocks.FARMLAND);}

    private static boolean isNaturalSurfaceBlock(
            BlockState s){
        if(s==null||s.isAir())return false;
        return s.is(Blocks.GRASS_BLOCK)
            ||s.is(Blocks.DIRT)
            ||s.is(Blocks.COARSE_DIRT)
            ||s.is(Blocks.DIRT_PATH)
            ||s.is(Blocks.SAND)
            ||s.is(Blocks.RED_SAND)
            ||s.is(Blocks.GRAVEL)
            ||s.is(Blocks.STONE)
            ||s.is(Blocks.DEEPSLATE)
            ||s.is(Blocks.BEDROCK)
            ||s.is(Blocks.SNOW_BLOCK)
            ||s.is(Blocks.PACKED_ICE)
            ||s.is(Blocks.ICE)
            ||s.is(Blocks.PODZOL)
            ||s.is(Blocks.MUD)
            ||s.is(Blocks.TUFF)
            ||s.is(Blocks.SANDSTONE)
            ||s.is(Blocks.RED_SANDSTONE)
            ||s.is(Blocks.CLAY)
            ||s.is(Blocks.WATER)
            ||s.is(Blocks.TERRACOTTA)
            ||s.is(Blocks.WHITE_TERRACOTTA)
            ||s.is(Blocks.ORANGE_TERRACOTTA)
            ||s.is(Blocks.RED_TERRACOTTA)
            ||s.is(Blocks.YELLOW_TERRACOTTA)
            ||s.is(Blocks.BROWN_TERRACOTTA)
            ||s.is(Blocks.LIGHT_GRAY_TERRACOTTA)
            ||s.is(Blocks.CYAN_TERRACOTTA);}

    // ── CONFIG ────────────────────────────────────────────────
    private void resolveConfig(){
        if(configResolved)return;
        synchronized(this){
            if(configResolved)return;
            configResolved=true;
            if(worldConfig!=TerraWorldConfig.DEFAULT){
                LOGGER.info("Using saved config: {}",
                    worldConfig);
                if(worldConfig.timeEnabled)
                    TerraTimeManager.initialize(
                        worldConfig.timeEnabled,
                        worldConfig.timeScale,
                        worldConfig.baseYear);
                return;
            }
            try{
                TerraWorldConfig p=
                    net.buildtheearth.terraplusplus
                    .client.TerraWorldTypeHelper
                    .consumePendingConfig();
                if(p!=null){
                    worldConfig=p;
                    LOGGER.info(
                        "Applied pending config: {}",
                        worldConfig);
                    if(worldConfig.timeEnabled)
                        TerraTimeManager.initialize(
                            worldConfig.timeEnabled,
                            worldConfig.timeScale,
                            worldConfig.baseYear);
                }else{
                    LOGGER.info(
                        "No pending config, using DEFAULT");
                    TerraTimeManager.initialize();
                }
            }catch(NoClassDefFoundError ignored){
                LOGGER.info(
                    "Server mode, keeping DEFAULT");
                TerraTimeManager.initialize();
            }catch(Exception e){
                LOGGER.debug("resolveConfig: {}",
                    e.getMessage());
            }
        }
    }

    // ── LAZY INIT ─────────────────────────────────────────────
    private TerraDensityFunctions getDf(){
        if(df==null)synchronized(this){
            if(df==null){df=
                new TerraDensityFunctions(zoom,universeId);
                // ESA permanent-water areas as classify()'s
                // second sea witness (memory-only getClass;
                // UNKNOWN answers simply fall through).
                df.setEsaWaterQuery((la,lo)->{
                    try{return getWorldCover().getClass(la,lo)
                        ==EsaWorldCoverIndex.WorldCoverClass
                            .WATER;}
                    catch(Exception e){return false;}});}}
        return df;}
    private RiverLakeEngine getRle(){
        if(rle==null)synchronized(this){
            if(rle==null)rle=
                new RiverLakeEngine(getDf());}
        return rle;}
    private AsyncWaterManager getAsyncWaterManager(){
        if(asyncWaterManager==null)synchronized(this){
            if(asyncWaterManager==null){
                RiverLakeEngine water=getRle();
                asyncWaterManager=new AsyncWaterManager(
                    water.getOsmWaterIndex(), water.getOhmWaterIndex());
                LOGGER.info("AsyncWaterManager init");}}
        return asyncWaterManager;}

    public void shutdownAsyncWater(){
        AsyncWaterManager water=asyncWaterManager;
        if(water!=null)water.shutdown();
    }
    private TerraBiomeProvider getTerraBiomes(){
        if(terraBiomes==null)synchronized(this){
            if(terraBiomes==null)try{
                terraBiomes=new TerraBiomeProvider(
                    biomeSource);
                LOGGER.info("TerraBiomeProvider init "
                    +"({} biomes)",
                    terraBiomes.getBiomeCount());
            }catch(Exception e){
                LOGGER.error(
                    "TerraBiomeProvider failed: {}",
                    e.getMessage());}}
        return terraBiomes;}
    private OsmStructureIndex getStructureIndex(){
        if(structureIndex==null)synchronized(this){
            if(structureIndex==null){
                structureIndex=new OsmStructureIndex(studioPatch);
                // APPETIZER race guard: lets markServed detect
                // "tile already arrived" and self-swap (the
                // standalone RACE TEST caught chunks that would
                // otherwise stay provisional forever).
                final OsmStructureIndex idx=structureIndex;
                net.buildtheearth.terraplusplus.generator
                    .historical.ProvisionalServing.presenceCheck=
                    (la,lo)->idx.areTilesLoaded(la,la,lo,lo);
                LOGGER.info("OsmStructureIndex init");}}
        return structureIndex;}

    // ── PARADOX ENGINE ACCESSORS ──────────────────────────────
    /** Public block→geo for ParadoxEngine (returns [lon,lat]). */
    public double[] toGeoPublic(int blockX,int blockZ){
        var d=getDf();
        return d==null?null:d.toGeo(blockX,blockZ);}
    /** Public structure index access for ParadoxEngine. */
    public OsmStructureIndex getStructureIndexPublic(){
        return getStructureIndex();}
    /** Public WorldCover access for TerraCheck (batch 3, all-sources test). */
    public EsaWorldCoverIndex getWorldCoverPublic(){
        return getWorldCover();}
    /** Public water engine access for TerraCheck (batch 3). */
    public RiverLakeEngine getRlePublic(){
        return getRle();}
    /** Public density-functions access for TerraCheck (batch 3). */
    public TerraDensityFunctions getDfPublic(){
        return getDf();}
    /** Public OHM index access for TerraCheck (batch 3). */
    public OhmStructureIndex getOhmIndexPublic(){
        return getOhmIndex();}
    /** Public biome provider access for TerraCheck biome/ground audit. */
    public TerraBiomeProvider getBiomeProviderPublic(){
        return getTerraBiomes();}
    /** Effective surface code used by terrain painting (gbt). */
    public int getSurfaceTypeCodePublic(int bx,int bz){
        return gbt(bx,bz);}
    /** Roughness helper for TerraCheck expected mesa/scrub blocks. */
    public double getRoughnessPublic(int bx,int bz){
        try{var d=getDf();return d==null?0:d.calculateRoughness(bx,bz);}
        catch(Exception e){return 0;}}

    // ── COLD-START DESTINATION WARMUP ─────────────────────────
    // Run 7 forensics: /tpll to cold Durgam Cheruvu spent ~90s
    // generating terrain, and only THEN did chunks start asking
    // for structure/water/cover tiles — serially, per source.
    // The player wait and the network wait ran back-to-back.
    // This fires every source's prefetch in ONE parallel burst
    // at command time, so tiles download WHILE terrain
    // generates. Warm starts are untouched (prefetch methods
    // are mem+disk-checked no-ops on hits). ~0.01 deg covers
    // the teleport view radius.
    public void warmDestination(double lat,double lon){
        final double R=0.01;
        long t0=System.currentTimeMillis();
        int fired=0;
        try{getStructureIndex().prefetchTiles(
            lat-R,lat+R,lon-R,lon+R);fired++;
        }catch(Exception e){
            LOGGER.warn("WARMUP osm-struct failed: {}",
                e.getMessage());}
        // OVERTURE DEMOTION (user directive: "If osm is fast
        // there is no need for overture"): only prefetch the
        // appetizer when live OSM shows evidence of struggling
        // (API cooldown, recent failure, or last fetch >3s).
        // Healthy OSM = zero Overture bandwidth; the appetizer
        // machinery stays dormant and self-arms when needed.
        try{if(net.buildtheearth.terraplusplus.generator.osm
                .OsmStructureIndex.osmStruggling()){
            net.buildtheearth.terraplusplus.generator.osm
                .OvertureOsmIndex.getInstance()
                .prefetch(lat,lon);fired++;
            LOGGER.info("WARMUP: OSM struggling — Overture "
                +"appetizer armed");}
        }catch(Exception e){
            LOGGER.warn("WARMUP overture-osm failed: {}",
                e.getMessage());}
        try{if(worldConfig.overtureBuildings){
            getMicrosoftIndex().prefetchTiles(
                lat-R,lat+R,lon-R,lon+R);fired++;}
        }catch(Exception e){
            LOGGER.warn("WARMUP msft failed: {}",
                e.getMessage());}
        // BATCH-3 FIX (VIDA late): this warmup fired every source
        // EXCEPT VIDA. VIDA therefore only started when the first
        // chunk decorated, then waited out its own 5s cold-start
        // delay, then the ranged fetch — so the first chunks were
        // always born without VIDA buildings. Start it here, in
        // parallel with terrain generation, like everything else.
        try{if(worldConfig.vidaBuildings){
            getVidaIndex().prefetch(lat,lon);fired++;}
        }catch(Exception e){
            LOGGER.warn("WARMUP vida failed: {}",
                e.getMessage());}
        try{if(worldConfig.waterBodies){
            var rle=getRle();
            rle.getOsmWaterIndex().prefetch(lat,lon);
            rle.getOhmWaterIndex().prefetch(lat,lon);
            fired+=2;}
        }catch(Exception e){
            LOGGER.warn("WARMUP water failed: {}",
                e.getMessage());}
        try{getWorldCover().prefetch(lat,lon);fired++;
        }catch(Exception e){
            LOGGER.warn("WARMUP worldcover failed: {}",
                e.getMessage());}
        // 7th SOURCE (teleport/terrain fix): ELEVATION. It was
        // never prefetched — the one source every single column
        // of every chunk blocks on (up to 3s per missing tile,
        // serially). Warm the whole destination area so terrain
        // gen becomes pure math on memory hits.
        try{var d=getDf();
            if(d!=null&&d.isProjectionLoaded()){
                d.prefetchArea(lat-R,lat+R,lon-R,lon+R);
                fired++;}
        }catch(Exception e){
            LOGGER.warn("WARMUP elevation failed: {}",
                e.getMessage());}
        LOGGER.info("COLD WARMUP [{},{}]: {} sources "
            +"prefetching in parallel with terrain gen "
            +"({}ms to dispatch)",
            String.format("%.4f",lat),
            String.format("%.4f",lon),
            fired,System.currentTimeMillis()-t0);}

    private OsmStructureGenerator
            getStructureGenerator(){
        if(structureGenerator==null)synchronized(this){
            if(structureGenerator==null){
                structureGenerator=
                    new OsmStructureGenerator(
                        getStructureIndex(),getDf(),
                        worldConfig);
                LOGGER.info(
                    "OsmStructureGenerator init");}}
        return structureGenerator;}
    private MicrosoftIndex getMicrosoftIndex(){
        if(overtureIndex==null)synchronized(this){
            if(overtureIndex==null){
                overtureIndex=MicrosoftIndex.getInstance();
                LOGGER.info("MicrosoftIndex init");}}
        return overtureIndex;}
    private SourceCooperativeIndex getVidaIndex(){
        if(vidaIndex==null)synchronized(this){
            if(vidaIndex==null){
                vidaIndex=SourceCooperativeIndex.getInstance();
                LOGGER.info("SourceCooperativeIndex (VIDA) init");}}
        return vidaIndex;}
    private StructurePlacementQueue getPlacementQueue(){
        if(placementQueue==null)synchronized(this){
            if(placementQueue==null){
                placementQueue=
                    new StructurePlacementQueue();
                LOGGER.info("PlacementQueue init");}}
        return placementQueue;}
    private AsyncStructureManager getAsyncManager(){
        if(asyncManager==null)synchronized(this){
            if(asyncManager==null){
                asyncManager=new AsyncStructureManager(
                    getOhmIndex(),
                    getStructureIndex(),
                    getMicrosoftIndex(),
                    getStructureGenerator(),getDf(),
                    worldConfig,getPlacementQueue());
                LOGGER.info(
                    "AsyncStructureManager init");
                if(!StructureTickHandler.isInitialized())
                    StructureTickHandler.initialize(
                        getPlacementQueue(),
                        getStructureGenerator(),
                        asyncManager,getDf(),
                        worldConfig);}}
        return asyncManager;}
    private EsaWorldCoverIndex getWorldCover(){
        if(worldCover==null)synchronized(this){
            if(worldCover==null){
                worldCover=new EsaWorldCoverIndex();
                LOGGER.info(
                    "EsaWorldCoverIndex init");}}
        return worldCover;}
    private OhmStructureIndex getOhmIndex(){
        if(ohmIndex==null)synchronized(this){
            if(ohmIndex==null){
                ohmIndex=new OhmStructureIndex();
                ohmIndex.setEnabled(
                    worldConfig.ohmEnabled);
                LOGGER.info(
                    "OhmStructureIndex init "
                    +"(enabled={})",
                    worldConfig.ohmEnabled);}}
        return ohmIndex;}
    private HistoricalStructureManager
            getHistoricalManager(){
        if(historicalManager==null)synchronized(this){
            if(historicalManager==null){
                historicalManager=
                    new HistoricalStructureManager(
                        getOhmIndex(),
                        getStructureIndex(),
                        worldConfig);
                LOGGER.info(
                    "HistoricalStructureManager init");}}
        return historicalManager;}

    // ── CHUNK KEY ─────────────────────────────────────────────
    private long ck(int cx,int cz){
        return((long)cx<<32)|(cz&0xFFFFFFFFL);}

    private void evict(int cx,int cz){
        if(terrChunks.size()>8192)
            terrChunks.entrySet().removeIf(e->{
                int x=(int)(e.getKey()>>32);
                int z=(int)(e.getKey().longValue());
                return Math.abs(x-cx)>128
                    ||Math.abs(z-cz)>128;});
        if(strChunks.size()>65536)
            strChunks.entrySet().removeIf(e->{
                int x=(int)(e.getKey()>>32);
                int z=(int)(e.getKey().longValue());
                return Math.abs(x-cx)>512
                    ||Math.abs(z-cz)>512;});
        if(waterRetryChunks.size()>4096){
            long now=System.currentTimeMillis();
            waterRetryChunks.entrySet().removeIf(
                e->now-e.getValue()[0]
                    >WATER_RETRY_MAX_AGE_MS);}
        if(upcomingCache.size()>4096)
            upcomingCache.entrySet().removeIf(e->{
                int x=(int)(e.getKey()>>32);
                int z=(int)(e.getKey().longValue());
                return Math.abs(x-cx)>256
                    ||Math.abs(z-cz)>256;});}

    // ── NBT / PRESENCE ────────────────────────────────────────
    private boolean isTerrainPlaced(ChunkAccess ch){
        long k=ck(ch.getPos().x,ch.getPos().z);
        return terrChunks.containsKey(k)
            ||getChunkPresence(ch)>=PRESENCE_TERRAIN;}
    private void markTerrainPlaced(ChunkAccess ch){
        terrChunks.put(
            ck(ch.getPos().x,ch.getPos().z),true);}
    private boolean isDecorationPlaced(ChunkAccess ch){
        long k=ck(ch.getPos().x,ch.getPos().z);
        return strChunks.containsKey(k)
            ||getChunkPresence(ch)>=PRESENCE_DECORATED;}
    private void markDecorationPlaced(ChunkAccess ch){
        strChunks.put(
            ck(ch.getPos().x,ch.getPos().z),true);}

    // ── CHUNK PRESENCE ────────────────────────────────────────
    private int getChunkPresence(ChunkAccess ch){
        int cx=ch.getPos().getMinBlockX();
        int cz=ch.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos p=
            new BlockPos.MutableBlockPos();
        boolean hasTerrain=false,hasStructure=false;
        int[][] samples={
            {0,0},{4,0},{8,0},{12,0},
            {0,4},{4,4},{8,4},{12,4},
            {0,8},{4,8},{8,8},{12,8},
            {0,12},{4,12},{8,12},{12,12}};
        for(int[] s:samples){
            int lx=s[0],lz=s[1],sy;
            try{sy=ch.getHeight(
                Heightmap.Types.WORLD_SURFACE,lx,lz);
            }catch(Exception e){continue;}
            if(sy>MY+10){
                p.set(cx+lx,sy,cz+lz);
                BlockState bs=ch.getBlockState(p);
                if(!bs.isAir()&&!bs.is(Blocks.WATER))
                    hasTerrain=true;}
            if(!hasStructure)
                for(int y=sy;y<=Math.min(sy+60,
                        ch.getMaxBuildHeight()-1);y++){
                    p.set(cx+lx,y,cz+lz);
                    if(isStructBlock(
                            ch.getBlockState(p))){
                        hasStructure=true;break;}}
            if(hasTerrain&&hasStructure)break;}
        if(hasStructure)return PRESENCE_DECORATED;
        if(hasTerrain)return PRESENCE_TERRAIN;
        return PRESENCE_EMPTY;}

    private static boolean isStructBlock(BlockState s){
        if(s.isAir())return false;
        return s.is(Blocks.WHITE_CONCRETE)
            ||s.is(Blocks.LIGHT_GRAY_CONCRETE)
            ||s.is(Blocks.GRAY_CONCRETE)
            ||s.is(Blocks.BLACK_CONCRETE)
            ||s.is(Blocks.BROWN_CONCRETE)
            ||s.is(Blocks.CYAN_CONCRETE)
            ||s.is(Blocks.YELLOW_CONCRETE)
            ||s.is(Blocks.RED_CONCRETE)
            ||s.is(Blocks.ORANGE_CONCRETE)
            ||s.is(Blocks.LIME_CONCRETE)
            ||s.is(Blocks.GLASS_PANE)
            ||s.is(Blocks.LIGHT_BLUE_STAINED_GLASS)
            ||s.is(Blocks.OAK_DOOR)
            ||s.is(Blocks.IRON_DOOR)
            ||s.is(Blocks.SPRUCE_DOOR)
            ||s.is(Blocks.QUARTZ_BLOCK)
            ||s.is(Blocks.SMOOTH_QUARTZ)
            ||s.is(Blocks.QUARTZ_PILLAR)
            ||s.is(Blocks.RAIL)
            ||s.is(Blocks.IRON_BARS)
            ||s.is(Blocks.LANTERN)
            ||s.is(Blocks.SEA_LANTERN)
            ||s.is(Blocks.BRICKS)
            ||s.is(Blocks.POLISHED_ANDESITE)
            ||s.is(Blocks.POLISHED_DIORITE)
            ||s.is(Blocks.SMOOTH_STONE)
            ||s.is(Blocks.STONE_BRICK_WALL)
            ||s.is(Blocks.COBBLESTONE_WALL)
            ||s.is(Blocks.OAK_FENCE);}

    // ── OVERRIDES ─────────────────────────────────────────────
    @Override protected Codec<? extends ChunkGenerator>
        codec(){return CODEC;}
    @Override public int getGenDepth(){return GD;}
    @Override public int getSeaLevel(){return SL;}
    @Override public int getMinY(){return MY;}
    @Override public void applyCarvers(WorldGenRegion a,
        long b,RandomState c,BiomeManager d,
        StructureManager e,ChunkAccess f,
        GenerationStep.Carving g){
        // Caves Phase 1 (2026-11-20): the vanilla carver
        // pipeline is inert under our custom fill, so karst
        // caves are carved by hand here. See CAVES_PHASE1.md.
        try{carveKarstCaves(a,f);}
        catch(Exception ex){
            LOGGER.debug("carveKarstCaves: {}",ex.getMessage());}
        if(g==GenerationStep.Carving.AIR)
            decorateUnderground(f,b);
    }

    // ── KARST CAVE CARVER (2026-11-20) ────────────────────
    // Deterministic 80 m grid of seeded "worm" tunnels with
    // occasional chambers, generated from world coordinates
    // only — a worm crossing a chunk border is recomputed
    // identically by the neighbouring chunk, so tunnels are
    // continuous. Only own-chunk blocks are written. Design
    // notes & limits: CAVES_PHASE1.md.
    private static final java.util.concurrent.atomic
        .AtomicLong CAVE_CHUNKS=
        new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic
        .AtomicLong CAVE_BLOCKS=
        new java.util.concurrent.atomic.AtomicLong();

    private static long mixSeed(int gx,int gz,long salt){
        long h=(long)gx*0x9E3779B97F4A7C15L
            ^(long)gz*0xC2B2AE3D27D4EB4FL^salt;
        h^=h>>>33;h*=0xFF51AFD7ED558CCDL;
        h^=h>>>33;return h;}

    /** Stable [0,1) hash of a block position. */
    private static double hash3(int x,int y,int z){
        long h=(long)x*0x8DA6B343L^(long)y*0xD8163841L
            ^(long)z*0xCB1AB31FL;
        h^=h>>>33;h*=0xFF51AFD7ED558CCDL;h^=h>>>33;
        return (h>>>11)*(1.0/9007199254740992.0);}

    private static boolean isCaveRock(BlockState s){
        var b=s.getBlock();
        return b==Blocks.STONE||b==Blocks.DEEPSLATE
            ||b==Blocks.GRANITE||b==Blocks.DIORITE
            ||b==Blocks.ANDESITE||b==Blocks.TUFF
            ||b==Blocks.CALCITE||b==Blocks.DRIPSTONE_BLOCK||b==Blocks.BASALT
            ||b==Blocks.SANDSTONE||b==Blocks.RED_SANDSTONE;}

    private static final ThreadLocal<boolean[]> KARST_PROTECTED_COLS = new ThreadLocal<>();

    private boolean[] computeKarstTunnelShield(ChunkAccess ch, int minX, int minZ, double cLat, double cLon) {
        boolean[] prot = new boolean[256];
        boolean any = false;
        var legs = MappedTunnelRoutes.forChunk(ch.getPos().x, ch.getPos().z);
        if (!legs.isEmpty()) {
            for (var leg : legs) {
                var a = leg.from();
                var b = leg.to();
                double vx = b.x() - a.x(), vz = b.z() - a.z();
                double len2 = vx * vx + vz * vz;
                for (int lx = 0; lx < 16; lx++) {
                    double px = minX + lx + 0.5;
                    for (int lz = 0; lz < 16; lz++) {
                        double pz = minZ + lz + 0.5;
                        double t = len2 > 1e-6
                            ? Math.max(0.0, Math.min(1.0, ((px - a.x()) * vx + (pz - a.z()) * vz) / len2))
                            : 0.0;
                        double dx = px - (a.x() + t * vx);
                        double dz = pz - (a.z() + t * vz);
                        if (dx * dx + dz * dz <= 81.0) { // 9-block rock shield around MappedTunnelRoutes
                            prot[lx * 16 + lz] = true;
                            any = true;
                        }
                    }
                }
            }
        }
        if (JenolanSurvey.near(minX, minZ)) {
            for (var p : JenolanSurvey.SAMPLES) {
                double sx = JenolanSurvey.X + p.x();
                double sz = JenolanSurvey.Z + p.z();
                for (int lx = 0; lx < 16; lx++) {
                    double dx = (minX + lx + 0.5) - sx;
                    if (Math.abs(dx) > 9.0) continue;
                    for (int lz = 0; lz < 16; lz++) {
                        double dz = (minZ + lz + 0.5) - sz;
                        if (dx * dx + dz * dz <= 81.0) {
                            prot[lx * 16 + lz] = true;
                            any = true;
                        }
                    }
                }
            }
        }
        // Protect already-cached OSM underground railway/subway/road/canal tunnels
        try {
            var idx = this.structureIndex;
            if (idx != null && Double.isFinite(cLat) && Double.isFinite(cLon)
                    && idx.areTilesLoaded(cLat, cLat, cLon, cLon)) {
                var tile = idx.query(cLat, cLon);
                if (tile != null && tile.valid && tile.structures != null) {
                    var dfr = getDf();
                    for (OsmStructureIndex.OsmStructure s : tile.structures) {
                        if (!s.tunnel && !s.underground) continue;
                        if (s.maxLat < cLat - 0.002 || s.minLat > cLat + 0.002
                                || s.maxLon < cLon - 0.003 || s.minLon > cLon + 0.003) {
                            continue;
                        }
                        for (int lx = 0; lx < 16; lx++) {
                            for (int lz = 0; lz < 16; lz++) {
                                if (prot[lx * 16 + lz]) continue;
                                double[] g = dfr.toGeo(minX + lx, minZ + lz);
                                if (g != null && Double.isFinite(g[0]) && Double.isFinite(g[1])
                                        && s.distanceToLine(g[1], g[0]) <= 10.0) {
                                    prot[lx * 16 + lz] = true;
                                    any = true;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return any ? prot : null;
    }

    private void carveKarstCaves(WorldGenRegion region,
            ChunkAccess ch){
        if(!realCavesEnabled())return;
        var dfr=getDf();
        if(dfr==null||!dfr.isProjectionLoaded())return;
        int minX=ch.getPos().getMinBlockX();
        int minZ=ch.getPos().getMinBlockZ();
        var centre=dfr.classify(minX+8,minZ+8);
        if(centre==null
            ||centre.type==TerraDensityFunctions
                .TerrainType.INVALID
            ||Double.isNaN(centre.latitude)
            ||Double.isNaN(centre.longitude))return;
        var tt=centre.type;
        // Deep-water chunks have neither karst caves nor
        // real cave entrances worth simulating.
        if(tt==TerraDensityFunctions.TerrainType.OCEAN
            ||tt==TerraDensityFunctions.TerrainType
                .SHALLOW_WATER
            ||tt==TerraDensityFunctions.TerrainType
                .BELOW_SEA_WATER)return;
        // Per-column surface estimate + land mask.
        int[] surf=new int[256];
        boolean[] land=new boolean[256];
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                var col=dfr.classify(minX+lx,minZ+lz);
                int i=lx*16+lz;
                if(col==null
                    ||col.type==TerraDensityFunctions
                        .TerrainType.INVALID
                    ||Double.isNaN(col.elevationMeters)){
                    surf[i]=SL;land[i]=false;continue;}
                surf[i]=col.surfaceY;
                land[i]=col.type==TerraDensityFunctions
                        .TerrainType.LAND
                    ||col.type==TerraDensityFunctions
                        .TerrainType.COASTLINE;}

        long carvedHere=0;
        boolean[] shield = computeKarstTunnelShield(ch, minX, minZ, centre.latitude, centre.longitude);
        if (shield != null) KARST_PROTECTED_COLS.set(shield);
        try {
        final int CELL=80, REACH=362; // 220 steps at 1.6 blocks plus chamber radius.
        int gx0=Math.floorDiv(minX-REACH,CELL);
        int gx1=Math.floorDiv(minX+15+REACH,CELL);
        int gz0=Math.floorDiv(minZ-REACH,CELL);
        int gz1=Math.floorDiv(minZ+15+REACH,CELL);
        var pos=new net.minecraft.core.BlockPos.MutableBlockPos();
        for(int gx=gx0;gx<=gx1;gx++)
          for(int gz=gz0;gz<=gz1;gz++){
            var rng=new java.util.Random(
                mixSeed(gx,gz,0xCA7E5L));
            int roll=rng.nextInt(100);
            int sx=gx*CELL+rng.nextInt(CELL);
            int sz=gz*CELL+rng.nextInt(CELL);
            if(sx<minX-REACH||sx>minX+15+REACH
                ||sz<minZ-REACH||sz>minZ+15+REACH)continue;
            var geo=dfr.toGeo(sx,sz);
            if(geo==null||!Double.isFinite(geo[0])||!Double.isFinite(geo[1]))continue;
            int score=KarstData.score(geo[1],geo[0]);
            if(score<KarstData.KARST_MIN_SCORE||roll>=score)continue;
            var sc=dfr.classify(sx,sz);
            if(sc==null||(sc.type!=TerraDensityFunctions.TerrainType.LAND
                &&sc.type!=TerraDensityFunctions.TerrainType.COASTLINE))continue;
            int surfStart=sc.surfaceY;
            double x=sx+0.5,z=sz+0.5;
            double y=Math.max(MY+320,
                surfStart-15-rng.nextInt(40));
            double heading=rng.nextDouble()*Math.PI*2.0;
            double pitch=-0.08-rng.nextDouble()*0.15;
            double baseRad=2.0+rng.nextDouble()*1.3;
            int steps=60+rng.nextInt(161);
            int chamberEvery=40+rng.nextInt(60);
            for(int step=0;step<steps;step++){
                heading+=(rng.nextDouble()-0.5)*0.55;
                pitch+=(rng.nextDouble()-0.5)*0.28;
                pitch+=(-0.05-pitch)*0.02;
                if(pitch>0.45)pitch=0.45;
                if(pitch<-0.65)pitch=-0.65;
                x+=Math.cos(heading)*1.6;
                z+=Math.sin(heading)*1.6;
                y+=pitch*1.6;
                if(y<MY+280)y=MY+280;
                double rad=baseRad
                    +Math.sin(step*0.35)*0.5;
                carvedHere+=carveBall(region,ch,minX,minZ,
                    surf,land,x,y,z,rad,pos);
                if(step>0&&step%chamberEvery==0)
                    carvedHere+=carveEllipsoid(region,ch,
                        minX,minZ,surf,land,x,y,z,
                        5.0+rng.nextDouble()*4.0,
                        3.0+rng.nextDouble()*2.0,
                        5.0+rng.nextDouble()*4.0,pos);
            }
          }
        } finally {
            KARST_PROTECTED_COLS.remove();
        }
        if(carvedHere>0){
            long n=CAVE_CHUNKS.incrementAndGet();
            CAVE_BLOCKS.addAndGet(carvedHere);
            if(n%100==0)
                LOGGER.info("CAVES carvedChunks={} "
                    +"carvedBlocks={}",n,CAVE_BLOCKS.get());}
        // Phase 2 (2026-11-20): real caves & underground
        // structures at their true locations, any geology.
        if(UniverseTransforms.PRIME.equals(universeId))
            carveJenolanPilot(ch,minX,minZ,surf,land);
        carveRealCaves(region,ch,minX,minZ,surf,land,
            centre.latitude,centre.longitude);
        carveMappedTunnelLegs(region,ch,minX,minZ,surf,land);
    }

    private void carveJenolanPilot(ChunkAccess ch,int minX,int minZ,int[] surf,boolean[] land){
        if(JenolanSurvey.SAMPLES.isEmpty()||!JenolanSurvey.near(minX,minZ))return;
        var entrance=getDf().classify((int)Math.floor(JenolanSurvey.X),(int)Math.floor(JenolanSurvey.Z));
        if(entrance==null||!Double.isFinite(entrance.elevationMeters))return;
        switch(entrance.type){
            case INVALID,OCEAN,SHALLOW_WATER,BELOW_SEA_WATER,RIVER,LAKE -> {return;}
            default -> {}
        }
        var pos=new BlockPos.MutableBlockPos();
        for(var p:JenolanSurvey.SAMPLES){
            double x=JenolanSurvey.X+p.x(),z=JenolanSurvey.Z+p.z();
            double y=entrance.surfaceY+p.y();
            for(int bx=Math.max(minX,(int)Math.floor(x-2.4));bx<=Math.min(minX+15,(int)Math.floor(x+2.4));bx++)
                for(int bz=Math.max(minZ,(int)Math.floor(z-2.4));bz<=Math.min(minZ+15,(int)Math.floor(z+2.4));bz++){
                    int ci=(bx-minX)*16+bz-minZ;
                    if(!land[ci])continue;
                    boolean mouth=JenolanSurvey.mouth(bx+0.5,bz+0.5,p);
                    int low=Math.max(ch.getMinBuildHeight()+8,(int)Math.floor(y-2));
                    int high=Math.min(ch.getMaxBuildHeight()-9,(int)Math.ceil(y+2));
                    for(int by=low;by<=high;by++){
                        if(!mouth&&by>surf[ci]-8)continue;
                        double dx=(bx+0.5-x)/2.4,dz=(bz+0.5-z)/2.4,dy=(by+0.5-y)/2.0;
                        if(dx*dx+dy*dy+dz*dz>1)continue;
                        pos.set(bx,by,bz);
                        var cur=ch.getBlockState(pos);
                        if(cur.isAir()||!cur.getFluidState().isEmpty())continue;
                        if(!(mouth?canCarveShaftBlock(cur):isCaveRock(cur)))continue;
                        if(!mouth){
                            pos.set(bx,by+7,bz);
                            if(!isCaveRock(ch.getBlockState(pos)))continue;
                            pos.set(bx,by,bz);
                        }
                        ch.setBlockState(pos,AIR,false);
                    }
                }
        }
    }

    private void carveMappedTunnelLegs(WorldGenRegion region,ChunkAccess ch,
            int minX,int minZ,int[] surf,boolean[] land){
        var legs=MappedTunnelRoutes.forChunk(ch.getPos().x,ch.getPos().z);
        if(legs.isEmpty())return;
        var pos=new BlockPos.MutableBlockPos();
        for(var leg:legs){
            var a=leg.from(); var b=leg.to();
            int steps=(int)Math.ceil(Math.hypot(Math.hypot(b.x()-a.x(),b.z()-a.z()),b.y()-a.y()));
            for(int i=0;i<=steps;i++){
                double t=(double)i/steps;
                double x=a.x()+(b.x()-a.x())*t;
                double floor=a.y()+(b.y()-a.y())*t;
                double z=a.z()+(b.z()-a.z())*t;
                boolean portal=Math.min(Math.hypot(x-leg.entrance().x(),z-leg.entrance().z()),
                    Math.hypot(x-leg.exit().x(),z-leg.exit().z()))<=24;
                carveTunnelSection(ch,minX,minZ,surf,land,x,floor,z,portal,pos);
            }
        }
    }

    // Keep the mapped roadbed intact. Only a short window around the two
    // imported endpoints may break the surface; never carve water or structures.
    private static void carveTunnelSection(ChunkAccess ch,int minX,int minZ,
            int[] surf,boolean[] land,double x,double floor,double z,boolean portal,
            BlockPos.MutableBlockPos pos){
        int y0=(int)Math.floor(floor)+1;
        if(y0<ch.getMinBuildHeight()+8||y0+4>=ch.getMaxBuildHeight()-8)return;
        for(int bx=Math.max(minX,(int)Math.floor(x-3));bx<=Math.min(minX+15,(int)Math.floor(x+3));bx++)
            for(int bz=Math.max(minZ,(int)Math.floor(z-3));bz<=Math.min(minZ+15,(int)Math.floor(z+3));bz++){
                double dx=bx+0.5-x,dz=bz+0.5-z;
                if(dx*dx+dz*dz>9.0)continue;
                int ci=(bx-minX)*16+bz-minZ;
                if(!land[ci])continue;
                boolean mouth=portal&&Math.abs(surf[ci]-floor)<=24;
                int top=y0+3;
                if(!mouth&&top>surf[ci]-8)continue;
                boolean clear=true;
                for(int y=y0;y<=top;y++){
                    pos.set(bx,y,bz);
                    var state=ch.getBlockState(pos);
                    if(!state.getFluidState().isEmpty()||(!state.isAir()
                            && !(mouth?canCarveShaftBlock(state):isCaveRock(state)))){
                        clear=false;break;
                    }
                }
                if(!clear)continue;
                for(int y=y0;y<=top;y++){
                    pos.set(bx,y,bz);
                    if(!ch.getBlockState(pos).isAir())ch.setBlockState(pos,AIR,false);
                }
                // Ensure solid floor under mapped tunnel roadbed
                pos.set(bx,y0-1,bz);
                if(ch.getBlockState(pos).isAir()){
                    ch.setBlockState(pos,y0-1<=0?DEEPSLATE:STONE,false);
                }
            }
    }

    // ── PHASE 2: REAL CAVES & STRUCTURES (2026-11-20) ────
    // Every known cave/mine/bunker point (CaveData) whose
    // passages can reach this chunk is simulated from its
    // true entrance with a position-seeded worm — the same
    // determinism trick as Phase 1, so systems continue
    // across chunk borders. Type 2 (described) caves steer
    // to their real depth and run toward their real length
    // (passage generation capped — see CAVES_PHASE2.md);
    // dots get a modest system. Sensitive points (coords
    // degraded by the source on purpose) are skipped.
    private static final java.util.concurrent.atomic
        .AtomicLong REALCAVE_BUILT=
        new java.util.concurrent.atomic.AtomicLong();

    private static int stepsFor(int idx){
        if(CaveData.hasLength(idx))
            return (int)Math.max(90,Math.min(2200,
                CaveData.lengthM(idx)/1.4));
        long h=mixSeed(idx,idx*7+1,0xD07L);
        return 90+(int)((h>>>33)%231);}

    private void carveRealCaves(WorldGenRegion region,
            ChunkAccess ch,int minX,int minZ,int[] surf,
            boolean[] land,double cLat,double cLon){
        if(!CaveData.ensureLoaded())return;
        var dfr=getDf();
        double latR=0.055;
        double lonR=latR/Math.max(0.25,
            Math.cos(Math.toRadians(cLat)));
        var pts=CaveData.inBox(cLat-latR,cLat+latR,
            cLon-lonR,cLon+lonR);
        if(pts.isEmpty())return;
        int[][] cand=new int[pts.size()][];
        int nc=0;
        for(int idx:pts){
            if(CaveData.isSensitive(idx))continue;
            double[] bxz=dfr.fromGeo(
                CaveData.lat(idx),CaveData.lon(idx));
            if(bxz==null||!Double.isFinite(bxz[0])
                ||!Double.isFinite(bxz[1]))continue;
            int ex=(int)Math.floor(bxz[0]);
            int ez=(int)Math.floor(bxz[1]);
            // Bound by the longest possible path for each feature kind.
            int reach=switch(CaveData.kind(idx)){
                case CaveData.KIND_BUNKER -> 8;
                case CaveData.KIND_MINE_SHAFT -> 274;
                case CaveData.KIND_MINE_ADIT -> 355;
                default -> (int)Math.ceil(stepsFor(idx)*1.6)+12;
            };
            if(CaveData.kind(idx)==CaveData.KIND_CAVE){
                var survey=SurveyedCaves.at(CaveData.lat(idx),CaveData.lon(idx));
                if(survey!=null)reach=Math.max(reach,survey.reach());
            }
            if(ex<minX-reach||ex>minX+15+reach
                ||ez<minZ-reach||ez>minZ+15+reach)continue;
            cand[nc++]=new int[]{idx,ex,ez};}
        if(nc==0)return;
        // Stable order across neighboring chunks. A nearest-N cap
        // selects different paths across borders and cuts tunnels off.
        java.util.Arrays.sort(cand,0,nc,
            java.util.Comparator.comparingInt(a->a[0]));
        var pos=new net.minecraft.core.BlockPos.MutableBlockPos();
        for(int i=0;i<nc;i++){
            int idx=cand[i][0],ex=cand[i][1],ez=cand[i][2];
            boolean inChunk=ex>=minX&&ex<minX+16
                &&ez>=minZ&&ez<minZ+16;
            buildRealCave(region,ch,minX,minZ,surf,land,
                idx,ex,ez,inChunk,pos);}}

    private void buildRealCave(WorldGenRegion region,
            ChunkAccess ch,int minX,int minZ,int[] surf,
            boolean[] land,int idx,int ex,int ez,
            boolean inChunk,
            net.minecraft.core.BlockPos.MutableBlockPos pos){
        var dfr=getDf();
        var ecol=dfr.classify(ex,ez);
        if(ecol==null
            ||ecol.type==TerraDensityFunctions
                .TerrainType.INVALID
            ||Double.isNaN(ecol.elevationMeters))return;
        var et=ecol.type;
        // Never drain a water body for an entrance.
        if(et==TerraDensityFunctions.TerrainType.OCEAN
            ||et==TerraDensityFunctions.TerrainType
                .SHALLOW_WATER
            ||et==TerraDensityFunctions.TerrainType
                .BELOW_SEA_WATER
            ||et==TerraDensityFunctions.TerrainType.RIVER
            ||et==TerraDensityFunctions.TerrainType.LAKE)
            return;
        int surfY=ecol.surfaceY;
        int kind=CaveData.kind(idx);
        var rng=new java.util.Random(
            mixSeed(ex,ez,idx*2654435761L));
        boolean built=false;
        int plannedDepth=12;

        var survey=kind==CaveData.KIND_CAVE
                ?SurveyedCaves.at(CaveData.lat(idx),CaveData.lon(idx)):null;
        if(survey!=null){
            boolean fits=true;
            for(var station:survey.stations())
                if(surfY+station.y()<MY+12||surfY+station.y()>XY-12){fits=false;break;}
            if(fits){
                var points=survey.stations();
                for(int i=1;i<points.size();i++){
                    var a=points.get(i-1);var b=points.get(i);
                    if(ex+Math.max(a.x(),b.x())+4<minX||ex+Math.min(a.x(),b.x())-4>minX+15
                        ||ez+Math.max(a.z(),b.z())+4<minZ||ez+Math.min(a.z(),b.z())-4>minZ+15)continue;
                    int count=Math.max(1,(int)Math.ceil(Math.hypot(Math.hypot(b.x()-a.x(),b.z()-a.z()),b.y()-a.y())));
                    for(int j=0;j<=count;j++){
                        double t=(double)j/count;
                        carveBall(region,ch,minX,minZ,surf,land,
                            ex+0.5+a.x()+(b.x()-a.x())*t,surfY+a.y()+(b.y()-a.y())*t,
                            ez+0.5+a.z()+(b.z()-a.z())*t,2.4,pos);
                    }
                }
                boolean opened=carveShaft(region,minX,minZ,surf,land,ex,ez,
                    surfY+(int)Math.floor(points.get(0).y()),false,pos)>0;
                if(opened&&inChunk)LOGGER.info("REALCAVE BLUEPRINT {} source={} stations={}",
                    CaveData.name(idx),survey.source(),points.size());
                return;
            }
        }

        if(kind==CaveData.KIND_BUNKER){
            carveEllipsoid(region,ch,minX,minZ,surf,land,
                ex+0.5,surfY-12,ez+0.5,6.0,3.0,6.0,pos);
            built=carveShaft(region,minX,minZ,surf,land,ex,ez,
                surfY-12,true,pos)>0;
        }else if(kind==CaveData.KIND_MINE_SHAFT){
            int depth=CaveData.hasDepth(idx)
                ?Math.max(20,Math.min(CaveData.depthM(idx),
                    surfY-(MY+160)))
                :50+rng.nextInt(110);
            int bottomY=surfY-depth;
            plannedDepth=depth;
            carveBall(region,ch,minX,minZ,surf,land,
                ex+0.5,bottomY+2,ez+0.5,2.4,pos);
            // Two crossing galleries at the shaft bottom.
            double h0=rng.nextDouble()*Math.PI;
            for(int g=0;g<2;g++){
                double heading=h0+g*Math.PI/2.0;
                double x=ex+0.5,z=ez+0.5,y=bottomY+2;
                int gsteps=70+rng.nextInt(100);
                for(int s=0;s<gsteps;s++){
                    heading+=(rng.nextDouble()-0.5)*0.3;
                    x+=Math.cos(heading)*1.6;
                    z+=Math.sin(heading)*1.6;
                    carveBall(region,ch,minX,minZ,surf,land,
                        x,y,z,1.7,pos);}}
            built=carveShaft(region,minX,minZ,surf,land,ex,ez,bottomY,true,pos)>0;
        }else{
            // Cave (described or dot) and mine adit.
            boolean adit=kind==CaveData.KIND_MINE_ADIT;
            int steps=adit?60+rng.nextInt(160)
                          :stepsFor(idx);
            double targetDepth=CaveData.hasDepth(idx)
                ?CaveData.depthM(idx)
                :(adit?10:25+rng.nextInt(86));
            double yTarget=Math.max(MY+140,
                surfY-targetDepth);
            double x=ex+0.5,z=ez+0.5;
            double y=surfY-(adit?10:12);
            double heading=rng.nextDouble()*Math.PI*2.0;
            double pitch=adit?-0.02:-1.0;
            double baseRad=adit?1.7:2.1+rng.nextDouble()*1.1;
            int chamberEvery=110+rng.nextInt(120);
            // With no surveyed portal orientation, use a short access
            // opening into the buried passage instead of a blind adit.
            int accessBottom=(int)Math.floor(y);
            boolean surveyedDepth=!adit&&CaveData.hasDepth(idx);
            double startY=y;
            // The reported depth is a maximum, not a surveyed route.
            // Reach it when the passage budget allows, without a final jump.
            double plannedEndY=Math.min(startY,Math.max(yTarget,startY-steps*2.4));
            double deepestY=y;
            carveBall(region,ch,minX,minZ,surf,land,
                x,y,z,Math.max(2.4,baseRad),pos);
            for(int s=0;s<steps;s++){
                double want=Math.max(-2.3,Math.min(0.3,
                    (yTarget-y)/55.0));
                pitch+=(want-pitch)*0.07
                    +(rng.nextDouble()-0.5)*0.22;
                if(pitch>0.4)pitch=0.4;
                if(pitch<-2.6)pitch=-2.6;
                heading+=(rng.nextDouble()-0.5)*0.5;
                double prevX=x,prevY=y,prevZ=z;
                x+=Math.cos(heading)*1.6;
                z+=Math.sin(heading)*1.6;
                y+=pitch*1.6;
                if(surveyedDepth)y=startY+(plannedEndY-startY)*(s+1.0)/steps;
                if(y<MY+120)y=MY+120;
                deepestY=Math.min(deepestY,y);
                double rad=baseRad+Math.sin(s*0.3)*0.4;
                // Sample steep spans at <1 block vertical spacing.
                int slices=Math.max(1,(int)Math.ceil(Math.abs(y-prevY)/0.9));
                for(int j=1;j<slices;j++){
                    double t=(double)j/slices;
                    carveBall(region,ch,minX,minZ,surf,land,
                        prevX+(x-prevX)*t,prevY+(y-prevY)*t,
                        prevZ+(z-prevZ)*t,rad,pos);}
                carveBall(region,ch,minX,minZ,surf,land,
                    x,y,z,rad,pos);
                if(!adit&&s>0&&s%chamberEvery==0)
                    carveEllipsoid(region,ch,minX,minZ,
                        surf,land,x,y,z,
                        5.0+rng.nextDouble()*4.0,
                        3.0+rng.nextDouble()*2.0,
                        5.0+rng.nextDouble()*4.0,pos);}
            plannedDepth=(int)Math.round(surfY-deepestY);
            built=carveShaft(region,minX,minZ,surf,land,ex,ez,accessBottom,adit,pos)>0;
        }

        if(built&&inChunk){
            long n=REALCAVE_BUILT.incrementAndGet();
            if(n<=25||n%250==0)
                LOGGER.info("REALCAVE {} kind={} depth={} "
                    +"len={} plannedDepth={} entranceX={} entranceZ={} entrancesBuilt={}",
                    CaveData.name(idx),kind,
                    CaveData.depthM(idx),
                    CaveData.lengthM(idx),plannedDepth,ex,ez,n);}}

    /** Carve the local columns of a 2x2 entrance, even when it spans chunks. */
    private long carveShaft(WorldGenRegion region,
            int minX,int minZ,int[] surf,boolean[] land,int ex,int ez,int bottomY,boolean addLadder,
            net.minecraft.core.BlockPos.MutableBlockPos pos){
        // Choose an outer wall that shares the ladder column's chunk.
        // At x mod 16 == 0 use the east wall; otherwise use the west wall.
        boolean east=Math.floorMod(ex,16)==0;
        int ladderX=east?ex+1:ex;
        int wallX=east?ex+2:ex-1;
        var facing=east?net.minecraft.core.Direction.WEST:net.minecraft.core.Direction.EAST;
        BlockState ladder=Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING,facing);
        long n=0;
        for(int bx=Math.max(ex,minX);bx<=Math.min(ex+1,minX+15);bx++)
            for(int bz=Math.max(ez,minZ);bz<=Math.min(ez+1,minZ+15);bz++){
                int ci=(bx-minX)*16+(bz-minZ);
                if(!land[ci])continue;
                // The painted surface can sit above the projected Y.
                // Find the actual cap in a bounded band; never remove a
                // fluid or a block outside the natural-terrain allowlist.
                int top=Math.min(XY-8,surf[ci]+12);
                int bottom=Math.max(MY+8,bottomY);
                while(top>=bottom){
                    pos.set(bx,top,bz);
                    if(!region.getBlockState(pos).isAir())break;
                    top--;
                }
                if(top<bottom)continue;
                // Preflight the entire column to avoid leaving a blind
                // opening on top of fluid or a protected block.
                boolean clear=true;
                for(int y=top;y>=bottom;y--){
                    pos.set(bx,y,bz);
                    var state=region.getBlockState(pos);
                    // Foliage at the mouth is not a protected structure.
                    // Still refuse logs, fluid and any other non-natural block.
                    boolean leafCap=y>=surf[ci]-4 && state.getFluidState().isEmpty()
                        && state.is(net.minecraft.tags.BlockTags.LEAVES);
                    if(!leafCap&&!canCarveShaftBlock(state)){
                        clear=false;break;
                    }
                }
                if(!clear)continue;
                for(int y=top;y>=bottom;y--){
                    pos.set(bx,y,bz);
                    var state=region.getBlockState(pos);
                    if(!state.isAir()){region.setBlock(pos,AIR,2);n++;}
                    if(addLadder&&bx==ladderX&&bz==ez){
                        pos.set(wallX,y,bz);
                        var wall=region.getBlockState(pos);
                        if(wall.isAir()&&land[(wallX-minX)*16+bz-minZ]
                                &&y<=surf[(wallX-minX)*16+bz-minZ]){
                            wall=Blocks.STONE_BRICKS.defaultBlockState();
                            region.setBlock(pos,wall,2);
                        }
                        if(wall.isFaceSturdy(region,pos,facing)){
                            pos.set(bx,y,bz);
                            region.setBlock(pos,ladder,2);
                        }
                    }
                }
            }
        return n;
    }

    private static boolean canCarveShaftBlock(BlockState state){
        return state.getFluidState().isEmpty() && (state.isAir()
            ||isCaveRock(state)||state.is(Blocks.GRASS_BLOCK)
            ||state.is(Blocks.DIRT)||state.is(Blocks.COARSE_DIRT)
            ||state.is(Blocks.ROOTED_DIRT)||state.is(Blocks.PODZOL)
            ||state.is(Blocks.SAND)||state.is(Blocks.RED_SAND)
            ||state.is(Blocks.GRAVEL)||state.is(Blocks.MUD)||state.is(Blocks.CLAY)
            ||state.is(Blocks.MOSS_BLOCK)||state.is(Blocks.SNOW_BLOCK)
            ||state.is(Blocks.SNOW));
    }

    /** Carves one squashed sphere (tunnel cross-section or,
     *  with chamber=true, a room). Returns blocks carved in
     *  this chunk. Never breaks the surface (solid-ceiling
     *  check), never touches water columns or <=8 blocks
     *  below the estimated surface. */
    private long carveBall(WorldGenRegion region,
            ChunkAccess ch,int minX,int minZ,int[] surf,
            boolean[] land,double cx,double cy,double cz,
            double rad,
            net.minecraft.core.BlockPos.MutableBlockPos pos){
        return carveEllipsoid(region,ch,minX,minZ,surf,land,
            cx,cy,cz,rad,rad*0.75,rad,pos);}

    private long carveEllipsoid(WorldGenRegion region,
            ChunkAccess ch,int minX,int minZ,int[] surf,
            boolean[] land,double cx,double cy,double cz,
            double rx,double ry,double rz,
            net.minecraft.core.BlockPos.MutableBlockPos pos){
        long n=0;
        int x0=(int)Math.floor(cx-rx),x1=(int)Math.ceil(cx+rx);
        int y0=(int)Math.floor(cy-ry),y1=(int)Math.ceil(cy+ry);
        int z0=(int)Math.floor(cz-rz),z1=(int)Math.ceil(cz+rz);
        if(x1<minX||x0>minX+15||z1<minZ||z0>minZ+15)
            return 0;
        if(y1<MY+8||y0>XY-16)return 0;
        double rr=Math.max(rx,rz);
        boolean[] prot = KARST_PROTECTED_COLS.get();
        for(int bx=Math.max(x0,minX);bx<=Math.min(x1,minX+15);bx++)
          for(int bz=Math.max(z0,minZ);bz<=Math.min(z1,minZ+15);bz++){
            int ci=(bx-minX)*16+(bz-minZ);
            if(!land[ci]||(prot!=null&&prot[ci]))continue;
            int topHere=surf[ci]-8;
            for(int by=Math.max(y0,MY+4);
                    by<=Math.min(y1,XY-8);by++){
                if(by>topHere)continue;
                double dx=(bx+0.5-cx)/rx;
                double dy=(by+0.5-cy)/ry;
                double dz=(bz+0.5-cz)/rz;
                if(dx*dx+dy*dy+dz*dz>1.0)continue;
                pos.set(bx,by,bz);
                BlockState cur=region.getBlockState(pos);
                if(!isCaveRock(cur))continue;
                // Ceiling guard: solid rock must remain
                // above, else we would punch the surface.
                pos.set(bx,(int)Math.min(XY-4,
                    by+rr+5),bz);
                if(!isCaveRock(region.getBlockState(pos)))
                    continue;
                pos.set(bx,by,bz);
                region.setBlock(pos,AIR,2);
                n++;
                // Simple dressing: convert the floor block.
                pos.set(bx,by-1,bz);
                BlockState fl=region.getBlockState(pos);
                if(isCaveRock(fl)){
                    double h=hash3(bx,by-1,bz);
                    if(by>20){
                        if(h<0.13)
                            region.setBlock(pos,
                                Blocks.MOSS_BLOCK
                                    .defaultBlockState(),2);
                        else if(h<0.20)
                            region.setBlock(pos,
                                Blocks.DRIPSTONE_BLOCK
                                    .defaultBlockState(),2);
                    }else if(h<0.10){
                        region.setBlock(pos,
                            Blocks.DRIPSTONE_BLOCK
                                .defaultBlockState(),2);
                    }}}}
        return n;}
    @Override public void buildSurface(WorldGenRegion a,
        StructureManager b,RandomState c,
        ChunkAccess d){}
    @Override public void spawnOriginalMobs(
        WorldGenRegion a){}

    // ── FILL FROM NOISE ───────────────────────────────────────
    @Override
    public CompletableFuture<ChunkAccess> fillFromNoise(
            java.util.concurrent.Executor ex,Blender bl,
            RandomState rs,StructureManager sm,
            ChunkAccess ch){
        return CompletableFuture.supplyAsync(()->{
            int cx=ch.getPos().x,cz=ch.getPos().z;
            long k=ck(cx,cz);
            int presence=getChunkPresence(ch);
            if(presence>=PRESENCE_DECORATED){
                strChunks.put(k,true);
                terrChunks.put(k,true);
                assignBiomes(ch);return ch;}
            if(presence>=PRESENCE_TERRAIN){
                terrChunks.put(k,true);
                assignBiomes(ch);return ch;}
            if(terrChunks.containsKey(k)){
                assignBiomes(ch);return ch;}
            // COLD-START PIPELINE: kick data downloads THE MOMENT
            // terrain generation starts, not when decoration
            // discovers missing tiles minutes later. Terrain gen
            // is the prefetch window — generating and downloading
            // run simultaneously instead of back-to-back.
            // Area-deduped (one trigger per 0.01-deg tile ≈ 41
            // chunks); warm start = mem/disk hit = no-op.
            prefetchForChunk(cx,cz);
            // ELEVATION READINESS GATE (NW23): prefetch only
            // STARTS the height-tile downloads. Building now
            // anyway is how first-burst chunks fossilised on
            // fallback heights (a tile that misses the 3 s
            // getTile window silently demotes the chunk to
            // the parent/bathymetry ladder). Wait — bounded,
            // on this worker thread — until the terrain
            // tiles covering this chunk are actually resident.
            // Warm areas pay nothing (memory hits). If the
            // deadline expires we still generate (never hang
            // worldgen), but the chunk is named in the log so
            // a bad-looking chunk can be convicted from the
            // log instead of guessed at.
            try{
                var dw=getDf();
                if(dw!=null&&dw.isProjectionLoaded()){
                    int notReady=dw.awaitTilesForChunk(
                        ch.getPos().getMinBlockX(),
                        ch.getPos().getMinBlockZ(),15000L);
                    if(notReady>0
                            &&elevWaitDbg.getAndIncrement()<50)
                        LOGGER.warn("ELEV NOT READY [{},{}]: "
                            +"{} terrain tile(s) still missing "
                            +"after 15s — generating with "
                            +"fallback heights; if this chunk "
                            +"looks wrong, delete it and let it "
                            +"regenerate",cx,cz,notReady);}
            }catch(Exception ignored){}
            generateTerrain(ch);
            assignBiomes(ch);
            markTerrainPlaced(ch);
            evict(cx,cz);
            return ch;},ex);}

    // ── GENERATION-TIME PREFETCH ──────────────────────────────
    /** 0.01-deg areas whose data prefetch already fired. Bounded:
     *  cleared when it grows past 4096 entries (an area re-fire
     *  is a cheap cache no-op anyway). */
    private final Set<Long> prefetchedAreas =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void prefetchForChunk(int cx,int cz){
        try{
            var d=getDf();
            if(d==null||!d.isProjectionLoaded())return;
            double[] g=d.toGeo((cx<<4)+8,(cz<<4)+8);
            if(g==null||Double.isNaN(g[0]))return;
            // LOADING-SCREEN FIX: don't warm 6 data sources
            // for open-Atlantic spawn chunks (projection
            // origin). Nothing to fetch there at any year.
            if(isDeepOcean(g[1],g[1],g[0],g[0]))return;
            long area=(((long)Math.floor(g[1]/0.01))<<32)
                |(((long)Math.floor(g[0]/0.01))&0xFFFFFFFFL);
            if(!prefetchedAreas.add(area))return;
            if(prefetchedAreas.size()>4096)
                prefetchedAreas.clear();
            // Already on a worker thread; prefetches are
            // fire-and-forget submits to each index's dl-pool.
            warmDestination(g[1],g[0]);
        }catch(Exception ignored){}}

    // ── LOADING-SCREEN FIX: deep-ocean detection ─────────────
    private final java.util.concurrent.atomic.AtomicInteger
        oceanFastLogged=
            new java.util.concurrent.atomic.AtomicInteger();
    /** True when every sampled corner+centre of the bbox is far
     *  below sea level (<-30m). Elevation comes from the same
     *  cache the terrain pass just filled, so this costs no
     *  network. -30m keeps every coastal, lake and shallow
     *  chunk on the normal path (Netherlands at -6m is safe). */
    private boolean isDeepOcean(double mnLa,double mxLa,
            double mnLo,double mxLo){
        try{
            var d=getDf();
            if(d==null)return false;
            double[][] pts={
                {mnLa,mnLo},{mnLa,mxLo},
                {mxLa,mnLo},{mxLa,mxLo},
                {(mnLa+mxLa)/2,(mnLo+mxLo)/2}};
            for(double[] p:pts)
                if(d.getElevationFast(p[0],p[1])>-30)
                    return false;
            return true;
        }catch(Exception e){return false;}}


    // ── BIOME DECORATION ──────────────────────────────────────
    private record PendingElevationGrid(short[] groundY, short[] waterY, int[] elevCm) {}
    private final ConcurrentHashMap<Long, PendingElevationGrid> pendingElevations =
        new ConcurrentHashMap<>();

    @Override
    public void applyBiomeDecoration(WorldGenLevel lvl,
            ChunkAccess ch,StructureManager sm){
        resolveConfig();
        int cx=ch.getPos().x,cz=ch.getPos().z;
        long k=ck(cx,cz);
        PendingElevationGrid pendElev = pendingElevations.remove(k);
        if (pendElev != null) {
            net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex
                .recordChunkElevation(lvl.getLevel(), ch.getPos(),
                    pendElev.groundY(), pendElev.waterY(), pendElev.elevCm());
        }
        retryWaterIfNeeded(lvl,ch);
        boolean markCurrentYear=false;

        if(isDecorationPlaced(ch)){
            List<OhmStructureIndex.OhmStructure>
                upcoming=upcomingCache.getOrDefault(
                    k,List.of());
            placeVegetationOwned(lvl,ch,
                upcoming,List.of());
            return;}
        evict(cx,cz);
        if(worldConfig.cleanupArtifacts
                &&getChunkPresence(ch)
                <PRESENCE_DECORATED)
            cleanArtifacts(ch);
        if(!worldConfig.hasAnyStructures()){
            markDecorationPlaced(ch);
            placeVegetationOwned(lvl,ch,
                List.of(),List.of());
            markChunkCurrentYear(ch);
            return;}
        try{
            double[] gc=getDf().toGeo(
                ch.getPos().getMinBlockX()+8,
                ch.getPos().getMinBlockZ()+8);
            if(gc==null||Double.isNaN(gc[0])
                    ||Double.isNaN(gc[1])){
                markDecorationPlaced(ch);
                placeVegetationOwned(lvl,ch,
                    List.of(),List.of());
                markChunkCurrentYear(ch);
                return;}
            double cLon=gc[0],cLat=gc[1];
            double mnLa=cLat,mxLa=cLat,
                   mnLo=cLon,mxLo=cLon;
            for(double[] g:new double[][]{
                getDf().toGeo(
                    ch.getPos().getMinBlockX(),
                    ch.getPos().getMinBlockZ()),
                getDf().toGeo(
                    ch.getPos().getMinBlockX()+15,
                    ch.getPos().getMinBlockZ()),
                getDf().toGeo(
                    ch.getPos().getMinBlockX(),
                    ch.getPos().getMinBlockZ()+15),
                getDf().toGeo(
                    ch.getPos().getMinBlockX()+15,
                    ch.getPos().getMinBlockZ()+15)})
                if(g!=null&&!Double.isNaN(g[0])
                        &&!Double.isNaN(g[1])){
                    mnLa=Math.min(mnLa,g[1]);
                    mxLa=Math.max(mxLa,g[1]);
                    mnLo=Math.min(mnLo,g[0]);
                    mxLo=Math.max(mxLo,g[0]);}
            // LOADING-SCREEN FIX: deep-ocean fast path. World
            // spawn is the projection origin (open Atlantic,
            // -4835m); run 13's loading screen spent ~50s
            // asking OSM/OHM/WorldCover about 441 chunks of
            // open water. If every sample is deep ocean there
            // are no structures/vegetation at ANY year: mark
            // decorated and return without touching a single
            // data source. Elevation is already cached from
            // the terrain pass, so this is pure math. -30m
            // spares all coastal/shallow chunks.
            if(isDeepOcean(mnLa,mxLa,mnLo,mxLo)){
                if(oceanFastLogged.getAndIncrement()<10)
                    LOGGER.info("OCEAN FASTPATH [{},{}]: "
                        +"deep ocean chunk, all data "
                        +"sources skipped",cx,cz);
                markDecorationPlaced(ch);
                markChunkCurrentYear(ch);
                return;}
            List<OsmStructureIndex.OsmStructure> all=
                new ArrayList<>();
            List<OhmStructureIndex.OhmStructure>
                upcoming=new ArrayList<>();
            boolean retry=false;
            // [TerraStruct] per-source counts for the log
            int osmN=0, vidaN=0, msftN=0;
            // FAST-TELEPORT FIX: short bounded wait instead of
            // 8s/source. Miss -> appetizer + async retry; the
            // chunk reaches FULL immediately and the swap
            // machinery upgrades it when downloads land.
            if(worldConfig.timeEnabled){
                var merged=getHistoricalManager()
                    .getStructuresForChunk(
                        mnLa,mxLa,mnLo,mxLo,
                        GEN_STRUCT_WAIT_MS);
                if(merged==null){
                    retry=true;
                    LOGGER.debug(
                        "Historical timeout [{},{}]",
                        cx,cz);
                }else{
                    all.addAll(merged.visible);
                    upcoming.addAll(merged.upcoming);
                    upcomingCache.put(k,upcoming);}
            }else{
                String src=activeSource;
                if("osm".equals(src)
                        ||"both".equals(src))try{
                    var idx=getStructureIndex();
                    var os=idx
                        .getStructuresForChunkBlocking(
                            mnLa,mxLa,mnLo,mxLo,
                            worldConfig,
                            GEN_STRUCT_WAIT_MS);
                    if(os!=null&&!os.isEmpty())
                        all.addAll(os);
                    else if(os==null){
                        retry=true;
                        LOGGER.debug(
                            "OSM timeout [{},{}]",
                            cx,cz);}
                    else if(!idx.areTilesLoaded(
                            mnLa,mxLa,mnLo,mxLo))
                        retry=true;
                }catch(Exception e){
                    LOGGER.debug("OSM [{},{}]: {}",
                        cx,cz,e.getMessage());
                    retry=true;}
                osmN=all.size();
                // ── TIER 3: VIDA (Google/MS/OSM open buildings) ──
                // Runs after OSM, before Microsoft. Gap-fill only:
                // anything overlapping an OSM footprint is dropped.
                List<SourceCooperativeIndex.VidaBuilding>
                    vidaAccepted=new ArrayList<>();
                if(("vida".equals(src)
                        ||"both".equals(src))
                        &&worldConfig.vidaBuildings)
                    try{
                        var vi=getVidaIndex();
                        var vb=vi
                            .getBuildingsForChunkBlocking(
                                mnLa,mxLa,mnLo,mxLo,
                                GEN_STRUCT_WAIT_MS,
                                null);
                        if(vb==null)
                            retry=true;   // shard still downloading
                        else{
                            var vPrints=new ArrayList<
                                FootprintAlignment.Print>(vb.size());
                            for(var b:vb)
                                vPrints.add(FootprintAlignment.Print.of(b));
                            var vShift=SourceAlignment.shiftFor(
                                "vida",(mnLa+mxLa)/2,(mnLo+mxLo)/2,
                                vPrints,all);
                            for(var raw:vb){
                            var b=raw.shifted(vShift.dLat,vShift.dLon);
                            if(getStructureIndex().reserved(b))continue;
                            if(SourceCooperativeIndex
                                    .overlapsExisting(b,all))
                                continue;
                            if(FootprintAlignment.sitsOnRoad(
                                    FootprintAlignment.Print.of(b),all))
                                continue;
                            vidaAccepted.add(b);
                            all.add(b.toOsmStructure());}}
                    }catch(Exception e){
                        LOGGER.debug("VIDA [{},{}]: {}",
                            cx,cz,e.getMessage());}
                vidaN=vidaAccepted.size();
                if(("overture".equals(src)
                        ||"both".equals(src))
                        &&worldConfig.overtureBuildings)
                    try{
                        var ov=getMicrosoftIndex();
                        if(ov.isEnabled()){
                            var ob=ov
                                .getBuildingsForChunkBlocking(
                                    mnLa,mxLa,mnLo,mxLo,
                                    GEN_STRUCT_WAIT_MS);
                            if(ob!=null&&!ob.isEmpty()){
                                List<OsmStructureIndex
                                    .OsmStructure> blk=
                                    new ArrayList<>();
                                if("both".equals(src)){
                                    for(var s:all)
                                        // Built OSM geometry of any
                                        // kind, not buildings only:
                                        // see isBuiltStructure.
                                        if(SourceCooperativeIndex
                                                .isBuiltStructure(s)
                                            ||s.type==
                                            OsmStructureIndex
                                            .StructureType
                                            .BRIDGE)
                                            blk.add(s);
                                }else try{
                                    var oc=
                                        getStructureIndex()
                                        .getStructuresForChunkBlocking(
                                            mnLa,mxLa,
                                            mnLo,mxLo,
                                            worldConfig,
                                            GEN_STRUCT_WAIT_MS);
                                    if(oc!=null)
                                        for(var s:oc)
                                            if(SourceCooperativeIndex
                                                    .isBuiltStructure(s)
                                                ||s.type==
                                                OsmStructureIndex
                                                .StructureType
                                                .BRIDGE)
                                                blk.add(s);
                                }catch(Exception e){
                                    LOGGER.debug(
                                        "OSM blk [{},{}]"
                                        +": {}",
                                        cx,cz,
                                        e.getMessage());}
                                var mPrints=new ArrayList<
                                    FootprintAlignment.Print>(ob.size());
                                for(var b:ob)
                                    mPrints.add(
                                        FootprintAlignment.Print.of(b));
                                var mShift=SourceAlignment.shiftFor(
                                    "overture",(mnLa+mxLa)/2,
                                    (mnLo+mxLo)/2,mPrints,all);
                                for(var raw:ob){
                                    var b=raw.shifted(
                                        mShift.dLat,mShift.dLon);
                                        if(getStructureIndex().reserved(b))continue;
                                    if(!blk.isEmpty()
                                            &&overlaps(
                                                b,blk))
                                        continue;
                                    // Microsoft is the lowest tier:
                                    // also yield to VIDA placements.
                                    if(SourceCooperativeIndex
                                            .overlapsVida(
                                                b,vidaAccepted))
                                        continue;
                                    if(FootprintAlignment.sitsOnRoad(
                                            FootprintAlignment.Print.of(b),
                                            all))
                                        continue;
                                    all.add(
                                        b.toOsmStructure());}
                            }else if(!ov.areTilesLoaded(
                                    mnLa,mxLa,mnLo,mxLo))
                                retry=true;}
                    }catch(Exception e){
                        LOGGER.debug(
                            "Overture [{},{}]: {}",
                            cx,cz,e.getMessage());
                        retry=true;}
                msftN=all.size()-osmN-vidaN;
            }
            // ── APPETIZER (generation path — fast-teleport fix)
            // Main sources missed the short budget: plate any
            // resident Overture data NOW so the chunk generates
            // with buildings/roads instead of bare, and mark it
            // provisional; the async retry above still runs and
            // the swap upgrades to the main course on arrival.
            if(retry&&all.isEmpty()&&APPETIZER_SERVING){
                try{
                    var ovOsm=net.buildtheearth.terraplusplus
                        .generator.osm.OvertureOsmIndex
                        .getInstance().getStructuresForArea(
                            mnLa,mxLa,mnLo,mxLo,
                            GEN_APPETIZER_WAIT_MS);
                    if(ovOsm!=null&&!studioPatch.empty())ovOsm=ovOsm.stream().filter(candidateWay->!getStructureIndex().reservedFallback(candidateWay)).toList();
                    if(ovOsm!=null&&!ovOsm.isEmpty()){
                        int yr=TerraTimeManager
                            .getCurrentYear();
                        for(var s:ovOsm)
                            if(!worldConfig.timeEnabled
                                    ||HistoricalDateParser
                                        .isVisibleAt(
                                            s.startYear,
                                            s.endYear,yr,true))
                                all.add(s);
                        if(!all.isEmpty())
                            net.buildtheearth.terraplusplus
                                .generator.historical
                                .ProvisionalServing.markServed(
                                    cx,cz,
                                    (mnLa+mxLa)/2,
                                    (mnLo+mxLo)/2,all.size());
                    }
                }catch(Exception e){
                    LOGGER.debug(
                        "gen appetizer [{},{}]: {}",
                        cx,cz,e.getMessage());}
            }else if(retry&&!all.isEmpty()&&APPETIZER_SERVING
                    &&!getStructureIndex().areTilesLoaded(
                        mnLa,mxLa,mnLo,mxLo)){
                net.buildtheearth.terraplusplus
                    .generator.historical
                    .ProvisionalServing.markServed(
                        cx,cz,
                        (mnLa+mxLa)/2,
                        (mnLo+mxLo)/2,all.size());
            }
            if(!all.isEmpty()){
                all = deduplicateStructures(all);
                // ── NOTEBOOK ON FIRST BUILD (bug found in newworld6) ──
                // Chunks built by ordinary exploration were stamped with the
                // current year but never recorded which blocks they placed:
                // only the REFRESH path captured ownership. A world explored
                // at 1900 therefore had 604 stamped chunks and 0 notebook
                // entries, so the next jump could remove nothing and would
                // have built 1950 on top of 1900. Capture here too.
                List<GeneratedBlockOwnershipIndex.OwnedBlock> genOwned;
                boolean success;
                getStructureGenerator().beginOwnershipCapture();
                try{
                    success=getStructureGenerator()
                        .generateStructuresFromList(lvl,ch,all);
                }finally{
                    genOwned=getStructureGenerator()
                        .endOwnershipCapture();
                }
                if(success){
                    // The commit needs the overworld ServerLevel, while the
                    // placement above runs on a WorldGenLevel.
                    var ownerServer=ServerLifecycleHooks
                        .getCurrentServer();
                    var ownerLevel=ownerServer!=null
                        ? ownerServer.overworld() : null;
                    if(ownerLevel!=null){
                        if(!GeneratedBlockOwnershipIndex
                                .merge(ownerLevel,ch.getPos(),genOwned))
                            LOGGER.warn("Ownership commit failed on first "
                                +"build [{},{}]: a later jump cannot clear "
                                +"this chunk",cx,cz);
                    }else{
                        // Worker thread: queue it, never drop it. Committing
                        // from here is what silently lost the notebook for
                        // 360 chunks in newworld7.
                        GeneratedBlockOwnershipIndex.commitLater(
                            cx,cz,genOwned);
                    }
                    placementDuplicateTest(ch.getPos(), all);
                    markDecorationPlaced(ch);
                    // Never stamp the durable current-year ledger while OSM/OHM
                    // is still pending (retry == true): otherwise a cold-start
                    // appetizer chunk looks permanently up-to-date on reload.
                    markCurrentYear=!retry;
                    LOGGER.info(
                        "[TerraStruct] PLACED chunk "
                        +"[{},{}] osm={} vida={} "
                        +"microsoft={} structures={}",
                        cx,cz,osmN,vidaN,msftN,
                        all.size());
                }else{
                    LOGGER.debug(
                        "Placement failed [{},{}]",
                        cx,cz);
                    retry=true;}
            }else if(!retry){
                markDecorationPlaced(ch);
                markCurrentYear=true;}
            if(retry)try{
                getAsyncManager().queueRetry(
                    cLat,cLon,cx,cz);
            }catch(Exception e){
                LOGGER.debug("Async [{},{}]: {}",
                    cx,cz,e.getMessage());}
        }catch(Exception e){
            // A failed chunk must NEVER be marked
            // decorated: that buries the hole forever
            // (nothing ever retries it). Queue an async
            // retry instead so the chunk can heal.
            LOGGER.error("Struct [{},{}]: {}",
                cx,cz,e.getMessage());
            try{
                double[] gc2=getDf().toGeo(
                    ch.getPos().getMinBlockX()+8,
                    ch.getPos().getMinBlockZ()+8);
                if(gc2!=null)
                    getAsyncManager().queueRetry(
                        gc2[1],gc2[0],cx,cz);
            }catch(Exception ignored){}}
        List<OhmStructureIndex.OhmStructure> upcoming=
            upcomingCache.getOrDefault(k,List.of());
        placeVegetationOwned(lvl,ch,upcoming,
            List.of());
        if(markCurrentYear)
            markChunkCurrentYear(ch);}

    // ── OVERLAP HELPERS ───────────────────────────────────────
    private static boolean overlaps(
            MicrosoftIndex.MicrosoftBuilding m,
            List<OsmStructureIndex.OsmStructure> blk){
        for(var o:blk){
            if(o.tunnel||o.underground)
                continue;
            if(o.nodes==null||o.nodes.length<2)
                continue;
            if(SourceCooperativeIndex
                    .isBuiltStructure(o)
                    &&o.isArea&&o.nodes.length>=3){
                double[][] p=toPoly(o.nodes);
                if(pip(m.centerLat,m.centerLon,p))
                    return true;
                for(double[] pt:m.polygon)
                    if(pip(pt[0],pt[1],p))return true;
                double cl=0,cn=0;
                for(var n:o.nodes){
                    cl+=n.lat;cn+=n.lon;}
                cl/=o.nodes.length;
                cn/=o.nodes.length;
                if(pip(cl,cn,m.polygon))return true;
                // Near-miss: ML footprints (Microsoft/Google) sit a few metres
                // off the hand-mapped OSM position, so they do not overlap and
                // used to be placed as a duplicate beside the real building.
                if(FootprintAlignment.isSameBuilding(
                        FootprintAlignment.Print.of(m),
                        FootprintAlignment.Print.of(o)))
                    return true;
                // STRICT: OSM outranks Microsoft, so ANY shared area removes
                // the Microsoft footprint, even for a different building.
                var mn=new OsmStructureIndex.OsmNode[m.polygon.length];
                for(int i=0;i<m.polygon.length;i++)
                    mn[i]=new OsmStructureIndex.OsmNode(
                        m.polygon[i][0],m.polygon[i][1]);
                if(FootprintAlignment.footprintsIntersect(
                        mn,m.minLat,m.maxLat,m.minLon,m.maxLon,
                        o.nodes,o.minLat,o.maxLat,o.minLon,o.maxLon))
                    return true;
            }else if(o.type==OsmStructureIndex
                    .StructureType.BRIDGE){
                double t=0.00009;
                if(pnl(m.centerLat,m.centerLon,
                        o.nodes,t))return true;
                for(double[] pt:m.polygon)
                    if(pnl(pt[0],pt[1],o.nodes,t))
                        return true;}}
        return false;}
    private static boolean pnl(double la,double lo,
            OsmStructureIndex.OsmNode[] n,double t){
        for(int i=0;i<n.length-1;i++)
            if(OsmStructureIndex.OsmStructure
                    .ptSegDist(la,lo,
                        n[i].lat,n[i].lon,
                        n[i+1].lat,n[i+1].lon)<t)
                return true;
        return false;}
    private static double[][] toPoly(
            OsmStructureIndex.OsmNode[] n){
        double[][] p=new double[n.length][2];
        for(int i=0;i<n.length;i++){
            p[i][0]=n[i].lat;p[i][1]=n[i].lon;}
        return p;}
    private static boolean pip(double la,double lo,
            double[][] p){
        boolean in=false;
        for(int i=0,j=p.length-1;i<p.length;j=i++)
            if(((p[i][0]>la)!=(p[j][0]>la))
                &&(lo<(p[j][1]-p[i][1])*(la-p[i][0])
                /(p[j][0]-p[i][0])+p[i][1]))in=!in;
        return in;}

    // ── WORLDCOVER VEGETATION ─────────────────────────────────
    // No road placement — roads handled in pass 2
    // Only skips vegetation at visible structure footprints
    /**
     * Plant the chunk's vegetation AND record what it placed.
     *
     * The planters used to write with a raw level.setBlock(), so no notebook
     * ever listed a tree or a tuft of grass and no jump could remove them
     * (measured in newworld10: 275 plants owned, 40,052 standing unowned).
     * Now every plant lands in the ownership capture of the chunk.
     */
    private void placeVegetationOwned(WorldGenLevel lvl, ChunkAccess ch,
            List<OhmStructureIndex.OhmStructure> upcoming,
            List<OsmStructureIndex.OsmStructure> visible) {
        var sg = getStructureGenerator();
        boolean opened = sg != null && !sg.isCapturingOwnership();
        List<GeneratedBlockOwnershipIndex.OwnedBlock> owned = List.of();
        if (opened) sg.beginOwnershipCapture();
        try {
            placeWorldCoverVegetation(lvl, ch, upcoming, visible);
        } finally {
            if (opened) owned = sg.endOwnershipCapture();
        }
        if (opened && !owned.isEmpty())
            commitVegetationOwnership(ch, owned);
    }

    /** Persist plant ownership: on the server thread, or queued from a worker. */
    private void commitVegetationOwnership(ChunkAccess ch,
            List<GeneratedBlockOwnershipIndex.OwnedBlock> owned) {
        try {
            var server = ServerLifecycleHooks.getCurrentServer();
            var level = server != null ? server.overworld() : null;
            if (level != null) {
                if (!GeneratedBlockOwnershipIndex.merge(level, ch.getPos(), owned))
                    LOGGER.warn("Vegetation ownership merge failed [{},{}] - a "
                        + "later jump cannot clear these plants",
                        ch.getPos().x, ch.getPos().z);
            } else {
                GeneratedBlockOwnershipIndex.commitLater(
                    ch.getPos().x, ch.getPos().z, owned);
            }
            LOGGER.debug("VEGETATION_OWNED [{},{}]: {} plant blocks recorded",
                ch.getPos().x, ch.getPos().z, owned.size());
        } catch (Exception e) {
            LOGGER.warn("Vegetation ownership [{},{}]: {}",
                ch.getPos().x, ch.getPos().z, e.getMessage());
        }
    }

    private void placeWorldCoverVegetation(
            WorldGenLevel lvl,ChunkAccess ch,
            List<OhmStructureIndex.OhmStructure> upcoming,
            List<OsmStructureIndex.OsmStructure> visible){
        try{
            var esa=getWorldCover();
            if(!esa.isEnabled())return;
            var d=getDf();
            if(d==null||!d.isProjectionLoaded())return;
            int cmx=ch.getPos().getMinBlockX();
            int cmz=ch.getPos().getMinBlockZ();
            int currentYear=
                TerraTimeManager.getCurrentYear();
            BlockPos.MutableBlockPos pos=
                new BlockPos.MutableBlockPos();

            for(int lx=0;lx<16;lx++)
                for(int lz=0;lz<16;lz++){
                    int bx=cmx+lx,bz=cmz+lz;
                    int sy=ch.getHeight(
                        Heightmap.Types.WORLD_SURFACE,
                        lx,lz);
                    if(sy<=SL||sy>=XY-10)continue;
                    pos.set(bx,sy,bz);
                    BlockState surf=
                        lvl.getBlockState(pos);
                    pos.set(bx,sy+1,bz);
                    boolean aboveAir=
                        lvl.getBlockState(pos).isAir();
                    double[] geo=d.toGeo(bx,bz);
                    if(geo==null)continue;
                    double lon=geo[0],lat=geo[1];
                    if(Double.isNaN(lat)
                            ||Double.isNaN(lon))
                        continue;

                    // Skip vegetation at visible
                    // structure footprints
                    if(!visible.isEmpty()
                            &&isInsideAnyStructure(
                                lat,lon,visible))
                        continue;

                    var wc=esa.getClass(lat,lon);
                    if(wc==EsaWorldCoverIndex
                            .WorldCoverClass.UNKNOWN
                        ||wc==EsaWorldCoverIndex
                            .WorldCoverClass.WATER
                        ||wc==EsaWorldCoverIndex
                            .WorldCoverClass.SNOW_ICE
                        ||wc==EsaWorldCoverIndex
                            .WorldCoverClass.BARE)
                        continue;
                    if(wc==EsaWorldCoverIndex
                            .WorldCoverClass.BUILT_UP){
                        pos.set(bx,sy,bz);
                        surf=lvl.getBlockState(pos);
                        if(isNaturalSurfaceBlock(surf))
                            placeBuiltUpProgression(
                                lvl,ch,pos,bx,bz,sy,
                                lat,lon,currentYear,
                                upcoming,visible);
                        continue;}
                    if(!isPlantable(surf)||!aboveAir)
                        continue;
                    if(wc==EsaWorldCoverIndex
                            .WorldCoverClass.TREE_COVER
                        ||wc==EsaWorldCoverIndex
                            .WorldCoverClass.SHRUBLAND){
                        double fd=
                            HistoricalStructureManager
                            .getForestDensity(lat,lon,
                                upcoming,visible,
                                currentYear);
                        if(fd<=0.0)continue;
                        if(fd<1.0){
                            int bh=TerraDensityFunctions
                                .blockHash(bx,bz);
                            if((bh%100)>=(int)(fd*100))
                                continue;}}
                    double temp=
                        estimateTempFromLat(lat);
                    switch(wc){
                        case TREE_COVER->placeTree(
                            lvl,bx,sy,bz,lat,lon,
                            temp,surf);
                        case SHRUBLAND->placeShrub(
                            lvl,pos,bx,sy,bz,temp);
                        case GRASSLAND->placeGrassVeg(
                            lvl,pos,bx,sy,bz,temp);
                        case CROPLAND->{
                            if(currentYear<-5000)
                                placeGrassVeg(lvl,pos,
                                    bx,sy,bz,temp);
                            else placeCrop(lvl,bx,
                                sy,bz);}
                        case WETLAND->placeWetlandVeg(
                            lvl,pos,bx,sy,bz,temp);
                        case MANGROVES->placeMangrove(
                            lvl,bx,sy,bz);
                        case MOSS_LICHEN->{
                            int h=TerraDensityFunctions
                                .blockHash(bx,bz);
                            if(h%8==0){
                                pos.set(bx,sy+1,bz);
                                if(lvl.getBlockState(
                                        pos).isAir())
                                    lvl.setBlock(pos,
                                        Blocks.MOSS_CARPET
                                        .defaultBlockState(),
                                        3);}}
                        default->{}}}
        }catch(Exception e){
            LOGGER.debug("placeWCV [{},{}]: {}",
                ch.getPos().x,ch.getPos().z,
                e.getMessage());}}
    // ── BUILT_UP HISTORICAL PROGRESSION ──────────────────────
    private void placeBuiltUpProgression(
            WorldGenLevel lvl,ChunkAccess ch,
            BlockPos.MutableBlockPos pos,
            int bx,int bz,int sy,
            double lat,double lon,int currentYear,
            List<OhmStructureIndex.OhmStructure> upcoming,
            List<OsmStructureIndex.OsmStructure> visible){
        BlockState surfCheck=lvl.getBlockState(
            new BlockPos(bx,sy,bz));
        if(!isNaturalSurfaceBlock(surfCheck))return;
        int h=TerraDensityFunctions.blockHash(bx,bz);
        double temp=estimateTempFromLat(lat);
        int devOffset=(h%401)-200;
        int effectiveYear=currentYear-devOffset;

        if(effectiveYear<BUILTUP_DENSE_FOREST_END){
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(cs.is(Blocks.TUFF)
                ||cs.is(Blocks.COARSE_DIRT)
                ||cs.is(Blocks.DIRT_PATH)
                ||cs.is(Blocks.DIRT))
                lvl.setBlock(pos,BUILTUP_GRASS,3);
            double fd=HistoricalStructureManager
                .getForestDensity(lat,lon,upcoming,
                    visible,currentYear);
            if(fd>0.0){
                pos.set(bx,sy+1,bz);
                if(lvl.getBlockState(pos).isAir()
                    &&isPlantable(lvl.getBlockState(
                        new BlockPos(bx,sy,bz))))
                    if(fd>=1.0
                            ||(h%100)<(int)(fd*100))
                        placeTree(lvl,bx,sy,bz,lat,
                            lon,temp,BUILTUP_GRASS);}
            return;}
        if(effectiveYear<BUILTUP_THIN_FOREST_END){
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(cs.is(Blocks.TUFF)
                ||cs.is(Blocks.COARSE_DIRT)
                ||cs.is(Blocks.DIRT_PATH)
                ||cs.is(Blocks.DIRT))
                lvl.setBlock(pos,BUILTUP_GRASS,3);
            double progress=(double)(effectiveYear
                -BUILTUP_DENSE_FOREST_END)
                /(double)(BUILTUP_THIN_FOREST_END
                -BUILTUP_DENSE_FOREST_END);
            double td=(1.0-(progress*0.7))
                *HistoricalStructureManager
                .getForestDensity(lat,lon,upcoming,
                    visible,currentYear);
            pos.set(bx,sy+1,bz);
            if(lvl.getBlockState(pos).isAir()
                &&isPlantable(lvl.getBlockState(
                    new BlockPos(bx,sy,bz)))
                &&td>0.0
                &&(h%100)<(int)(td*100)){
                if(h%9==0)placeTree(lvl,bx,sy,bz,
                    lat,lon,temp,BUILTUP_GRASS);
                else if(h%4==0)lvl.setBlock(pos,
                    Blocks.GRASS.defaultBlockState(),
                    3);}
            return;}
        if(effectiveYear<BUILTUP_SPARSE_TREES_END){
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(cs.is(Blocks.TUFF)
                ||cs.is(Blocks.COARSE_DIRT)
                ||cs.is(Blocks.DIRT_PATH)
                ||cs.is(Blocks.DIRT))
                lvl.setBlock(pos,BUILTUP_GRASS,3);
            double progress=(double)(effectiveYear
                -BUILTUP_THIN_FOREST_END)
                /(double)(BUILTUP_SPARSE_TREES_END
                -BUILTUP_THIN_FOREST_END);
            double td=0.30-(progress*0.25);
            pos.set(bx,sy+1,bz);
            if(lvl.getBlockState(pos).isAir()
                &&isPlantable(lvl.getBlockState(
                    new BlockPos(bx,sy,bz)))){
                if(td>0.0&&h%9==0
                        &&(h%100)<(int)(td*100))
                    placeTree(lvl,bx,sy,bz,lat,lon,
                        temp,BUILTUP_GRASS);
                else if(h%5==0)lvl.setBlock(pos,
                    Blocks.GRASS.defaultBlockState(),
                    3);
                else if(h%20==0)lvl.setBlock(pos,
                    Blocks.DANDELION
                        .defaultBlockState(),3);}
            return;}
        if(effectiveYear<BUILTUP_GRASSLAND_END){
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(cs.is(Blocks.TUFF)
                ||cs.is(Blocks.COARSE_DIRT)
                ||cs.is(Blocks.DIRT_PATH)
                ||cs.is(Blocks.DIRT))
                lvl.setBlock(pos,BUILTUP_GRASS,3);
            double progress=(double)(effectiveYear
                -BUILTUP_SPARSE_TREES_END)
                /(double)(BUILTUP_GRASSLAND_END
                -BUILTUP_SPARSE_TREES_END);
            pos.set(bx,sy+1,bz);
            if(lvl.getBlockState(pos).isAir()
                &&isPlantable(lvl.getBlockState(
                    new BlockPos(bx,sy,bz)))){
                if(progress<0.7&&h%6==0)
                    lvl.setBlock(pos,
                        Blocks.GRASS
                            .defaultBlockState(),3);
                else if(progress<0.5&&h%25==0)
                    lvl.setBlock(pos,
                        Blocks.DANDELION
                            .defaultBlockState(),3);}
            return;}
        if(effectiveYear<BUILTUP_COARSE_DIRT_END){
            double progress=(double)(effectiveYear
                -BUILTUP_GRASSLAND_END)
                /(double)(BUILTUP_COARSE_DIRT_END
                -BUILTUP_GRASSLAND_END);
            BlockState tgt=
                (h%100)<(int)(progress*100)
                ?BUILTUP_COARSE:BUILTUP_GRASS;
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(cs.is(Blocks.TUFF)
                ||cs.is(Blocks.DIRT_PATH)
                ||cs.is(Blocks.DIRT)
                ||cs.is(Blocks.GRASS_BLOCK)
                ||cs.is(Blocks.COARSE_DIRT))
                lvl.setBlock(pos,tgt,3);
            if(tgt==BUILTUP_GRASS&&h%12==0){
                pos.set(bx,sy+1,bz);
                if(lvl.getBlockState(pos).isAir())
                    lvl.setBlock(pos,
                        Blocks.GRASS
                            .defaultBlockState(),3);}
            return;}
        if(effectiveYear<BUILTUP_DIRT_PATH_END){
            double progress=(double)(effectiveYear
                -BUILTUP_COARSE_DIRT_END)
                /(double)(BUILTUP_DIRT_PATH_END
                -BUILTUP_COARSE_DIRT_END);
            BlockState tgt=
                (h%100)<(int)(progress*100)
                ?BUILTUP_DPATH:BUILTUP_COARSE;
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(cs.is(Blocks.TUFF)
                ||cs.is(Blocks.DIRT_PATH)
                ||cs.is(Blocks.DIRT)
                ||cs.is(Blocks.GRASS_BLOCK)
                ||cs.is(Blocks.COARSE_DIRT))
                lvl.setBlock(pos,tgt,3);
            return;}
        if(effectiveYear<BUILTUP_TUFF_START){
            double progress=(double)(effectiveYear
                -BUILTUP_DIRT_PATH_END)
                /(double)(BUILTUP_TUFF_START
                -BUILTUP_DIRT_PATH_END);
            BlockState tgt=
                (h%100)<(int)(progress*100)
                ?BUILTUP_TUFF:BUILTUP_DPATH;
            pos.set(bx,sy,bz);
            BlockState cs=lvl.getBlockState(pos);
            if(!cs.isAir()&&!cs.is(Blocks.WATER))
                lvl.setBlock(pos,tgt,3);
            return;}
        // ERA 8: MODERN 1900+
        // Step 6 (NW(22) evidence: 30% of ALL tops at
        // Yakutsk were flat TUFF): modern built-up ground
        // is a patch mix, not a blanket. Paved patches
        // (55%) become TUFF; open patches — lots, yards,
        // parks inside the 10 m BUILT_UP pixel — keep
        // their natural top. Buildings/roads still draw
        // over everything afterwards.
        if(patchHash(bx,bz)>=55)return;
        pos.set(bx,sy,bz);
        BlockState cs=lvl.getBlockState(pos);
        if(cs.is(Blocks.GRASS_BLOCK)
            ||cs.is(Blocks.DIRT)
            ||cs.is(Blocks.COARSE_DIRT)
            ||cs.is(Blocks.DIRT_PATH)
            ||cs.is(Blocks.SAND)
            ||cs.is(Blocks.GRAVEL))
            lvl.setBlock(pos,BUILTUP_TUFF,3);
        pos.set(bx,sy+1,bz);
        BlockState above=lvl.getBlockState(pos);
        if(above.is(Blocks.GRASS)
            ||above.is(Blocks.TALL_GRASS)
            ||above.is(Blocks.FERN)
            ||above.is(Blocks.DANDELION)
            ||above.is(Blocks.POPPY))
            lvl.setBlock(pos,AIR,3);}

    // ── PLANTABLE / TEMP / SEASIA ─────────────────────────────
    private static boolean isPlantable(BlockState s){
        return s.is(Blocks.GRASS_BLOCK)
            ||s.is(Blocks.DIRT)
            ||s.is(Blocks.COARSE_DIRT)
            ||s.is(Blocks.PODZOL)
            ||s.is(Blocks.MUD)
            ||s.is(Blocks.MUDDY_MANGROVE_ROOTS)
            ||s.is(Blocks.SAND)
            ||s.is(Blocks.RED_SAND);}
    private static double estimateTempFromLat(
            double lat){
        double a=Math.abs(lat);
        if(a<10)return 27;if(a<20)return 25;
        if(a<30)return 20;if(a<40)return 14;
        if(a<50)return 8;if(a<60)return 2;
        if(a<70)return -5;return -15;}
    private static boolean isSEAsiaBamboo(
            double lat,double lon){
        return lon>=95.0&&lon<=140.0
            &&lat>=-10.0&&lat<=25.0;}

    // ── TREE PLACEMENT ────────────────────────────────────────
    private boolean nearMappedCaveMouth(int x,int z,double lat,double lon){
        if(!realCavesEnabled()||!Double.isFinite(lat)||!Double.isFinite(lon))return false;
        var df=getDf();
        if(df==null||!df.isProjectionLoaded())return false;
        double latRange=0.001;
        double lonRange=latRange/Math.max(0.05,Math.cos(Math.toRadians(lat)));
        for(int idx:CaveData.inBox(lat-latRange,lat+latRange,lon-lonRange,lon+lonRange)){
            if(CaveData.isSensitive(idx))continue;
            var projected=df.fromGeo(CaveData.lat(idx),CaveData.lon(idx));
            if(projected==null||!Double.isFinite(projected[0])||!Double.isFinite(projected[1]))continue;
            // Leave room around both columns, including crowns from neighboring chunks.
            if(Math.abs(x-Math.floor(projected[0]))<=8
                &&Math.abs(z-Math.floor(projected[1]))<=8)return true;
        }
        return false;
    }

    private void placeTree(WorldGenLevel lvl,int bx,
            int sy,int bz,double lat,double lon,
            double temp,BlockState surf){
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(h%9!=0)return;
        if((surf.is(Blocks.SAND)
                ||surf.is(Blocks.RED_SAND))
            &&h%25!=0)return;
        if(sy+1>=XY-15)return;
        if(!lvl.getBlockState(
                new BlockPos(bx,sy+1,bz)).isAir())
            return;
        if(nearMappedCaveMouth(bx,bz,lat,lon))return;
        if(isSEAsiaBamboo(lat,lon)&&temp>=22.0)
            placeBamboo(lvl,bx,sy,bz,h);
        else if(temp<0.0)
            placeSpruceTree(lvl,bx,sy,bz,h);
        else if(temp<5.0){
            if(h%2==0)placeSpruceTree(lvl,bx,sy,bz,h);
            else placePineTree(lvl,bx,sy,bz,h);}
        else if(temp<10.0){
            if(h%3==0)placeBirchTree(lvl,bx,sy,bz,h);
            else placeOakTree(lvl,bx,sy,bz,h);}
        else if(temp<15.0){int v=h%4;
            if(v==0)placeDarkOakTree(lvl,bx,sy,bz,h);
            else if(v==1)
                placeBirchTree(lvl,bx,sy,bz,h);
            else placeOakTree(lvl,bx,sy,bz,h);}
        else if(temp<22.0){
            if(h%3==0)
                placeAcaciaTree(lvl,bx,sy,bz,h);
            else placeOakTree(lvl,bx,sy,bz,h);}
        else{
            if(h%5==0)placeLargeJungleTree(
                lvl,bx,sy,bz,h);
            else placeSmallJungleTree(
                lvl,bx,sy,bz,h);}}
    private void placeOakTree(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        int ht=6+(h%3);
        for(int y=1;y<=ht;y++)placeLog(lvl,x,sy+y,z,
            Blocks.OAK_LOG.defaultBlockState());
        int ls=sy+ht-1;
        placeLeafLayer(lvl,x,ls+2,z,
            Blocks.OAK_LEAVES,2);
        placeLeafLayer(lvl,x,ls+1,z,
            Blocks.OAK_LEAVES,2);
        placeLeafLayer(lvl,x,ls,z,
            Blocks.OAK_LEAVES,3);
        placeLeafLayer(lvl,x,ls-1,z,
            Blocks.OAK_LEAVES,3);}
    private void placeBirchTree(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        int ht=5+(h%3);
        for(int y=1;y<=ht;y++)placeLog(lvl,x,sy+y,z,
            Blocks.BIRCH_LOG.defaultBlockState());
        int ls=sy+ht-1;
        placeLeafLayer(lvl,x,ls+2,z,
            Blocks.BIRCH_LEAVES,1);
        placeLeafLayer(lvl,x,ls+1,z,
            Blocks.BIRCH_LEAVES,2);
        placeLeafLayer(lvl,x,ls,z,
            Blocks.BIRCH_LEAVES,2);
        placeLeafLayer(lvl,x,ls-1,z,
            Blocks.BIRCH_LEAVES,2);}
    private void placeSpruceTree(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        int ht=6+(h%5);
        for(int y=1;y<=ht;y++)placeLog(lvl,x,sy+y,z,
            Blocks.SPRUCE_LOG.defaultBlockState());
        for(int y=ht+1;y>=ht-4;y--){
            int dist=ht+1-y;
            placeLeafLayer(lvl,x,sy+y,z,
                Blocks.SPRUCE_LEAVES,
                Math.min(dist,3));}}
    private void placePineTree(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        int ht=8+(h%4);
        for(int y=1;y<=ht;y++)placeLog(lvl,x,sy+y,z,
            Blocks.SPRUCE_LOG.defaultBlockState());
        for(int y=ht+1;y>=ht-3;y--){
            int dist=ht+1-y;
            placeLeafLayer(lvl,x,sy+y,z,
                Blocks.SPRUCE_LEAVES,
                Math.min(dist,2));}
        int lb=sy+ht/2;
        for(int y=lb;y<sy+ht-3;y+=2)
            placeLeafLayer(lvl,x,y,z,
                Blocks.SPRUCE_LEAVES,1);}
    private void placeDarkOakTree(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        int ht=6+(h%2);
        for(int y=1;y<=ht;y++){
            placeLog(lvl,x,sy+y,z,
                Blocks.DARK_OAK_LOG
                    .defaultBlockState());
            placeLog(lvl,x+1,sy+y,z,
                Blocks.DARK_OAK_LOG
                    .defaultBlockState());
            placeLog(lvl,x,sy+y,z+1,
                Blocks.DARK_OAK_LOG
                    .defaultBlockState());
            placeLog(lvl,x+1,sy+y,z+1,
                Blocks.DARK_OAK_LOG
                    .defaultBlockState());}
        int ly=sy+ht;
        placeLeafLayer(lvl,x,ly+2,z,
            Blocks.DARK_OAK_LEAVES,2);
        placeLeafLayer(lvl,x,ly+1,z,
            Blocks.DARK_OAK_LEAVES,3);
        placeLeafLayer(lvl,x,ly,z,
            Blocks.DARK_OAK_LEAVES,3);
        placeLeafLayer(lvl,x,ly-1,z,
            Blocks.DARK_OAK_LEAVES,2);}
    private void placeAcaciaTree(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        int ht=5+(h%3);
        for(int y=1;y<ht;y++)placeLog(lvl,x,sy+y,z,
            Blocks.ACACIA_LOG.defaultBlockState());
        int bd=h%4;
        int bx2=x+(bd<2?1:-1);
        int bz2=z+(bd%2==0?1:-1);
        placeLog(lvl,bx2,sy+ht,bz2,
            Blocks.ACACIA_LOG.defaultBlockState());
        int ly=sy+ht;
        placeLeafLayer(lvl,bx2,ly+1,bz2,
            Blocks.ACACIA_LEAVES,2);
        placeLeafLayer(lvl,bx2,ly,bz2,
            Blocks.ACACIA_LEAVES,3);
        int bx3=x+(bd<2?-1:1);
        placeLog(lvl,bx3,sy+ht-1,z,
            Blocks.ACACIA_LOG.defaultBlockState());
        placeLeafLayer(lvl,bx3,ly,z,
            Blocks.ACACIA_LEAVES,2);
        placeLeafLayer(lvl,bx3,ly-1,z,
            Blocks.ACACIA_LEAVES,2);}
    private void placeSmallJungleTree(
            WorldGenLevel lvl,int x,int sy,
            int z,int h){
        int ht=6+(h%3);
        for(int y=1;y<=ht;y++)placeLog(lvl,x,sy+y,z,
            Blocks.JUNGLE_LOG.defaultBlockState());
        int ly=sy+ht;
        placeLeafLayer(lvl,x,ly+1,z,
            Blocks.JUNGLE_LEAVES,1);
        placeLeafLayer(lvl,x,ly,z,
            Blocks.JUNGLE_LEAVES,2);
        placeLeafLayer(lvl,x,ly-1,z,
            Blocks.JUNGLE_LEAVES,2);}
    private void placeLargeJungleTree(
            WorldGenLevel lvl,int x,int sy,
            int z,int h){
        int ht=12+(h%9);
        for(int y=1;y<=ht;y++){
            placeLog(lvl,x,sy+y,z,
                Blocks.JUNGLE_LOG.defaultBlockState());
            placeLog(lvl,x+1,sy+y,z,
                Blocks.JUNGLE_LOG.defaultBlockState());
            placeLog(lvl,x,sy+y,z+1,
                Blocks.JUNGLE_LOG.defaultBlockState());
            placeLog(lvl,x+1,sy+y,z+1,
                Blocks.JUNGLE_LOG.defaultBlockState());}
        int ly=sy+ht;
        placeLeafLayer(lvl,x,ly+2,z,
            Blocks.JUNGLE_LEAVES,2);
        placeLeafLayer(lvl,x,ly+1,z,
            Blocks.JUNGLE_LEAVES,4);
        placeLeafLayer(lvl,x,ly,z,
            Blocks.JUNGLE_LEAVES,4);
        placeLeafLayer(lvl,x,ly-1,z,
            Blocks.JUNGLE_LEAVES,4);
        placeLeafLayer(lvl,x,ly-2,z,
            Blocks.JUNGLE_LEAVES,3);
        placeVines(lvl,x,ly,z,4,h);}
    private void placeBamboo(WorldGenLevel lvl,
            int x,int sy,int z,int h){
        if(h%4!=0)return;int ht=8+(h%8);
        BlockPos.MutableBlockPos p=
            new BlockPos.MutableBlockPos();
        int cs=2+(h%3);
        for(int i=0;i<cs;i++){
            int ox=((h>>(i*4))&3)-1;
            int oz=((h>>(i*4+2))&3)-1;
            int bh=Math.max(3,ht-(i*2));
            for(int y=1;y<=bh;y++){
                p.set(x+ox,sy+y,z+oz);
                if(lvl.getBlockState(p).isAir())
                    setPlaced(lvl, p, Blocks.BAMBOO
                            .defaultBlockState());}}}
    private void placeShrub(WorldGenLevel lvl,
            BlockPos.MutableBlockPos pos,int bx,int sy,
            int bz,double temp){
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(h%6!=0)return;
        pos.set(bx,sy+1,bz);
        if(!lvl.getBlockState(pos).isAir())return;
        if(temp>=15.0)setPlaced(lvl, pos, Blocks.DEAD_BUSH.defaultBlockState());
        else if(temp>=5.0){
            if(h%3==0){
                placeLog(lvl,bx,sy+1,bz,
                    Blocks.OAK_LOG.defaultBlockState());
                placeLeafLayer(lvl,bx,sy+2,bz,
                    Blocks.OAK_LEAVES,1);}
            else setPlaced(lvl, pos, Blocks.GRASS.defaultBlockState());}
        else{
            if(h%4==0){
                placeLog(lvl,bx,sy+1,bz,
                    Blocks.SPRUCE_LOG
                        .defaultBlockState());
                placeLeafLayer(lvl,bx,sy+2,bz,
                    Blocks.SPRUCE_LEAVES,1);}
            else setPlaced(lvl, pos, Blocks.LARGE_FERN
                    .defaultBlockState());}}
    private void placeGrassVeg(WorldGenLevel lvl,
            BlockPos.MutableBlockPos pos,int bx,int sy,
            int bz,double temp){
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(h%3!=0)return;
        pos.set(bx,sy+1,bz);
        if(!lvl.getBlockState(pos).isAir())return;
        if(temp<0.0){
            if(h%8==0)setPlaced(lvl, pos, Blocks.FERN.defaultBlockState());}
        else if(temp<10.0){int v=h%8;
            if(v==0)setPlaced(lvl, pos, Blocks.DANDELION.defaultBlockState());
            else if(v==1)setPlaced(lvl, pos, Blocks.POPPY.defaultBlockState());
            else if(v==2)setPlaced(lvl, pos, Blocks.CORNFLOWER.defaultBlockState());
            else if(v==3)setPlaced(lvl, pos, Blocks.AZURE_BLUET.defaultBlockState());
            else if(v==4){
                setPlaced(lvl, pos, Blocks.TALL_GRASS
                    .defaultBlockState().setValue(
                        DoublePlantBlock.HALF,
                        DoubleBlockHalf.LOWER));
                pos.set(bx,sy+2,bz);
                if(lvl.getBlockState(pos).isAir())
                    setPlaced(lvl, pos, Blocks.TALL_GRASS
                        .defaultBlockState().setValue(
                            DoublePlantBlock.HALF,
                            DoubleBlockHalf.UPPER));}
            else setPlaced(lvl, pos, Blocks.GRASS.defaultBlockState());}
        else if(temp<22.0){
            if(h%6==0)setPlaced(lvl, pos, Blocks.GRASS.defaultBlockState());
            else if(h%12==0)setPlaced(lvl, pos, Blocks.DEAD_BUSH.defaultBlockState());}
        else{if(h%5==0)setPlaced(lvl, pos, Blocks.GRASS.defaultBlockState());}}
    private void placeCrop(WorldGenLevel lvl,int bx,
            int sy,int bz){
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(h%4!=0)return;
        BlockPos above=new BlockPos(bx,sy+1,bz);
        BlockPos surfPos=new BlockPos(bx,sy,bz);
        if(!lvl.getBlockState(above).isAir())return;
        if(lvl.getBlockState(surfPos)
                .is(Blocks.GRASS_BLOCK)){
            setPlaced(lvl, surfPos, Blocks.FARMLAND.defaultBlockState());
            setPlaced(lvl, above, Blocks.WHEAT
                .defaultBlockState().setValue(
                    net.minecraft.world.level.block
                        .CropBlock.AGE,h%8));}}
    private void placeWetlandVeg(WorldGenLevel lvl,
            BlockPos.MutableBlockPos pos,int bx,int sy,
            int bz,double temp){
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(h%5!=0)return;
        pos.set(bx,sy+1,bz);
        if(!lvl.getBlockState(pos).isAir())return;
        if(temp>=15.0){
            if(h%3==0){int ht=1+(h%3);
                for(int y=1;y<=ht;y++){
                    pos.set(bx,sy+y,bz);
                    if(lvl.getBlockState(pos).isAir())
                        setPlaced(lvl, pos, Blocks.SUGAR_CANE
                                .defaultBlockState());}}
            else setPlaced(lvl, pos, Blocks.GRASS.defaultBlockState());}
        else{
            if(h%3==0)setPlaced(lvl, pos, Blocks.FERN.defaultBlockState());
            else if(h%3==1){
                setPlaced(lvl, pos, Blocks.TALL_GRASS
                    .defaultBlockState().setValue(
                        DoublePlantBlock.HALF,
                        DoubleBlockHalf.LOWER));
                pos.set(bx,sy+2,bz);
                if(lvl.getBlockState(pos).isAir())
                    setPlaced(lvl, pos, Blocks.TALL_GRASS
                        .defaultBlockState().setValue(
                            DoublePlantBlock.HALF,
                            DoubleBlockHalf.UPPER));}
            else setPlaced(lvl, pos, Blocks.GRASS.defaultBlockState());}}
    private void placeMangrove(WorldGenLevel lvl,
            int bx,int sy,int bz){
        int h=TerraDensityFunctions.blockHash(bx,bz);
        if(h%7!=0)return;
        if(!lvl.getBlockState(
                new BlockPos(bx,sy+1,bz)).isAir())
            return;
        int ht=4+(h%3);
        for(int y=1;y<=ht;y++)placeLog(lvl,bx,sy+y,bz,
            Blocks.MANGROVE_LOG.defaultBlockState());
        placeLeafLayer(lvl,bx,sy+ht+1,bz,
            Blocks.MANGROVE_LEAVES,2);
        placeLeafLayer(lvl,bx,sy+ht,bz,
            Blocks.MANGROVE_LEAVES,3);
        placeLeafLayer(lvl,bx,sy+ht-1,bz,
            Blocks.MANGROVE_LEAVES,2);}
    private void placeLeafLayer(WorldGenLevel lvl,
            int cx,int y,int cz,
            net.minecraft.world.level.block.Block lb,
            int radius){
        if(y>=XY||y<=MY)return;
        BlockPos.MutableBlockPos p=
            new BlockPos.MutableBlockPos();
        BlockState ls=lb.defaultBlockState();
        for(int dx=-radius;dx<=radius;dx++)
            for(int dz=-radius;dz<=radius;dz++){
                if(Math.abs(dx)+Math.abs(dz)
                    >radius+(radius>1?1:0))continue;
                p.set(cx+dx,y,cz+dz);
                BlockState ex=lvl.getBlockState(p);
                if(ex.isAir()||(ex.getBlock()
                        instanceof LeavesBlock))
                    setPlaced(lvl, p,ls);}}
    private void placeLog(WorldGenLevel lvl,int x,
            int y,int z,BlockState log){
        if(y>=XY||y<=MY)return;
        BlockPos p=new BlockPos(x,y,z);
        if(lvl.getBlockState(p).isAir())
            setPlaced(lvl, p,log);}
    private void placeVines(WorldGenLevel lvl,int cx,
            int leafY,int cz,int radius,int h){
        BlockPos.MutableBlockPos p=
            new BlockPos.MutableBlockPos();
        for(int dx=-radius;dx<=radius;dx++)
            for(int dz=-radius;dz<=radius;dz++){
                if(Math.abs(dx)+Math.abs(dz)!=radius)
                    continue;
                int vh=TerraDensityFunctions.blockHash(
                    cx+dx,cz+dz);
                if(vh%3!=0)continue;
                int vl=1+(vh%4);
                for(int vy=0;vy<vl;vy++){
                    p.set(cx+dx,leafY-vy,cz+dz);
                    if(lvl.getBlockState(p).isAir())
                        setPlaced(lvl, p, Blocks.VINE
                                .defaultBlockState());}}}

    // ── ARTIFACT CLEANUP ──────────────────────────────────────
    private void cleanArtifacts(ChunkAccess ch){
        if(getChunkPresence(ch)>=PRESENCE_DECORATED)
            return;
        BlockPos.MutableBlockPos p=
            new BlockPos.MutableBlockPos();
        int cx=ch.getPos().getMinBlockX();
        int cz=ch.getPos().getMinBlockZ();
        int mnB=ch.getMinBuildHeight();
        int mxB=ch.getMaxBuildHeight()-1;
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                int bx=cx+lx,bz=cz+lz,sy;
                try{sy=ch.getHeight(
                    Heightmap.Types.WORLD_SURFACE,
                    lx,lz);
                }catch(Exception e){continue;}
                boolean oc=false;
                for(int y=sy;y<=SL;y++){
                    p.set(bx,y,bz);
                    if(ch.getBlockState(p)
                            .is(Blocks.WATER)){
                        oc=true;break;}}
                if(oc&&sy<=SL-10)continue;
                for(int y=Math.max(mnB,sy-15);
                        y<=Math.min(mxB,sy+20);y++){
                    p.set(bx,y,bz);
                    BlockState s=ch.getBlockState(p);
                    if(s.isAir()||isSafe(s))continue;
                    if(oc){ch.setBlockState(p,
                        y<=sy?GRAVEL:y<=SL?WATER:AIR,
                        false);continue;}
                    if(isLava(s)||isPortal(s)
                            ||isGeode(s)){
                        ch.setBlockState(p,
                            fClean(y,sy),false);
                        continue;}
                    if(s.is(Blocks.DIRT)&&y>=sy){
                        p.set(bx,y+1,bz);
                        if(ch.getBlockState(p).isAir()){
                            p.set(bx,y,bz);
                            ch.setBlockState(p,GRASS,
                                false);}}}}}

    private boolean isSafe(BlockState s){
        return s.is(Blocks.STONE)
            ||s.is(Blocks.DEEPSLATE)
            ||s.is(Blocks.BEDROCK)
            ||s.is(Blocks.DIRT)
            ||s.is(Blocks.GRASS_BLOCK)
            ||s.is(Blocks.GRAVEL)
            ||s.is(Blocks.SAND)
            ||s.is(Blocks.SANDSTONE)
            ||s.is(Blocks.RED_SAND)
            ||s.is(Blocks.RED_SANDSTONE)
            ||s.is(Blocks.CLAY)
            ||s.is(Blocks.SNOW)
            ||s.is(Blocks.SNOW_BLOCK)
            ||s.is(Blocks.PACKED_ICE)
            ||s.is(Blocks.ICE)
            ||s.is(Blocks.COARSE_DIRT)
            ||s.is(Blocks.DIRT_PATH)
            ||s.is(Blocks.WATER)
            ||s.is(Blocks.SEAGRASS)
            ||s.is(Blocks.TALL_SEAGRASS)
            ||s.is(Blocks.KELP)
            ||s.is(Blocks.KELP_PLANT)
            ||s.is(Blocks.BRAIN_CORAL_BLOCK)
            ||s.is(Blocks.TUBE_CORAL_BLOCK)
            ||s.is(Blocks.FIRE_CORAL_BLOCK)
            ||s.is(Blocks.HORN_CORAL_BLOCK)
            ||s.is(Blocks.BUBBLE_CORAL_BLOCK)
            ||s.is(Blocks.BRAIN_CORAL)
            ||s.is(Blocks.TUBE_CORAL)
            ||s.is(Blocks.FIRE_CORAL)
            ||s.is(Blocks.HORN_CORAL)
            ||s.is(Blocks.BUBBLE_CORAL)
            ||s.is(Blocks.TERRACOTTA)
            ||s.is(Blocks.WHITE_TERRACOTTA)
            ||s.is(Blocks.ORANGE_TERRACOTTA)
            ||s.is(Blocks.RED_TERRACOTTA)
            ||s.is(Blocks.YELLOW_TERRACOTTA)
            ||s.is(Blocks.BROWN_TERRACOTTA)
            ||s.is(Blocks.LIGHT_GRAY_TERRACOTTA)
            ||s.is(Blocks.CYAN_TERRACOTTA)
            ||s.is(Blocks.BRICKS)
            ||s.is(Blocks.STONE_BRICKS)
            ||s.is(Blocks.COBBLESTONE)
            ||s.is(Blocks.SMOOTH_STONE)
            ||s.is(Blocks.POLISHED_ANDESITE)
            ||s.is(Blocks.POLISHED_DIORITE)
            ||s.is(Blocks.WHITE_CONCRETE)
            ||s.is(Blocks.LIGHT_GRAY_CONCRETE)
            ||s.is(Blocks.GRAY_CONCRETE)
            ||s.is(Blocks.BLACK_CONCRETE)
            ||s.is(Blocks.BROWN_CONCRETE)
            ||s.is(Blocks.CYAN_CONCRETE)
            ||s.is(Blocks.YELLOW_CONCRETE)
            ||s.is(Blocks.RED_CONCRETE)
            ||s.is(Blocks.ORANGE_CONCRETE)
            ||s.is(Blocks.LIME_CONCRETE)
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
            ||s.is(Blocks.IRON_DOOR)
            ||s.is(Blocks.SPRUCE_DOOR)
            ||s.is(Blocks.RAIL)
            ||s.is(Blocks.IRON_BARS)
            ||s.is(Blocks.SEA_LANTERN)
            ||s.is(Blocks.GLOWSTONE)
            ||s.is(Blocks.LANTERN)
            ||s.is(Blocks.STONE_BRICK_WALL)
            ||s.is(Blocks.COBBLESTONE_WALL)
            ||s.is(Blocks.OAK_FENCE)
            ||s.is(Blocks.GRASS)
            ||s.is(Blocks.DEAD_BUSH)
            ||s.is(Blocks.CACTUS)
            ||s.is(Blocks.FARMLAND)
            ||s.is(Blocks.WHEAT)
            ||s.is(Blocks.OAK_LEAVES)
            ||s.is(Blocks.BIRCH_LEAVES)
            ||s.is(Blocks.SPRUCE_LEAVES)
            ||s.is(Blocks.DANDELION)
            ||s.is(Blocks.POPPY)
            ||s.is(Blocks.CORNFLOWER)
            ||s.is(Blocks.ALLIUM)
            ||s.is(Blocks.AZURE_BLUET);}

    private BlockState fClean(int y,int sy){
        return y>sy?AIR:y==sy?GRASS:y>=sy-3?DIRT
            :y<=0?DEEPSLATE:STONE;}
    private boolean isLava(BlockState s){
        return s.is(Blocks.LAVA)
            ||s.is(Blocks.OBSIDIAN)
            ||s.is(Blocks.MAGMA_BLOCK);}
    private boolean isPortal(BlockState s){
        return s.is(Blocks.CRYING_OBSIDIAN)
            ||s.is(Blocks.NETHERRACK)
            ||s.is(Blocks.NETHER_BRICKS)
            ||s.is(Blocks.NETHER_PORTAL);}
    private boolean isGeode(BlockState s){
        return s.is(Blocks.AMETHYST_BLOCK)
            ||s.is(Blocks.BUDDING_AMETHYST)
            ||s.is(Blocks.CALCITE)
            ||s.is(Blocks.SMOOTH_BASALT)
            ||s.is(Blocks.DRIPSTONE_BLOCK)
            ||s.is(Blocks.POINTED_DRIPSTONE);}

    // ── BIOME ASSIGNMENT ──────────────────────────────────────
    /**
     * Step 4 shore test — single source of truth, shared by
     * assignBiomes (beach biome name) and /terracheck (SHORE
     * verdict): true when (bx,bz) classifies LAND at shore
     * height with sea water within 12 blocks in any of 8
     * directions. classify() alone can never answer this
     * because it never returns COASTLINE.
     */
    public boolean isShoreCellPublic(int bx,int bz){
        try{
            var d=getDf();
            if(d==null||!d.isProjectionLoaded())return false;
            var col=d.classify(bx,bz);
            if(col.type!=TerraDensityFunctions.TerrainType.LAND)
                return false;
            if(col.surfaceY<SL-2||col.surfaceY>SL+8)
                return false;
            // Two probe rings (12 + 28 blocks, 8 directions):
            // wide real sand strips read beach across their
            // whole width, not just at the wet edge (NW15:
            // Juhu sand >12 blocks from water kept "desert").
            int[][] offs={{12,0},{-12,0},{0,12},{0,-12},
                {12,12},{12,-12},{-12,12},{-12,-12},
                {28,0},{-28,0},{0,28},{0,-28},
                {28,28},{28,-28},{-28,28},{-28,-28}};
            for(int[] o:offs){
                var nc=d.classify(bx+o[0],bz+o[1]);
                if(nc.type==TerraDensityFunctions
                        .TerrainType.OCEAN
                    ||nc.type==TerraDensityFunctions
                        .TerrainType.SHALLOW_WATER)
                    return true;}
            return false;
        }catch(Exception e){return false;}}

    // ── CAVES PHASE 1 (2026-11-20) ─────────────────────────
    // Real-geology caves: see CAVES_PHASE1.md. Config kill
    // switch cached once (config may be unreadable very
    // early; default ON).
    private static Boolean cavesCfgCache;
    static boolean realCavesEnabled(){
        if(cavesCfgCache==null){
            boolean v=true;
            try{v=net.buildtheearth.terraplusplus.config
                    .TerraConfig.REAL_CAVES.get();}
            catch(Exception ignored){}
            cavesCfgCache=v;}
        return cavesCfgCache;}

    /** Underground biome for a quart centre: null = keep the
     *  surface biome. Depth-banded like vanilla: shallow lush,
     *  mid dripstone, deep dark below Y -32; nothing within
     *  12 blocks of the surface. */
    private static Holder<Biome> caveBiomeAt(
            TerraBiomeProvider bp,int wy,int depth){
        if(depth<12)return null;
        if(wy<=-32)
            return bp.DEEP_DARK!=null?bp.DEEP_DARK
                :(bp.DRIPSTONE_CAVES!=null?bp.DRIPSTONE_CAVES
                    :bp.LUSH_CAVES);
        if(wy<=20)
            return bp.DRIPSTONE_CAVES!=null
                ?bp.DRIPSTONE_CAVES:bp.LUSH_CAVES;
        return bp.LUSH_CAVES!=null?bp.LUSH_CAVES
            :bp.DRIPSTONE_CAVES;}

    private List<OsmStructureIndex.OsmStructure> biomeAreas(
            TerraDensityFunctions d, int x, int z) {
        double minLat=90,maxLat=-90,minLon=180,maxLon=-180;
        for(int dx:new int[]{0,15}) for(int dz:new int[]{0,15}) {
            var g=d.toGeo(x+dx,z+dz);
            if(g==null||!Double.isFinite(g[0])||!Double.isFinite(g[1]))
                return List.of();
            minLat=Math.min(minLat,g[1]); maxLat=Math.max(maxLat,g[1]);
            minLon=Math.min(minLon,g[0]); maxLon=Math.max(maxLon,g[0]);
        }
        if(maxLon-minLon>180) return List.of();
        return getStructureIndex().getStructuresForChunk(
                minLat,maxLat,minLon,maxLon,getWorldConfig()).stream()
                .filter(s->s.type==OsmStructureIndex.StructureType.BIOME_AREA).toList();
    }

    private static OsmStructureIndex.OsmStructure areaHintAt(
            List<OsmStructureIndex.OsmStructure> areas,
            double lat,double lon,boolean beachAllowed) {
        OsmStructureIndex.OsmStructure best=null;
        int priority=0;
        for(var a:areas) {
            int rank=switch(a.subType) {
                case "glacier" -> 4;
                case "mangrove" -> 3;
                case "wetland" -> 2;
                case "beach" -> beachAllowed?1:0;
                default -> 0;
            };
            if(rank>0 && (rank>priority || (rank==priority && a.osmId<best.osmId))
                    &&a.containsPoint(lat,lon)) {
                best=a; priority=rank;
            }
        }
        return best;
    }

    private BlockState mappedGround(List<OsmStructureIndex.OsmStructure> areas,
            double lat,double lon,int x,int z) {
        var area=areaHintAt(areas,lat,lon,true);
        if(area!=null && "beach".equals(area.subType) && !isShoreCellPublic(x,z))
            return null;
        return biomeAreaSurface(area);
    }

    private static BlockState biomeAreaSurface(OsmStructureIndex.OsmStructure a) {
        if(a==null)return null;
        return switch(a.subType) {
            case "glacier" -> Blocks.SNOW_BLOCK.defaultBlockState();
            case "wetland", "mangrove" -> MUD;
            case "beach" -> switch(a.surface==null?"":a.surface) {
                case "pebblestone", "gravel", "shingle" -> GRAVEL;
                case "rock", "stone", "bare_rock" -> STONE;
                case "mud" -> MUD;
                default -> SAND;
            };
            default -> null;
        };
    }

    private void assignBiomes(ChunkAccess ch){
        try{
            var bp=getTerraBiomes();
            if(bp==null)return;
            var d=getDf();
            if(d==null||!d.isProjectionLoaded())return;
            var esa=getWorldCover();
            int cmx=ch.getPos().getMinBlockX();
            int cmz=ch.getPos().getMinBlockZ();
            boolean dbg=biomeDbg.getAndIncrement()<3;
            // ESA BIOME WAIT (NW23): the biome loop below
            // asks the NON-blocking getClass per quart. On a
            // cold WorldCover tile every answer is UNKNOWN,
            // classification falls back to the climate/soil
            // guess, and the wrong biome is saved forever —
            // NW(23) has a badlands chunk (ROCKY-soil fallback)
            // in the middle of savanna neighbours for exactly
            // this reason. The ESA WAIT in generateTerrain
            // usually warms the tile first, but its 5 s budget
            // can expire mid-fetch; give the in-flight fetch
            // one more bounded chance here, before a single
            // quart is classified. Warm chunks return at once.
            try{
                long bT0=System.currentTimeMillis();
                long bDeadline=bT0+6000L;
                int[][] bPts={{8,8},{0,0},{15,0},{0,15},{15,15}};
                boolean bLoaded=true;
                for(int[] pt:bPts){
                    long rem=bDeadline
                        -System.currentTimeMillis();
                    if(rem<=0){bLoaded=false;break;}
                    double[] g=d.toGeo(cmx+pt[0],cmz+pt[1]);
                    if(g==null||Double.isNaN(g[0])
                        ||Double.isNaN(g[1]))continue;
                    if(esa.getClassBlocking(g[1],g[0],rem)
                        ==EsaWorldCoverIndex
                            .WorldCoverClass.UNKNOWN)
                        bLoaded=false;}
                long bWaited=System.currentTimeMillis()-bT0;
                if((bWaited>100||!bLoaded)
                    &&esaBiomeWaitDbg.getAndIncrement()<50)
                    LOGGER.info("ESA BIOME WAIT [{},{}]: "
                        +"waited={}ms loaded={} (no fallback "
                        +"biome fossil)",ch.getPos().x,
                        ch.getPos().z,bWaited,bLoaded);
            }catch(Exception ignored){}
            // ── BIOME SPEED FIX (owner suspicion, proven ──
            // in code): the world is 4,064 blocks tall =
            // 254 sections, but a chunk is only 4x4 biome
            // quarts wide, and a quart's biome depends only
            // on its (x,z) column. The old loop re-ran the
            // whole column classification (projection +
            // elevation + coastline segment scan, plus
            // isShoreCellPublic's 17 extra classify()
            // probes) for EVERY section: 254 x 16 quarts x
            // ~18 classify() calls ≈ 73k classify() calls
            // per chunk, all repeating the same 16 answers.
            // At a coast (Juhu: 1,771 coastline segments in
            // memory) the coastline maths alone benchmarks
            // at seconds per chunk. Classify the 16 columns
            // ONCE here; the section loop below only paints
            // (cave bands still vary by Y, computed from the
            // one stored column per quart). Side benefit:
            // one consistent snapshot per chunk — a tile
            // landing mid-paint can no longer stripe the
            // biomes vertically.
            long biomeT0=System.currentTimeMillis();
            var areas=biomeAreas(d,cmx,cmz);
            @SuppressWarnings("unchecked")
            Holder<Biome>[] qBiome=(Holder<Biome>[])
                new Holder[16];
            boolean[] qCave=new boolean[16];
            int[] qSurf=new int[16];
            boolean[] qOk=new boolean[16];
            for(int bx=0;bx<4;bx++)
                for(int bz=0;bz<4;bz++){
                    int qi=bx*4+bz;
                    int blockX=cmx+bx*4;
                    int blockZ=cmz+bz*4;
                    var col=d.classify(blockX,blockZ);
                    if(col.type==TerraDensityFunctions
                            .TerrainType.INVALID)
                        continue;
                    double la=col.latitude;
                    double lo=col.longitude;
                    double el=col.elevationMeters;
                    if(Double.isNaN(la)
                            ||Double.isNaN(lo))
                        continue;
                    var wcClass=
                        esa.getClass(la,lo);
                    // Step 4: shore detection for the
                    // biome NAME (shared with /terracheck
                    // via isShoreCellPublic).
                    boolean shore=isShoreCellPublic(
                        blockX,blockZ);
                    Holder<Biome> bi=
                        bp.getBiomeForLocation(
                            la,lo,el,col.type,
                            wcClass,shore);
                    if(col.type==TerraDensityFunctions.TerrainType.LAND
                            ||col.type==TerraDensityFunctions.TerrainType.COASTLINE) {
                        var area=areaHintAt(areas,la,lo,shore);
                        if(area!=null) {
                            Holder<Biome> mapped=switch(area.subType) {
                                case "glacier" -> bp.SNOWY_SLOPES;
                                case "mangrove" -> bp.MANGROVE_SWAMP;
                                case "wetland" -> bp.SWAMP;
                                case "beach" -> {
                                    var surface=biomeAreaSurface(area);
                                    yield surface==STONE||surface==GRAVEL
                                            ?bp.STONY_SHORE:bp.BEACH;
                                }
                                default -> null;
                            };
                            if(mapped!=null && mapped!=bi) {
                                LOGGER.debug("OSM BIOME OVERRIDE [{},{}]: {}",blockX,blockZ,area.subType);
                                bi=mapped;
                            }
                        }
                    }
                    if(bi==null)continue;
                    // Caves Phase 1 (2026-11-20): in
                    // karst regions, underground biome
                    // zones replace the surface biome by
                    // depth. See CAVES_PHASE1.md.
                    boolean caveZone=realCavesEnabled()
                        &&(col.type==TerraDensityFunctions
                                .TerrainType.LAND
                           ||col.type==TerraDensityFunctions
                                .TerrainType.COASTLINE)
                        &&KarstData.isKarst(la,lo);
                    // MUST be the scaled world surface
                    // (col.surfaceY), not SL+real metres:
                    // above 1000 m elevation the unscaled
                    // value sits hundreds of blocks above
                    // the ground, so cave biome bands
                    // leaked onto the surface (NW22:
                    // Monument Valley surface biome was
                    // 100% lush_caves).
                    qBiome[qi]=bi;
                    qCave[qi]=caveZone;
                    qSurf[qi]=col.surfaceY;
                    qOk[qi]=true;
                    if(dbg&&bx==2&&bz==2)
                        LOGGER.info(
                            "BIOME [{},{}] {},{}"
                            +" {}m {} wc={} -> {}",
                            ch.getPos().x,
                            ch.getPos().z,
                            String.format(
                                "%.4f",la),
                            String.format(
                                "%.4f",lo),
                            String.format(
                                "%.1f",el),
                            col.type,wcClass,bi);}
            for(int si=0;si<ch.getSectionsCount();si++){
                var sec=ch.getSection(si);
                var bc=getWB(sec);if(bc==null)continue;
                for(int bx=0;bx<4;bx++)
                    for(int bz=0;bz<4;bz++){
                        int qi=bx*4+bz;
                        if(!qOk[qi])continue;
                        Holder<Biome> bi=qBiome[qi];
                        int surfY=qSurf[qi];
                        for(int by=0;by<4;by++){
                            Holder<Biome> cell=bi;
                            if(qCave[qi]){
                                int wy=ch.getMinBuildHeight()
                                    +si*16+by*4+2;
                                Holder<Biome> cb=caveBiomeAt(
                                    bp,wy,surfY-wy);
                                if(cb!=null)cell=cb;}
                            bc.set(bx,by,bz,cell);}}}
            long biomeMs=System.currentTimeMillis()-biomeT0;
            if(biomeMs>100
                &&biomeTimeDbg.getAndIncrement()<50)
                LOGGER.info("BIOME TIME [{},{}]: {}ms for "
                    +"{} sections (16 columns classified "
                    +"once)",ch.getPos().x,ch.getPos().z,
                    biomeMs,ch.getSectionsCount());
        }catch(Exception e){
            LOGGER.debug("assignBiomes: {}",
                e.getMessage());}}

    @SuppressWarnings("unchecked")
    private static PalettedContainer<Holder<Biome>>
            getWB(LevelChunkSection s){
        try{
            var ro=s.getBiomes();
            if(ro instanceof PalettedContainer)
                return(PalettedContainer<
                    Holder<Biome>>)ro;
            for(var f:LevelChunkSection.class
                    .getDeclaredFields())
                if(PalettedContainer.class
                        .isAssignableFrom(f.getType())
                    ||PalettedContainerRO.class
                        .isAssignableFrom(f.getType())){
                    f.setAccessible(true);
                    Object v=f.get(s);
                    if(v instanceof PalettedContainer){
                        var pc=(PalettedContainer<?>)v;
                        try{Object tv=pc.get(0,0,0);
                            if(tv instanceof Holder
                                &&((Holder<?>)tv).value()
                                instanceof Biome)
                                return(PalettedContainer<
                                    Holder<Biome>>)v;
                        }catch(Exception ig){}}}
        }catch(Exception ig){}return null;}

    // ── NOISE ─────────────────────────────────────────────────
    private static double hg(int x,int z,int s){
        int h=(x*73856093)^(z*19349663)^(s*83492791);
        h=((h>>16)^h)*0x45d9f3b;
        h=((h>>16)^h)*0x45d9f3b;
        h=(h>>16)^h;
        return(double)(h&0xFFFF)/32768.0-1.0;}
    private static double sn(double x,double z,int s){
        int ix=(int)Math.floor(x);
        int iz=(int)Math.floor(z);
        double fx=x-ix,fz=z-iz;
        fx=fx*fx*fx*(fx*(fx*6-15)+10);
        fz=fz*fz*fz*(fz*(fz*6-15)+10);
        return(hg(ix,iz,s)+(hg(ix+1,iz,s)
            -hg(ix,iz,s))*fx)
            +((hg(ix,iz+1,s)+(hg(ix+1,iz+1,s)
            -hg(ix,iz+1,s))*fx)
            -(hg(ix,iz,s)+(hg(ix+1,iz,s)
            -hg(ix,iz,s))*fx))*fz;}
    private static double fbm(int x,int z,int o,
            double sc,int s){
        double sm=0,a=1,mx=0,f=1.0/sc;
        for(int i=0;i<o;i++){
            sm+=sn(x*f,z*f,s+i*7919)*a;
            mx+=a;a*=0.5;f*=2;}
        return sm/mx;}
    private static double rn(int x,int z,int o,
            double sc,int s){
        double sm=0,a=1,mx=0,f=1.0/sc;
        for(int i=0;i<o;i++){
            double n=1-Math.abs(
                sn(x*f,z*f,s+i*7919));
            n*=n;sm+=n*a;mx+=a;a*=0.5;f*=2;}
        return sm/mx;}
    private static int amp(double d){
        return d<50?0:d<200?25:d<1000?80:d<2000?150
            :d<4000?35:d<6000?20:10;}
    private static int ofn(int x,int z,double dp){
        if(dp<50)return 0;
        double fd=dp<=200?(dp-50)/150.0:1.0;
        double ns=fbm(x,z,5,256,1000)*0.4
            +fbm(x,z,6,64,2000)*0.35
            +fbm(x,z,4,16,3000)*0.25;
        if(dp>200&&dp<4000){
            double r=rn(x,z,5,400,7000);
            double b=dp<500?0.15:dp<2000?0.30:0.20;
            ns=ns*(1-b)+r*b;}
        int rs=(int)Math.round(ns*amp(dp)*fd);
        if(dp>500&&dp<4000&&fd>=1){
            double sv=fbm(x,z,3,300,5000);
            if(sv>0.5){double pv=(sv-0.5)/0.5;
                rs+=(int)(pv*pv*(dp<2000?400:60));}}
        if(dp>100&&dp<2000&&fd>0.5){
            double c=fbm(x,z,4,200,6000);
            if(c<-0.45){double ct=(-0.45-c)/0.55;
                rs-=(int)(ct*ct*ct
                    *(dp<200?15:dp<1000?80:50)*fd);}}
        return rs;}
    private static boolean isAnc(
            TerraDensityFunctions.TerrainType t){
        return t==TerraDensityFunctions.TerrainType.LAND
            ||t==TerraDensityFunctions
                .TerrainType.COASTLINE
            ||t==TerraDensityFunctions.TerrainType.RIVER
            ||t==TerraDensityFunctions.TerrainType.LAKE
            ||t==TerraDensityFunctions
                .TerrainType.BELOW_SEA_WATER;}

    // ── SURFACE BLOCK TYPE ────────────────────────────────────
    private int gbt(int bx,int bz){
        var bp=getTerraBiomes();if(bp==null)return 0;
        var d=getDf();
        if(d==null||!d.isProjectionLoaded())return 0;
        var esa=getWorldCover();
        try{
            double[] g=d.toGeo(bx,bz);
            if(g==null)return 0;
            double lo=g[0],la=g[1];
            if(Double.isNaN(la)||Double.isNaN(lo))
                return 0;
            double el;
            try{el=d.getElevationFast(la,lo);}
            catch(Exception e){el=0;}
            var wcClass=esa.getClass(la,lo);
            int t=bp.getBiomeTypeCode(
                la,lo,el,wcClass);
            if(t==10)return 0;
            if(surfDbg.getAndIncrement()<10)
                LOGGER.info(
                    "SURFACE [{},{}] {},{} elev={}m "
                    +"wc={} -> {}",bx,bz,
                    String.format("%.4f",la),
                    String.format("%.4f",lo),
                    String.format("%.1f",el),wcClass,t);
            return t;
        }catch(Exception e){return 0;}}

    private BlockState getSurfaceBlock(int bt,
            double el,double rg,int x,int z){
        return switch(bt){
            case 1->TerraDensityFunctions
                .getLandSurfaceBlock(el,1,rg);
            case 2->TerraDensityFunctions
                .getLandSurfaceBlock(el,2,rg);
            case 3->TerraDensityFunctions
                .getLandSurfaceBlock(el,3,rg);
            case 4->wetlandGround(x,z,el);
            case 5->savannaGround(x,z,el);
            case 6->shrublandGround(x,z,el);
            case 7->RED_SAND;
            case 9->SAND;
            case 10->TUFF;
            case 11->Blocks.DIRT_PATH
                .defaultBlockState();
            default->TerraDensityFunctions
                .getLandSurfaceBlock(el,0,rg);};}

    // Step 5 palettes: patch mixes keyed on an 8-block patch
    // hash, so ground reads as patches of grass/soil — not
    // per-block confetti, and not one flat colour wall to
    // wall (savanna and shrubland used to be 100% coarse
    // dirt; wetland 100% grass).
    private static int patchHash(int x,int z){
        int h=TerraDensityFunctions.blockHash(x>>3,z>>3);
        return ((h%100)+100)%100;}

    private BlockState savannaGround(int x,int z,double el){
        if(el>=2500)return STONE;
        int pm=patchHash(x,z);
        if(el>=1500)return pm<60?COARSE_DIRT:GRASS;
        return pm<70?GRASS:COARSE_DIRT;}

    private BlockState shrublandGround(int x,int z,double el){
        if(el>=2500)return STONE;
        int pm=patchHash(x,z);
        if(pm<38)return GRASS;
        if(pm<72)return COARSE_DIRT;
        if(pm<84)return DIRT;
        if(pm<94)return RED_SAND;
        return GRAVEL;}

    private BlockState wetlandGround(int x,int z,double el){
        if(el>=1500)return COARSE_DIRT;
        int pm=patchHash(x,z);
        if(pm<70)return MUD;
        if(pm<90)return GRASS;
        return DIRT;}
    // ── UNDERGROUND ───────────────────────────────────────────
    // Small, intentionally simulated deposits; no claim about a real ore vein or aquifer.
    private void decorateUnderground(ChunkAccess c,long seed){
        int x0=c.getPos().getMinBlockX(), z0=c.getPos().getMinBlockZ();
        var df=getDf();
        if(df==null||!df.isProjectionLoaded())return;
        var col=df.classify(x0+8,z0+8);
        if(col==null||col.type!=TerraDensityFunctions.TerrainType.LAND)return;
        int id=UndergroundGeology.mappedClass(col.latitude,col.longitude);
        var rng=new java.util.Random(mixSeed(x0,z0,seed^0x674EA011L));
        var p=new BlockPos.MutableBlockPos();
        for(int attempt=0;attempt<12;attempt++){
            int x=x0+3+rng.nextInt(10),z=z0+3+rng.nextInt(10);
            int top=Math.min(168,col.surfaceY-18);
            int base=Math.max(c.getMinBuildHeight()+10,-170);
            if(top<=base)break;
            int y=base+rng.nextInt(top-base);
            int roll=rng.nextInt(100),radius=roll<10?1:2;
            for(int dx=-radius;dx<=radius;dx++) for(int dz=-radius;dz<=radius;dz++)
                for(int dy=-1;dy<=1;dy++){
                    if(dx*dx+dz*dz+2*dy*dy>radius*radius)continue;
                    p.set(x+dx,y+dy,z+dz);
                    var host=c.getBlockState(p);
                    // Replace only common host blocks, never an open cave or a structure.
                    boolean deep=host.is(Blocks.DEEPSLATE);
                    if(!deep&&!host.is(Blocks.STONE)&&!host.is(Blocks.GRANITE)
                            &&!host.is(Blocks.TUFF)&&!host.is(Blocks.BASALT))continue;
                    var ore=y<-48&&roll<7?(deep?Blocks.DEEPSLATE_DIAMOND_ORE:Blocks.DIAMOND_ORE)
                            :y<5&&roll<18?(deep?Blocks.DEEPSLATE_REDSTONE_ORE:Blocks.REDSTONE_ORE)
                            :y<40&&roll<26?(deep?Blocks.DEEPSLATE_GOLD_ORE:Blocks.GOLD_ORE)
                            :roll<(id==2||id==7?60:47)?(deep?Blocks.DEEPSLATE_COPPER_ORE:Blocks.COPPER_ORE)
                            :roll<80?(deep?Blocks.DEEPSLATE_IRON_ORE:Blocks.IRON_ORE)
                            :(deep?Blocks.DEEPSLATE_COAL_ORE:Blocks.COAL_ORE);
                    c.setBlockState(p,ore.defaultBlockState(),false);
                }
        }
        if(rng.nextInt(14)==0){
            int y=col.surfaceY-35-rng.nextInt(35);
            placeGroundwaterPool(c,p,x0+8,y,z0+8,mixSeed(x0,z0,seed^0x51A7E2L));
        }
        if((id==2||id==7||id==10||id==12)&&rng.nextInt(40)==0){
            int y=Math.min(-100,col.surfaceY-120)-rng.nextInt(60);
            placeSealedPocket(c,p,x0+8,y,z0+8,LAVA,Blocks.OBSIDIAN.defaultBlockState());
        }
    }

    // A small pocket in existing rock: flat waterline, uneven banks and
    // headroom. Only the wet boundary gets a clay seal, not the ceiling.
    private static void placeGroundwaterPool(ChunkAccess c,BlockPos.MutableBlockPos p,
            int x,int y,int z,long seed){
        if(y-4<=c.getMinBuildHeight()||y+4>=c.getMaxBuildHeight())return;
        final int width=13, height=9, mid=6, level=4, plane=width*width;
        byte[] volume=new byte[height*plane]; // 1 water, 2 air, 3 adjacent rock, 4 wet seal
        var shape=new java.util.Random(seed);
        double theta=shape.nextDouble()*2*Math.PI;
        double cs=Math.cos(theta),sn=Math.sin(theta);
        double rx=3.2+shape.nextDouble()*1.4, rz=1.9+shape.nextDouble()*1.5;
        double wobble=shape.nextDouble()*2*Math.PI;
        for(int dy=-3;dy<=3;dy++)for(int dz=-5;dz<=5;dz++)for(int dx=-5;dx<=5;dx++){
            double u=(dx*cs+dz*sn)/rx,v=(dz*cs-dx*sn)/rz;
            double vertical=(dy-0.35)/(dy<=0?2.8:2.65);
            double edge=1.0+0.17*Math.sin(1.1*dx+0.8*dz+wobble);
            if(u*u+v*v+vertical*vertical<=edge)
                volume[(dy+level)*plane+(dz+mid)*width+dx+mid]=(byte)(dy<=0?1:2);
        }
        int[] neighbors={1,-1,width,-width,plane,-plane};
        for(int i=0;i<volume.length;i++){
            if(volume[i]!=1&&volume[i]!=2)continue;
            boolean wet=volume[i]==1;
            for(int off:neighbors){
                int j=i+off;
                if(volume[j]==0 || (wet&&volume[j]==3))volume[j]=(byte)(wet?4:3);
            }
        }
        // Reject the entire pool if it would join an existing passage,
        // touch a protected block, or replace part of another feature.
        for(int i=0;i<volume.length;i++){
            if(volume[i]==0)continue;
            p.set(x+i%width-mid,y+i/plane-level,z+(i%plane)/width-mid);
            if(!isCaveRock(c.getBlockState(p)))return;
        }
        for(int i=0;i<volume.length;i++){
            if(volume[i]==0||volume[i]==3)continue;
            p.set(x+i%width-mid,y+i/plane-level,z+(i%plane)/width-mid);
            c.setBlockState(p,volume[i]==1?WATER:volume[i]==2?AIR:CLAY,false);
        }
    }

    private static void placeSealedPocket(ChunkAccess c,BlockPos.MutableBlockPos p,
            int x,int y,int z,BlockState fluid,BlockState lining){
        if(y-2<=c.getMinBuildHeight()||y+2>=c.getMaxBuildHeight())return;
        // The whole pocket and its lining must already be solid, after cave carving.
        for(int dx=-3;dx<=3;dx++)for(int dz=-3;dz<=3;dz++)for(int dy=-2;dy<=2;dy++){
            p.set(x+dx,y+dy,z+dz);
            if(!isCaveRock(c.getBlockState(p)))return;
        }
        for(int dx=-3;dx<=3;dx++)for(int dz=-3;dz<=3;dz++)for(int dy=-2;dy<=2;dy++){
            p.set(x+dx,y+dy,z+dz);
            c.setBlockState(p,Math.abs(dx)<=2&&Math.abs(dz)<=2&&Math.abs(dy)<=1?fluid:lining,false);
        }
    }

    private void fillRegionalRock(ChunkAccess c,BlockPos.MutableBlockPos p,
            int x,int z,int sy,int mb,boolean land){
        double[] geo=null;
        if(land){
            var df=getDf();
            if(df!=null&&df.isProjectionLoaded())geo=df.toGeo(x,z);
        }
        var profile=UndergroundGeology.profile(geo==null?Double.NaN:geo[1],
                geo==null?Double.NaN:geo[0],x,z,land);
        p.set(x,mb,z);
        c.setBlockState(p,BEDROCK,false);
        fillRockRun(c,p,x,z,mb+1,Math.min(sy-4,profile.middleFloor()-1),profile.deep());
        fillRockRun(c,p,x,z,Math.max(mb+1,profile.middleFloor()),
                Math.min(sy-4,profile.upperFloor()-1),profile.middle());
        fillRockRun(c,p,x,z,Math.max(mb+1,profile.upperFloor()),sy-4,profile.upper());
        if(land&&profile.source()==1){
            // Unconsolidated GLiM class: a modest loose layer under the existing surface cap.
            int thickness=6+(int)Math.round(3+3*Math.sin(x/240.0)*Math.cos(z/260.0));
            for(int y=Math.max(mb+1,sy-7-thickness);y<=sy-8;y++){
                p.set(x,y,z);
                c.setBlockState(p,y<=sy-11?GRAVEL:CLAY,false);
            }
        }
    }

    private static void fillRockRun(ChunkAccess c,BlockPos.MutableBlockPos p,
            int x,int z,int lo,int hi,UndergroundGeology.Rock rock){
        if(lo>hi)return;
        BlockState block=switch(rock){
            case STONE -> STONE;
            case DEEPSLATE -> DEEPSLATE;
            case CALCITE -> Blocks.CALCITE.defaultBlockState();
            case SANDSTONE -> SANDSTONE;
            case TUFF -> TUFF;
            case GRANITE -> Blocks.GRANITE.defaultBlockState();
            case BASALT -> Blocks.BASALT.defaultBlockState();
        };
        for(int y=lo;y<=hi;y++){
            p.set(x,y,z);
            c.setBlockState(p,block,false);
        }
    }

    // ── BSW / WATER BORDER ────────────────────────────────────
    private void smoothBSW(
            TerraDensityFunctions.TerrainColumn[][] c,
            int[][] h){
        for(int ps=0;ps<BSWR;ps++){
            boolean ch2=false;
            for(int gx=1;gx<G-1;gx++)
                for(int gz=1;gz<G-1;gz++){
                    var ct=c[gx][gz].type;
                    if(ct!=TerraDensityFunctions
                        .TerrainType.LAND)continue;
                    int mn=h[gx][gz];
                    boolean nb=false;
                    for(int dx=-1;dx<=1;dx++)
                        for(int dz=-1;dz<=1;dz++){
                            if(dx==0&&dz==0)continue;
                            if(c[gx+dx][gz+dz].type==
                                TerraDensityFunctions
                                .TerrainType
                                .BELOW_SEA_WATER)
                                nb=true;
                            if(h[gx+dx][gz+dz]<mn)
                                mn=h[gx+dx][gz+dz];}
                    if(!nb&&mn>=h[gx][gz])continue;
                    int cp=mn+BSWD;
                    if(h[gx][gz]>cp){
                        h[gx][gz]=cp;ch2=true;}}
            if(!ch2)break;}}

    private void reclassWB(
            TerraDensityFunctions.TerrainColumn[][] c,
            int[][] h,int[][] os,int mb){
        var st=new TerraDensityFunctions
            .TerrainType[G][G];
        int[][] so=new int[G][G];
        for(int gx=0;gx<G;gx++)
            for(int gz=0;gz<G;gz++){
                st[gx][gz]=c[gx][gz].type;
                so[gx][gz]=os[gx][gz];}
        for(int gx=1;gx<G-1;gx++)
            for(int gz=1;gz<G-1;gz++){
                var ct=st[gx][gz];
                if(ct!=TerraDensityFunctions
                        .TerrainType.OCEAN
                    &&ct!=TerraDensityFunctions
                        .TerrainType.SHALLOW_WATER)
                    continue;
                if(c[gx][gz].mappedSea
                    ||c[gx][gz].elevationMeters<=WEM)
                    continue;
                int bw=Integer.MIN_VALUE;
                boolean fw=false;
                var bt=TerraDensityFunctions
                    .TerrainType.RIVER_BANK;
                for(int dx=-1;dx<=1;dx++)
                    for(int dz=-1;dz<=1;dz++){
                        if(dx==0&&dz==0)continue;
                        var nt=st[gx+dx][gz+dz];
                        if(nt==TerraDensityFunctions
                                .TerrainType.RIVER
                            ||nt==TerraDensityFunctions
                                .TerrainType.LAKE
                            ||nt==TerraDensityFunctions
                                .TerrainType
                                .BELOW_SEA_WATER){
                            fw=true;
                            int nw=so[gx+dx][gz+dz];
                            if(nw>bw)bw=nw;
                            if(nt==TerraDensityFunctions
                                    .TerrainType.LAKE
                                ||nt==
                                    TerraDensityFunctions
                                    .TerrainType
                                    .BELOW_SEA_WATER)
                                bt=TerraDensityFunctions
                                    .TerrainType
                                    .LAKE_SHORE;}}
                if(!fw||bw==Integer.MIN_VALUE)continue;
                int by=Math.max(mb+4,bw);
                c[gx][gz]=new TerraDensityFunctions
                    .TerrainColumn(bt,
                        c[gx][gz].elevationMeters,by,
                        c[gx][gz].latitude,
                        c[gx][gz].longitude,
                        TerraDensityFunctions
                            .InvalidReason.NONE,null);
                h[gx][gz]=by;os[gx][gz]=by;}
        for(int pass=0;pass<6;pass++){
            var s2=new TerraDensityFunctions
                .TerrainType[G][G];
            for(int gx=0;gx<G;gx++)
                for(int gz=0;gz<G;gz++)
                    s2[gx][gz]=c[gx][gz].type;
            boolean changed=false;
            for(int gx=1;gx<G-1;gx++)
                for(int gz=1;gz<G-1;gz++){
                    var ct=s2[gx][gz];
                    if(ct!=TerraDensityFunctions
                            .TerrainType.OCEAN
                        &&ct!=TerraDensityFunctions
                            .TerrainType.SHALLOW_WATER)
                        continue;
                    if(c[gx][gz].mappedSea
                        ||c[gx][gz].elevationMeters<=WEM)
                        continue;
                    boolean hon=false;int hs=0,hc=0;
                    for(int dx=-1;dx<=1;dx++)
                        for(int dz=-1;dz<=1;dz++){
                            if(dx==0&&dz==0)continue;
                            var nt=s2[gx+dx][gz+dz];
                            if(nt==TerraDensityFunctions
                                    .TerrainType.OCEAN
                                ||nt==TerraDensityFunctions
                                    .TerrainType
                                    .SHALLOW_WATER){
                                if(c[gx+dx][gz+dz].mappedSea
                                        ||c[gx+dx][gz+dz]
                                        .elevationMeters
                                        <=WEM)hon=true;}
                            else{hs+=h[gx+dx][gz+dz];hc++;}}
                    if(hon||hc==0)continue;
                    int by=Math.max(mb+4,hs/hc);
                    c[gx][gz]=new TerraDensityFunctions
                        .TerrainColumn(
                            TerraDensityFunctions
                                .TerrainType.LAND,
                            c[gx][gz].elevationMeters,by,
                            c[gx][gz].latitude,
                            c[gx][gz].longitude,
                            TerraDensityFunctions
                                .InvalidReason.NONE,null);
                    h[gx][gz]=by;os[gx][gz]=by;
                    changed=true;}
            if(!changed)break;}}

    /**
     * Shore shape pass (Step 4 shore-shape fix, NW16): the
     * painted water edge is the classify grid's sea/land
     * boundary. When the smooth OSM coastline line is in
     * memory that boundary is a clean staircase — trust it
     * (mapped cells flip only as total singles). When it is
     * absent, the edge is drawn by the ESA 10 m raster + the
     * elevation contour, whose noise has a ~5-block DEM-pixel
     * wavelength (measured in the NW16 save: deviation
     * autocorr +0.82 @ lag1 decaying by lag 8, mean |dev|
     * 2.1 blocks, NOT chunk-stitched) — the shore comes out
     * rough and blocky no matter how long COAST WAIT waits
     * for data that never arrives. Regularise that fallback
     * edge here: a sea/land cell whose neighbours vote
     * strongly the other way (5 of 8, or all 4 cardinal)
     * flips. Features 3+ cells wide (real coves, inlets)
     * survive; rivers/lakes/below-sea water are never
     * touched; flips stay in the shore elevation band.
     * Runs before floor transitions so flipped cells get
     * normal shore terracing.
     */
    private void smoothShoreMask(
            TerraDensityFunctions.TerrainColumn[][] c,
            int[][] h,int[][] os,int mb,
            boolean coastData,int cx,int cz){
        int flips=0;
        int maxPasses = coastData ? 6 : 8;
        int rad = coastData ? 1 : 2;
        for(int pass=0;pass<maxPasses;pass++){
            boolean[][] sea=new boolean[G][G];
            boolean[][] lan=new boolean[G][G];
            for(int gx=0;gx<G;gx++)
                for(int gz=0;gz<G;gz++){
                    var t=c[gx][gz].type;
                    sea[gx][gz]=t==TerraDensityFunctions
                            .TerrainType.OCEAN
                        ||t==TerraDensityFunctions
                            .TerrainType.SHALLOW_WATER;
                    lan[gx][gz]=t==TerraDensityFunctions
                            .TerrainType.LAND
                        ||t==TerraDensityFunctions
                            .TerrainType.RIVER_BANK
                        ||t==TerraDensityFunctions
                            .TerrainType.LAKE_SHORE
                        ||t==TerraDensityFunctions
                            .TerrainType.COASTLINE;}
            int passFlips=0;
            for(int gx=rad;gx<G-rad;gx++)
                for(int gz=rad;gz<G-rad;gz++){
                    var col=c[gx][gz];
                    boolean isSea=sea[gx][gz];
                    boolean isLand=col.type
                        ==TerraDensityFunctions
                            .TerrainType.LAND;
                    if(!isSea&&!isLand)continue;
                    int opp8=0,opp4=0;
                    int oppWide=0,totWide=0;
                    for(int dx=-rad;dx<=rad;dx++)
                        for(int dz=-rad;dz<=rad;dz++){
                            if(dx==0&&dz==0)continue;
                            int d2=dx*dx+dz*dz;
                            if(rad==2&&d2>5)continue; // circular 5x5 kernel (20 neighbours)
                            boolean o=isSea
                                ?lan[gx+dx][gz+dz]
                                :sea[gx+dx][gz+dz];
                            int w=(d2<=2)?2:1;
                            totWide+=w;
                            if(o){
                                oppWide+=w;
                                if(Math.abs(dx)<=1&&Math.abs(dz)<=1){
                                    opp8++;
                                    if(dx==0||dz==0)opp4++;
                                }
                            }}
                    double el=col.elevationMeters;
                    boolean vote = coastData
                        ? (opp8>=5||opp4==4)
                        : (oppWide * 2 > totWide + 2 || opp8>=5 || opp4==4);
                    boolean single=opp8==8;
                    if(isSea){
                        if(el<-12.0)continue;
                        if(!vote&&!single)continue;
                        if(coastData&&col.mappedSea&&!single)
                            continue;
                        int sy=TerraDensityFunctions
                            .elevMetersToSurfaceY(el,true);
                        c[gx][gz]=new TerraDensityFunctions
                            .TerrainColumn(
                                TerraDensityFunctions
                                    .TerrainType.LAND,
                                el,sy,col.latitude,
                                col.longitude,
                                TerraDensityFunctions
                                    .InvalidReason.NONE,null);
                        h[gx][gz]=sy;os[gx][gz]=sy;
                        passFlips++;}
                    else{
                        if(el>10.0)continue;
                        if(!vote&&!single)continue;
                        if(coastData&&col.mappedLand&&!single)
                            continue;
                        double oe=el>=-0.5?-5.0:el;
                        int sy=TerraDensityFunctions
                            .elevMetersToSurfaceY(oe,false);
                        c[gx][gz]=new TerraDensityFunctions
                            .TerrainColumn(
                                TerraDensityFunctions
                                    .TerrainType.SHALLOW_WATER,
                                oe,sy,col.latitude,
                                col.longitude,
                                TerraDensityFunctions
                                    .InvalidReason.NONE,null);
                        int fl=Math.max(mb+4,Math.min(SL-1,
                            sy+ofn(cx-B+gx,cz-B+gz,
                                Math.abs(oe))));
                        h[gx][gz]=fl;os[gx][gz]=sy;
                        passFlips++;}}
            flips+=passFlips;
            if(passFlips==0)break;}
        if(flips>0&&shoreSmoothDbg.getAndIncrement()<30)
            LOGGER.info("SHORE SMOOTH [{},{}]: flipped={} "
                +"coastData={} (fallback shore regularised)",
                cx,cz,flips,coastData);}

    private boolean[][] oceanBFS(
            TerraDensityFunctions.TerrainColumn[][] c,
            int[][] h){
        boolean[][] r=new boolean[G][G];
        boolean[][] v=new boolean[G][G];
        ArrayDeque<int[]> q=new ArrayDeque<>();
        for(int gx=0;gx<G;gx++)
            for(int gz=0;gz<G;gz++){
                if(gx!=0&&gx!=G-1
                        &&gz!=0&&gz!=G-1)continue;
                var t=c[gx][gz].type;
                if((t==TerraDensityFunctions
                        .TerrainType.OCEAN
                    ||t==TerraDensityFunctions
                        .TerrainType.SHALLOW_WATER)
                    &&(c[gx][gz].mappedSea
                        ||c[gx][gz].elevationMeters<=WEM)){
                    r[gx][gz]=true;v[gx][gz]=true;
                    q.add(new int[]{gx,gz});}}
        while(!q.isEmpty()){
            int[] cl=q.poll();
            for(int dd=0;dd<8;dd++){
                int nx=cl[0]+BDX[dd];
                int nz=cl[1]+BDZ[dd];
                if(nx<0||nx>=G||nz<0||nz>=G
                        ||v[nx][nz])continue;
                v[nx][nz]=true;
                var nt=c[nx][nz].type;
                if(nt==TerraDensityFunctions
                        .TerrainType.OCEAN
                    ||nt==TerraDensityFunctions
                        .TerrainType.SHALLOW_WATER){
                    r[nx][nz]=true;
                    q.add(new int[]{nx,nz});}}}
        return r;}

    // ── MAIN TERRAIN GENERATION ───────────────────────────────
    private final java.util.concurrent.atomic.AtomicBoolean undergroundPresetLogged=
        new java.util.concurrent.atomic.AtomicBoolean();

    private void generateTerrain(ChunkAccess ch){
        if(undergroundPresetLogged.compareAndSet(false,true))
            LOGGER.info("TERRA UNDERGROUND build=NW36-R3 realisticUnderground=true undergroundExtras=true realCaves={}",
                realCavesEnabled());
        int cx=ch.getPos().getMinBlockX();
        int cz=ch.getPos().getMinBlockZ();
        int mb=ch.getMinBuildHeight();
        BlockPos.MutableBlockPos p=
            new BlockPos.MutableBlockPos();
        var d=getDf();var r=getRle();
        double cLa=0,cLo=0;
        // ── IN generateTerrain() ──────────────────────────────────
// Replace the existing prefetch/waterDataAvailable block:

        boolean waterDataAvailable=false;
        boolean coastData=false;
        try{
            double[] gc=d.toGeo(cx+8,cz+8);
            if(gc!=null&&!Double.isNaN(gc[0])
                    &&!Double.isNaN(gc[1])){
                cLa=gc[1];cLo=gc[0];
                double ce=d.getElevationFast(cLa,cLo);
                if(worldConfig.waterBodies
                        &&ce>-200.0&&ce<5000.0){
                    // Never wait for public Overpass while generating a
                    // chunk. Terrain remains provisional and AsyncWaterManager
                    // requeues it for authoritative water placement once its
                    // geographic source tile is ready.
                    getAsyncWaterManager().request(cLa,cLo,ch.getPos());
                    // COAST WAIT: near sea level the land/sea
                    // decision must come from the coastline AREA,
                    // not from elevation (the height map reads
                    // 0m over the sea, which the fallback calls
                    // LAND — the missing-sea bug). Give the
                    // coastline tile one bounded chance to land
                    // before this chunk classifies its columns.
                    // Inland chunks (elevation outside the band)
                    // never wait. See COASTLINE_MISSING_SEA.md.
                    if(!r.getOsmWaterIndex().isTileCached(
                            r.getOsmWaterIndex()
                                .getTileKeyPublic(cLa,cLo))
                        &&ce>-10.0&&ce<10.0){
                        // SHARED 12 s window (was 3 s per
                        // chunk; 10 s in NW15-NW22, 2.5 s
                        // before that): NW(12)/(14) teeth came
                        // from chunks classified in the first
                        // seconds, before the coastline tile
                        // landed — neighbours then used two
                        // different shorelines and the mix
                        // fossilised. But NW(23) showed the
                        // other failure: at 10 s PER CHUNK the
                        // wait itself became the coast jam —
                        // every coastal chunk parked a worker
                        // thread while one shared Overpass
                        // fetch crawled. The window is now
                        // shared per tile (getTileBlockingShared):
                        // the first coastal chunk may wait out
                        // up to 12 s, later chunks on the same
                        // tile only wait what is left of that
                        // window, then fail fast while the fetch
                        // finishes in the background and
                        // AsyncWaterManager heals the chunk.
                        // 12 s is worth spending now because
                        // OsmWaterIndex races its Overpass
                        // endpoints (hedged, first answer wins)
                        // instead of trying them in series, so
                        // a healthy fetch lands well inside it.
                        try{r.getOsmWaterIndex()
                            .getTileBlockingShared(cLa,cLo,12000L);}
                        catch(Exception ignored){}
                        if(!r.getOsmWaterIndex().isTileCached(
                                r.getOsmWaterIndex()
                                    .getTileKeyPublic(cLa,cLo))
                            &&coastWaitDbg.getAndIncrement()<20)
                            LOGGER.info("COAST WAIT [{},{}]: "
                                +"coastline still not ready "
                                +"after shared 12s window — this chunk may "
                                +"get a rough shore (heals on "
                                +"refresh)",cx,cz);}
                    // Which witness will draw this shore?
                    // NW16 save forensics: the rough edge had
                    // a ~5-block DEM-pixel fingerprint and NO
                    // chunk stitching (border steps smaller
                    // than inside steps) — where the smooth
                    // coastline line is absent, the ESA pixel
                    // edge + elevation contour draw a noisy
                    // shore. Record the witness per coastal
                    // chunk; the shore smoother (below) trusts
                    // mapped cells only when the line is here.
                    try{
                        var owi=r.getOsmWaterIndex();
                        int segs=owi.coastSegCountAround(
                                cLa,cLo);
                        coastData=owi.isTileCached(
                                owi.getTileKeyPublic(cLa,cLo))
                            &&segs>0;
                        if(ce>-10.0&&ce<10.0
                            &&coastSrcDbg.getAndIncrement()<30)
                            LOGGER.info("COAST SRC [{},{}]: "
                                +"centre={} segs={} coastData={}",
                                cx,cz,
                                owi.classifyCoastlineMemOnly(
                                    cLa,cLo),
                                segs,coastData);
                    }catch(Exception ignored){}
                    waterDataAvailable = r.getOhmWaterIndex().isTileCached(
                        r.getOhmWaterIndex().getTileKeyPublic(cLa,cLo))
                        || r.getOsmWaterIndex().isTileCached(
                        r.getOsmWaterIndex().getTileKeyPublic(cLa,cLo));
                    r.prefetch(cLa,cLo);}
                getWorldCover().prefetch(cLa,cLo);
                // OSM/Overture structure tiles were NOT prefetched here, so
                // every chunk discovered its tile cold in applyBiomeDecoration
                // and paid a 4 s blocking timeout. The cold-start log shows 17
                // of them = 68 s of stalled worker threads.
                //
                // Kicking the fetch off during terrain generation (stage 1)
                // means the tile is usually resident by the time decoration
                // (stage 2) needs it. Fire-and-forget: never blocks.
                try{
                    double m=STRUCT_PREFETCH_DEG;
                    getStructureIndex().prefetchTiles(
                        cLa-m,cLa+m,cLo-m,cLo+m);
                    // Microsoft is a present-day ML source. Do not even
                    // prefetch its heavy index/tile data when the historical
                    // year is definitely earlier than this region's population
                    // floor; HistoricalStructureManager will make the same
                    // eligibility decision before lower-tier downloads.
                    boolean overtureEligible = !worldConfig.timeEnabled
                        || TerraTimeManager.getCurrentYear() >=
                            StructureDateEstimator.getPopulationFloor(cLa, cLo);
                    if(worldConfig.overtureBuildings && overtureEligible){
                        var ov=getMicrosoftIndex();
                        if(ov.isEnabled())
                            ov.prefetchTiles(
                                cLa-m,cLa+m,cLo-m,cLo+m);
                    }
                }catch(Exception ignored){}
            }
        }catch(Exception ig){
            LOGGER.debug("Prefetch [{},{}]: {}",
                ch.getPos().x,ch.getPos().z,
                ig.getMessage());}

        var cols=new TerraDensityFunctions
            .TerrainColumn[G][G];
        int[][] ht=new int[G][G],osy=new int[G][G];
        for(int gx=0;gx<G;gx++)
            for(int gz=0;gz<G;gz++){
                int bx=cx-B+gx,bz=cz-B+gz;
                var bc=d.classify(bx,bz);
                cols[gx][gz]=bc;
                switch(bc.type){
                    case LAND->{
                        ht[gx][gz]=bc.surfaceY;
                        osy[gx][gz]=bc.surfaceY;}
                    case SHALLOW_WATER,OCEAN->{
                        int fl=Math.max(mb+4,
                            Math.min(SL-1,
                            bc.surfaceY+ofn(cx-B+gx,
                                cz-B+gz,Math.abs(
                                bc.elevationMeters))));
                        ht[gx][gz]=fl;
                        osy[gx][gz]=bc.surfaceY;}
                    case INVALID->{
                        ht[gx][gz]=TerraDensityFunctions
                            .getOceanFloorY(-50);
                        osy[gx][gz]=ht[gx][gz];}
                    default->{
                        ht[gx][gz]=bc.surfaceY;
                        osy[gx][gz]=bc.surfaceY;}}}

        boolean usedFallback=false;
        for(int gx=0;gx<G;gx++)
            for(int gz=0;gz<G;gz++){
                int bx=cx-B+gx,bz=cz-B+gz;
                var bc=cols[gx][gz];
                if(bc.type!=TerraDensityFunctions
                    .TerrainType.LAND)continue;
                if(bc.elevationMeters<=-50.0
                    ||bc.elevationMeters>=5000.0)
                    continue;
                if(!worldConfig.waterBodies)continue;
                boolean placedWater=false;
                try{
                    var wb=r.analyze(bx,bz,
                        bc.latitude,bc.longitude,
                        bc.elevationMeters);
                    if(wb!=null&&wb.isWater){
                        int ws=wb.waterSurfaceY>0
                            ?wb.waterSurfaceY
                            :bc.surfaceY;
                        int fl=Math.max(mb+4,
                            ws-wb.profileDepthBlocks());
                        if(fl>ws-2)fl=ws-2;
                        cols[gx][gz]=
                            d.buildWaterColumn(wb,
                                bc.elevationMeters,
                                bc.latitude,
                                bc.longitude);
                        ht[gx][gz]=fl;
                        osy[gx][gz]=ws;
                        placedWater=true;}
                }catch(Exception e){
                    LOGGER.debug(
                        "WaterAnalysis [{},{}] "
                        +"gx={} gz={}: {}",
                        ch.getPos().x,ch.getPos().z,
                        gx,gz,e.getMessage());}
                if(!placedWater){
                    usedFallback=true;
                    applyDepressionFallback(cols,ht,
                        osy,gx,gz,bc,mb);}}

        if(usedFallback)
            consolidateFallbackBasins(
                cols,ht,osy,mb);
// ── IN waterDataAvailable retry check ────────────────────
// At the end of generateTerrain(), replace:
//   if(!waterDataAvailable&&worldConfig.waterBodies)
// The block is unchanged but now waterDataAvailable
// reflects OHM loaded state, so the retry fires
// correctly when OHM tile was not ready:

        if(!waterDataAvailable
                &&worldConfig.waterBodies){
            long k=ck(ch.getPos().x,ch.getPos().z);
            waterRetryChunks.put(k,new long[]{
                System.currentTimeMillis(),
                Double.doubleToLongBits(cLa),
                Double.doubleToLongBits(cLo)});}

        boolean hoc=false;
        outer:for(int gx=0;gx<G;gx++)
            for(int gz=0;gz<G;gz++){
                var t=cols[gx][gz].type;
                if(t==TerraDensityFunctions
                        .TerrainType.OCEAN
                    ||t==TerraDensityFunctions
                        .TerrainType.SHALLOW_WATER){
                    hoc=true;break outer;}}
        if(hoc){
            boolean[][] or=oceanBFS(cols,ht);
            for(int gx=0;gx<G;gx++)
                for(int gz=0;gz<G;gz++){
                    var cl=cols[gx][gz];
                    var t=cl.type;
                    if(t!=TerraDensityFunctions
                            .TerrainType.OCEAN
                        &&t!=TerraDensityFunctions
                            .TerrainType.SHALLOW_WATER)
                        continue;
                    if(or[gx][gz]||cl.mappedSea)continue;
                    int dy=Math.max(mb+4,Math.min(XY,
                        TerraDensityFunctions
                        .elevMetersToSurfaceY(
                            cl.elevationMeters,true)));
                    cols[gx][gz]=
                        new TerraDensityFunctions
                        .TerrainColumn(
                            TerraDensityFunctions
                                .TerrainType.LAND,
                            cl.elevationMeters,dy,
                            cl.latitude,cl.longitude,
                            TerraDensityFunctions
                                .InvalidReason.NONE,
                            null);
                    ht[gx][gz]=dy;osy[gx][gz]=dy;}}

        reclassWB(cols,ht,osy,mb);
        smoothShoreMask(cols,ht,osy,mb,coastData,cx,cz);
        smoothBSW(cols,ht);
        // Terrace both sides of every water boundary. Each horizontal block
        // changes by at most one vertical block: terrain slopes into the
        // shoreline while river, lake, and ocean floors slope away from it.
        applyFloorTransitions(cols,ht,osy,mb);
        for(int ps=0;ps<12;ps++){
            boolean chg=false;
            int s=ps%2==0?1:G-2;
            int e=ps%2==0?G-1:0;
            int st=ps%2==0?1:-1;
            for(int gx=s;gx!=e;gx+=st)
                for(int gz=s;gz!=e;gz+=st){
                    if(isAnc(cols[gx][gz].type))
                        continue;
                    int cu=ht[gx][gz],hi=cu;
                    for(int i=-1;i<=1;i++)
                        for(int j=-1;j<=1;j++)
                            if(i!=0||j!=0)
                                hi=Math.max(hi,
                                    ht[gx+i][gz+j]);
                    int ma=hi-MD;
                    if(cu<ma){
                        ht[gx][gz]=ma;chg=true;}}
            if(!chg)break;}

        boolean[][] nwf=new boolean[G][G];
        int[][] lwn=new int[G][G];
        int[][] wsn=new int[G][G];
        for(int gx=1;gx<G-1;gx++)
            for(int gz=1;gz<G-1;gz++){
                var ct=cols[gx][gz].type;
                if(ct==TerraDensityFunctions
                        .TerrainType.LAND
                    ||ct==TerraDensityFunctions
                        .TerrainType.RIVER_BANK
                    ||ct==TerraDensityFunctions
                        .TerrainType.LAKE_SHORE){
                    int sy=ht[gx][gz];
                    boolean fw=false;int ln=sy;int ws=mb;
                    for(int dx=-1;dx<=1;dx++)
                        for(int dz=-1;dz<=1;dz++){
                            if(dx==0&&dz==0)continue;
                            var nt=cols[gx+dx][gz+dz]
                                .type;
                            if(nt==TerraDensityFunctions
                                    .TerrainType.RIVER
                                ||nt==
                                    TerraDensityFunctions
                                    .TerrainType.LAKE
                                ||nt==
                                    TerraDensityFunctions
                                    .TerrainType
                                    .BELOW_SEA_WATER
                                ||nt==
                                    TerraDensityFunctions
                                    .TerrainType
                                    .SHALLOW_WATER
                                ||nt==
                                    TerraDensityFunctions
                                    .TerrainType.OCEAN){
                                fw=true;
                                ln=Math.min(ln,
                                    ht[gx+dx][gz+dz]);
                                // Step 4: remember the
                                // highest neighbouring water
                                // SURFACE (sea = SL; rivers and
                                // lakes keep their own surface
                                // in osy) so pLand can apply the
                                // shore rule.
                                int nws=(nt==
                                        TerraDensityFunctions
                                        .TerrainType.OCEAN
                                    ||nt==
                                        TerraDensityFunctions
                                        .TerrainType
                                        .SHALLOW_WATER)
                                    ?SL:osy[gx+dx][gz+dz];
                                if(nws>ws)ws=nws;}}
                    nwf[gx][gz]=fw;
                    lwn[gx][gz]=ln;
                    wsn[gx][gz]=ws;}}

        // Step 4 v2: shore DISTANCE + nearest-water surface for
        // every land column (not just the touching column), so
        // beaches paint a few columns wide instead of a single
        // blocky line. Water cells: distance 0, own surface.
        // Relax outward over land (6 passes covers the band).
        int[][] shd=new int[G][G];
        int[][] wsf=new int[G][G];
        for(int gx=0;gx<G;gx++)
            for(int gz=0;gz<G;gz++){
                var t=cols[gx][gz].type;
                if(isTransitionWater(t)){
                    shd[gx][gz]=0;
                    wsf[gx][gz]=transitionWaterSurface(
                        t,osy[gx][gz]);}
                else{
                    shd[gx][gz]=99;
                    wsf[gx][gz]=nwf[gx][gz]
                        ?wsn[gx][gz]:Integer.MIN_VALUE/2;}}
        for(int pass=0;pass<6;pass++){
            boolean any=false;
            for(int gx=1;gx<G-1;gx++)
                for(int gz=1;gz<G-1;gz++){
                    if(shd[gx][gz]==0)continue;
                    for(int i=0;i<4;i++){
                        int nx=gx+BDX[i],nz=gz+BDZ[i];
                        if(shd[nx][nz]+1<shd[gx][gz]
                            &&wsf[nx][nz]>Integer.MIN_VALUE/4){
                            shd[gx][gz]=shd[nx][nz]+1;
                            wsf[gx][gz]=wsf[nx][nz];
                            any=true;}}}
            if(!any)break;}

        // ESA WAIT (Step 3 — stop cold-start ground fossilisation,
        // BIOMES_GROUND_AUDIT P1): ground painting asks
        // EsaWorldCoverIndex for a class per column through the
        // NON-blocking getClass. On a cold tile every answer is
        // UNKNOWN, the column falls back to generic ground, and
        // the wrong surface is saved forever. The prologue prefetch
        // only fetches COG headers, not the internal class tiles.
        // If this chunk has any land to paint, give the in-flight
        // ESA fetch one bounded chance to land before painting:
        // sample centre + corners under a shared 5 s deadline
        // (checked between samples; one in-flight fetch may run
        // past it while finishing, never an endless stall).
        // Warm chunks return instantly; pure-ocean chunks (no land
        // columns) never wait. Same bounded-wait pattern as
        // COAST WAIT. Painting runs on a worker thread, so waiting
        // here stalls no player.
        boolean needEsa=false;
        for(int gx=0;gx<G&&!needEsa;gx++)
            for(int gz=0;gz<G;gz++){
                var t=cols[gx][gz].type;
                if(t==TerraDensityFunctions.TerrainType.LAND
                    ||t==TerraDensityFunctions
                        .TerrainType.RIVER_BANK
                    ||t==TerraDensityFunctions
                        .TerrainType.LAKE_SHORE
                    ||t==TerraDensityFunctions
                        .TerrainType.COASTLINE){
                    needEsa=true;break;}}
        if(needEsa){
            try{
                var esa=getWorldCover();
                long t0=System.currentTimeMillis();
                long deadline=t0+5000L;
                int[][] pts={{cx+8,cz+8},{cx,cz},{cx+15,cz},
                    {cx,cz+15},{cx+15,cz+15}};
                boolean loaded=true;
                for(int[] pt:pts){
                    long rem=deadline
                        -System.currentTimeMillis();
                    if(rem<=0){loaded=false;break;}
                    double[] g=d.toGeo(pt[0],pt[1]);
                    if(g==null||Double.isNaN(g[0])
                        ||Double.isNaN(g[1]))continue;
                    if(esa.getClassBlocking(g[1],g[0],rem)
                        ==EsaWorldCoverIndex
                            .WorldCoverClass.UNKNOWN)
                        loaded=false;}
                long waited=System.currentTimeMillis()-t0;
                if((waited>100||!loaded)
                    &&esaWaitDbg.getAndIncrement()<50)
                    LOGGER.info("ESA WAIT [{},{}]: waited={}ms "
                        +"loaded={} (Step 3: real WorldCover "
                        +"ground, no fossil fallback)",cx,cz,
                        waited,loaded);
            }catch(Exception ignored){}}

        try{
            var groundAreas=biomeAreas(d,cx,cz);
            for(int lx=0;lx<16;lx++)
                for(int lz=0;lz<16;lz++){
                    int gx=lx+B,gz=lz+B;
                    int bx=cx+lx,bz=cz+lz;
                    var cl=cols[gx][gz];
                    int sf=ht[gx][gz];
                    boolean nw=nwf[gx][gz];
                    int lw=lwn[gx][gz];
                    int ws=wsf[gx][gz];
                    int sh=shd[gx][gz];
                    // Step 5: local relief (5x5 height range
                    // of the terraced grid) for the rock rule.
                    int rk=0;
                    {int mn=Integer.MAX_VALUE,
                         mx=Integer.MIN_VALUE;
                     for(int i2=-2;i2<=2;i2++)
                        for(int j2=-2;j2<=2;j2++){
                            int v=ht[gx+i2][gz+j2];
                            if(v<mn)mn=v;
                            if(v>mx)mx=v;}
                     rk=mx-mn;}
                    switch(cl.type){
                        case LAND->pLand(ch,p,bx,bz,
                            sf,cl.elevationMeters,mb,
                            nw,lw,ws,sh,rk,mappedGround(groundAreas,
                                    cl.latitude,cl.longitude,bx,bz));
                        case RIVER->pRiver(ch,p,bx,bz,
                            cl,sf,osy[gx][gz],mb);
                        case LAKE->pLake(ch,p,bx,bz,
                            cl,sf,osy[gx][gz],mb);
                        case BELOW_SEA_WATER->{
                            if(cl.waterBody!=null
                                &&cl.waterBody.isRiver())
                                pRiver(ch,p,bx,bz,cl,
                                    sf,osy[gx][gz],mb);
                            else pLake(ch,p,bx,bz,cl,
                                sf,osy[gx][gz],mb);}
                        case RIVER_BANK,LAKE_SHORE->
                            pLand(ch,p,bx,bz,sf,
                                cl.elevationMeters,
                                mb,nw,lw,ws,sh,rk,null);
                        case SHALLOW_WATER,OCEAN->
                            pUW(ch,p,bx,bz,sf,
                                cl.elevationMeters,mb);
                        case INVALID->
                            pUW(ch,p,bx,bz,sf,-50,mb);
                        case COASTLINE->pLand(ch,p,bx,
                            bz,sf,cl.elevationMeters,
                            mb,nw,lw,ws,sh,rk,mappedGround(groundAreas,
                                    cl.latitude,cl.longitude,bx,bz));}}
            // Record 16x16 DEM elevation (cm), terraced groundY, and waterY per column
            // for OsmBlockAttributionIndex V3 (/terraosm & structural Y-level checks).
            short[] colGroundY = new short[256];
            short[] colWaterY = new short[256];
            int[] colElevCm = new int[256];
            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    int gx = lx + B, gz = lz + B;
                    var cl = cols[gx][gz];
                    int idx16 = net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex
                        .columnIndex(lx, lz);
                    colGroundY[idx16] = (short) ht[gx][gz];
                    boolean hasW = isTransitionWater(cl.type);
                    colWaterY[idx16] = hasW
                        ? (short) transitionWaterSurface(cl.type, osy[gx][gz])
                        : net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex.NO_WATER_Y;
                    colElevCm[idx16] = Double.isFinite(cl.elevationMeters)
                        ? (int) Math.round(cl.elevationMeters * 100.0)
                        : net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex.NO_ELEV_CM;
                }
            }
            pendingElevations.put(ck(ch.getPos().x, ch.getPos().z),
                new PendingElevationGrid(colGroundY, colWaterY, colElevCm));
            try {
                var srv = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
                if (srv != null && srv.overworld() != null) {
                    net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex
                        .recordChunkElevation(srv.overworld(), ch.getPos(), colGroundY, colWaterY, colElevCm);
                }
            } catch (Throwable ignored) {}
        }
        catch(Exception ex){
            LOGGER.error("Chunk [{},{}] FAILED: {}",
                ch.getPos().x,ch.getPos().z,
                ex.getMessage());}}

    /**
     * Creates one-by-one terraced transitions at water boundaries.
     *
     * Land is carved outward from the shoreline at +1 Y per horizontal block.
     * Underwater floors are raised from the edge inward at -1 Y per horizontal
     * block. This removes the abrupt vertical wall between the elevation floor
     * and river/lake/ocean floors without changing the water surface itself.
     */
    private void applyFloorTransitions(
            TerraDensityFunctions.TerrainColumn[][] cols,
            int[][] ht, int[][] osy, int minBuildY) {
        boolean[][] water = new boolean[G][G];
        boolean[][] terrain = new boolean[G][G];
        boolean[][] changedTerrain = new boolean[G][G];

        for (int x = 0; x < G; x++) for (int z = 0; z < G; z++) {
            var type = cols[x][z].type;
            water[x][z] = isTransitionWater(type);
            terrain[x][z] = type == TerraDensityFunctions.TerrainType.LAND
                    || type == TerraDensityFunctions.TerrainType.RIVER_BANK
                    || type == TerraDensityFunctions.TerrainType.LAKE_SHORE;
        }

        // Water-floor edge: preserve a two-block minimum depth, then let the
        // floor descend one block per water cell towards its natural depth.
        for (int x = 1; x < G - 1; x++) for (int z = 1; z < G - 1; z++) {
            if (!water[x][z]) continue;
            boolean edge = false;
            for (int i = 0; i < 4; i++)
                if (!water[x + BDX[i]][z + BDZ[i]]) { edge = true; break; }
            if (!edge) continue;
            int surface = transitionWaterSurface(cols[x][z].type, osy[x][z]);
            int edgeFloor = Math.max(minBuildY + 1, surface - 2);
            ht[x][z] = Math.max(ht[x][z], edgeFloor);
        }
        for (int pass = 0; pass < B - 1; pass++) {
            int[][] next = copyHeights(ht);
            boolean any = false;
            for (int x = 1; x < G - 1; x++) for (int z = 1; z < G - 1; z++) {
                if (!water[x][z]) continue;
                int surface = transitionWaterSurface(cols[x][z].type, osy[x][z]);
                int desired = ht[x][z];
                for (int i = 0; i < 4; i++) {
                    int nx = x + BDX[i], nz = z + BDZ[i];
                    if (!water[nx][nz]) continue;
                    // A neighbour one block higher may only descend by one.
                    desired = Math.max(desired, ht[nx][nz] - 1);
                }
                desired = Math.min(desired, surface - 2);
                if (desired > next[x][z]) { next[x][z] = desired; any = true; }
            }
            ht = copyInto(next, ht);
            if (!any) break;
        }

        // Direct shoreline terrain becomes one block above the water surface.
        for (int x = 1; x < G - 1; x++) for (int z = 1; z < G - 1; z++) {
            if (!terrain[x][z]) continue;
            int surface = Integer.MIN_VALUE;
            for (int i = 0; i < 4; i++) {
                int nx = x + BDX[i], nz = z + BDZ[i];
                if (water[nx][nz]) surface = Math.max(surface,
                        transitionWaterSurface(cols[nx][nz].type, osy[nx][nz]));
            }
            if (surface == Integer.MIN_VALUE) continue;
            int bank = Math.max(minBuildY + 2, Math.min(XY - 1, surface + 1));
            if (ht[x][z] > bank) {
                ht[x][z] = bank;
                osy[x][z] = bank;
                changedTerrain[x][z] = true;
            }
        }

        // Continue that bank outward: one horizontal block equals one vertical
        // block, until it naturally meets the original elevation terrain.
        for (int pass = 0; pass < B - 1; pass++) {
            int[][] next = copyHeights(ht);
            boolean[][] nextChanged = new boolean[G][G];
            boolean any = false;
            for (int x = 1; x < G - 1; x++) for (int z = 1; z < G - 1; z++) {
                if (!terrain[x][z] || changedTerrain[x][z]) continue;
                int best = Integer.MAX_VALUE;
                for (int i = 0; i < 4; i++) {
                    int nx = x + BDX[i], nz = z + BDZ[i];
                    if (changedTerrain[nx][nz]) best = Math.min(best, ht[nx][nz] + 1);
                }
                if (best != Integer.MAX_VALUE && ht[x][z] > best) {
                    next[x][z] = best;
                    nextChanged[x][z] = true;
                    any = true;
                }
            }
            ht = copyInto(next, ht);
            for (int x = 1; x < G - 1; x++) for (int z = 1; z < G - 1; z++)
                if (nextChanged[x][z]) { changedTerrain[x][z] = true; osy[x][z] = ht[x][z]; }
            if (!any) break;
        }
    }

    private static boolean isTransitionWater(TerraDensityFunctions.TerrainType type) {
        return type == TerraDensityFunctions.TerrainType.RIVER
                || type == TerraDensityFunctions.TerrainType.LAKE
                || type == TerraDensityFunctions.TerrainType.BELOW_SEA_WATER
                || type == TerraDensityFunctions.TerrainType.SHALLOW_WATER
                || type == TerraDensityFunctions.TerrainType.OCEAN;
    }

    private static int transitionWaterSurface(
            TerraDensityFunctions.TerrainType type, int storedSurface) {
        return type == TerraDensityFunctions.TerrainType.OCEAN
                || type == TerraDensityFunctions.TerrainType.SHALLOW_WATER
                ? SL : storedSurface;
    }

    private static int[][] copyHeights(int[][] source) {
        int[][] copy = new int[G][G];
        for (int x = 0; x < G; x++) System.arraycopy(source[x], 0, copy[x], 0, G);
        return copy;
    }

    // Copy values back to the original height grid; callers retain its reference.
    private static int[][] copyInto(int[][] from, int[][] into) {
        for (int x = 0; x < G; x++) System.arraycopy(from[x], 0, into[x], 0, G);
        return into;
    }

    // ── WATER FAILSAFE ────────────────────────────────────────
    private void applyDepressionFallback(
            TerraDensityFunctions.TerrainColumn[][] cols,
            int[][] ht,int[][] osy,int gx,int gz,
            TerraDensityFunctions.TerrainColumn bc,
            int mb){
        double ns=0;int nc=0;
        double mn=Double.MAX_VALUE,
               mx=-Double.MAX_VALUE;
        int lc=0;
        for(int dx=-1;dx<=1;dx++)
            for(int dz=-1;dz<=1;dz++){
                if(dx==0&&dz==0)continue;
                int nx=gx+dx,nz=gz+dz;
                if(nx<0||nx>=G||nz<0||nz>=G)continue;
                var ncol=cols[nx][nz];
                if(ncol.type==TerraDensityFunctions
                        .TerrainType.OCEAN
                    ||ncol.type==TerraDensityFunctions
                        .TerrainType.SHALLOW_WATER
                    ||ncol.type==TerraDensityFunctions
                        .TerrainType.INVALID)continue;
                double ne=ncol.elevationMeters;
                ns+=ne;nc++;
                if(ne<mn)mn=ne;if(ne>mx)mx=ne;
                if(ne>bc.elevationMeters
                        +DEPRESSION_THRESHOLD_RIVER)
                    lc++;}
        if(nc<3)return;
        double na=ns/nc;
        double dep=na-bc.elevationMeters;
        boolean isr=dep>=DEPRESSION_THRESHOLD_RIVER
            &&lc>=4
            &&(mx-mn)>DEPRESSION_THRESHOLD_RIVER;
        boolean isl=dep>=DEPRESSION_THRESHOLD_LAKE
            &&lc>=5&&(mx-mn)<dep*1.5;
        if(!isr&&!isl)return;
        int ws=bc.surfaceY;
        int db=Math.max(2,
            Math.min(12,(int)(dep*0.5)));
        int fl=Math.max(mb+4,ws-db);
        if(fl>ws-1)fl=ws-2;if(fl<mb+4)fl=mb+4;
        WaterBodyInfo syn=new WaterBodyInfo(
            isr?WaterBodyInfo.WaterType.RIVER
                :WaterBodyInfo.WaterType.LAKE,
            WaterBodyInfo.Source.ELEVATION,true,
            bc.elevationMeters,(double)db,
            isr?20:60,isr?0.2:0.6,0.0,2,null,ws);
        cols[gx][gz]=new TerraDensityFunctions
            .TerrainColumn(
            isr?TerraDensityFunctions.TerrainType.RIVER
                :TerraDensityFunctions.TerrainType.LAKE,
            bc.elevationMeters,fl,
            bc.latitude,bc.longitude,
            TerraDensityFunctions.InvalidReason.NONE,
            syn);
        ht[gx][gz]=fl;osy[gx][gz]=ws;}

    private void consolidateFallbackBasins(
            TerraDensityFunctions.TerrainColumn[][] cols,
            int[][] ht,int[][] osy,int mb){
        boolean[][] visited=new boolean[G][G];
        for(int sx=1;sx<G-1;sx++)
            for(int sz=1;sz<G-1;sz++){
                if(visited[sx][sz])continue;
                var ct=cols[sx][sz].type;
                if(ct!=TerraDensityFunctions
                        .TerrainType.LAKE
                    &&ct!=TerraDensityFunctions
                        .TerrainType.RIVER)continue;
                List<int[]> comp=new ArrayList<>();
                ArrayDeque<int[]> queue=
                    new ArrayDeque<>();
                queue.add(new int[]{sx,sz});
                visited[sx][sz]=true;
                boolean hasRiver=false;
                while(!queue.isEmpty()){
                    int[] cell=queue.poll();
                    comp.add(cell);
                    int cx2=cell[0],cz2=cell[1];
                    if(cols[cx2][cz2].type==
                        TerraDensityFunctions
                            .TerrainType.RIVER)
                        hasRiver=true;
                    for(int i=0;i<4;i++){
                        int nx=cx2+BDX[i];
                        int nz=cz2+BDZ[i];
                        if(nx<1||nx>=G-1
                            ||nz<1||nz>=G-1)continue;
                        if(visited[nx][nz])continue;
                        var nt=cols[nx][nz].type;
                        if(nt==TerraDensityFunctions
                                .TerrainType.LAKE
                            ||nt==TerraDensityFunctions
                                .TerrainType.RIVER){
                            visited[nx][nz]=true;
                            queue.add(
                                new int[]{nx,nz});}}}
                if(hasRiver)continue;
                if(comp.size()<LAKE_MIN_CELLS)
                    for(int[] cell:comp){
                        int rx=cell[0],rz=cell[1];
                        var orig=cols[rx][rz];
                        int origSY=
                            TerraDensityFunctions
                            .elevMetersToSurfaceY(
                                orig.elevationMeters,
                                true);
                        cols[rx][rz]=
                            new TerraDensityFunctions
                            .TerrainColumn(
                                TerraDensityFunctions
                                    .TerrainType.LAND,
                                orig.elevationMeters,
                                origSY,
                                orig.latitude,
                                orig.longitude,
                                TerraDensityFunctions
                                    .InvalidReason.NONE,
                                null);
                        ht[rx][rz]=origSY;
                        osy[rx][rz]=origSY;}}}

// ── IN retryWaterIfNeeded() ───────────────────────────────
// Replace the existing method:

    public void retryWaterIfNeeded(
            WorldGenLevel lvl,ChunkAccess ch){
        long k=ck(ch.getPos().x,ch.getPos().z);
        long[] entry=waterRetryChunks.get(k);
        if(entry==null)return;
        long age=
            System.currentTimeMillis()-entry[0];
        if(age>WATER_RETRY_MAX_AGE_MS){
            waterRetryChunks.remove(k);return;}
        double cLa=
            Double.longBitsToDouble(entry[1]);
        double cLo=
            Double.longBitsToDouble(entry[2]);
        var r2=getRle();

        // Never wait for remote Overpass in a generation retry.  Subscribe the
        // chunk to the shared async geographic-tile task and return; its ready
        // queue will perform authoritative placement on the server thread.
        boolean ohmLoaded = r2.getOhmWaterIndex().isTileCached(
            r2.getOhmWaterIndex().getTileKeyPublic(cLa, cLo));
        boolean osmLoaded = r2.getOsmWaterIndex().isTileCached(
            r2.getOsmWaterIndex().getTileKeyPublic(cLa, cLo));
        if(!ohmLoaded&&!osmLoaded){
            getAsyncWaterManager().request(cLa, cLo, ch.getPos());
            return;
        }

        waterRetryChunks.remove(k);
        int cx2=ch.getPos().getMinBlockX();
        int cz2=ch.getPos().getMinBlockZ();
        int mb=ch.getMinBuildHeight();
        var d2=getDf();
        BlockPos.MutableBlockPos pos=
            new BlockPos.MutableBlockPos();
        for(int lx=0;lx<16;lx++)
            for(int lz=0;lz<16;lz++){
                int bx=cx2+lx,bz=cz2+lz;
                int sy=ch.getHeight(
                    Heightmap.Types.WORLD_SURFACE,
                    lx,lz);
                pos.set(bx,sy,bz);
                if(isStructBlock(
                        ch.getBlockState(pos)))
                    continue;
                try{
                    double[] geo=d2.toGeo(bx,bz);
                    if(geo==null)continue;
                    double lat=geo[1],lon=geo[0];
                    if(Double.isNaN(lat)
                            ||Double.isNaN(lon))
                        continue;
                    double elev=
                        d2.getElevationFast(lat,lon);
                    if(elev<=-50||elev>=5000)
                        continue;
                    var wb=r2.analyze(bx,bz,
                        lat,lon,elev);
                    if(!wb.isWater)continue;
                    int ws=wb.waterSurfaceY>0
                        ?wb.waterSurfaceY:sy;
                    int depthBlocks=
                        wb.profileDepthBlocks();
                    int fl=Math.max(mb+4,
                        ws-depthBlocks);
                    if(fl>ws-2)fl=ws-2;
                    if(fl<mb+4)fl=mb+4;
                    for(int y=fl+1;
                            y<=Math.max(ws,sy)+1;
                            y++){
                        pos.set(bx,y,bz);
                        BlockState bs=
                            ch.getBlockState(pos);
                        if(!bs.isAir()
                                &&!bs.is(
                                    Blocks.WATER))
                            ch.setBlockState(
                                pos,AIR,false);}
                    int h=TerraDensityFunctions
                        .blockHash(bx,bz);
                    BlockState floorBlock=
                        wb.isRiver()
                        ?(h%3==0?SAND:GRAVEL)
                        :(wb.edgeFactor<0.3
                            ?CLAY:GRAVEL);
                    for(int y=Math.max(mb+1,fl-2);
                            y<=fl;y++){
                        pos.set(bx,y,bz);
                        ch.setBlockState(
                            pos,floorBlock,false);}
                    for(int y=fl+1;y<=ws;y++){
                        pos.set(bx,y,bz);
                        ch.setBlockState(
                            pos,WATER,false);}
                }catch(Exception e){
                    LOGGER.debug(
                        "WaterRetry [{},{}]"
                        +" ({},{}): {}",
                        ch.getPos().x,
                        ch.getPos().z,
                        lx,lz,
                        e.getMessage());}}}

    private static final net.buildtheearth.terraminusminus.dataset.builtin.Soil SOIL_DATA =
        new net.buildtheearth.terraminusminus.dataset.builtin.Soil();

    /**
     * Maps USDA Soil Suborder from {@code soil.gz} (10800x5400) to the subsurface
     * soil profile ({@code sy-3 .. sy-1}) without conflicting with {@code EsaWorldCover}
     * on the surface block ({@code sy}) or {@code UndergroundGeology} in bedrock.
     */
    private BlockState resolveSoilSubSurfaceBlock(int x, int z, double el, int bt, double rg) {
        try {
            var d = getDf();
            if (d != null && d.isProjectionLoaded()) {
                double[] geo = d.toGeo(x, z);
                if (geo != null && Double.isFinite(geo[0]) && Double.isFinite(geo[1])
                        && geo[1] >= -90 && geo[1] <= 90 && geo[0] >= -180 && geo[0] <= 180) {
                    int soilCode = (int) Math.round(SOIL_DATA.getAsync(geo[0], geo[1]).join());
                    if (soilCode >= 5 && soilCode <= 9) { // Histosols (peat / bog soil)
                        return MUD;
                    }
                    if (soilCode >= 1 && soilCode <= 4) { // Gelisols (permafrost soil)
                        return Blocks.COARSE_DIRT.defaultBlockState();
                    }
                    if (soilCode >= 10 && soilCode <= 15) { // Spodosols (acidic conifer forest soil)
                        return Blocks.COARSE_DIRT.defaultBlockState();
                    }
                    if (soilCode >= 16 && soilCode <= 20) { // Andisols (volcanic ash soil)
                        return Blocks.ROOTED_DIRT.defaultBlockState();
                    }
                    if (soilCode >= 21 && soilCode <= 26) { // Oxisols (tropical red laterite subsoil)
                        return Blocks.COARSE_DIRT.defaultBlockState();
                    }
                    if (soilCode >= 50 && soilCode <= 56) { // Aridisols (desert subsoil)
                        return SANDSTONE;
                    }
                    if (soilCode >= 95 && soilCode <= 97) { // Shifting sand
                        return SAND;
                    }
                    if (soilCode == 98) { // Bare rock / salt
                        return STONE;
                    }
                }
            }
        } catch (Exception ignored) {}
        return TerraDensityFunctions.getSubSurfaceBlock(el, bt, rg);
    }

    // ── LAND / RIVER / LAKE / UNDERWATER ─────────────────────
    private void pLand(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,int sy,double el,int mb,
            boolean nw,int lw,int ws,int shd,int rk, BlockState mappedSurface){
        int bt=gbt(x,z);
        double rg=bt==2
            ?getDf().calculateRoughness(x,z):0;
        // STEP 4 SHORE RULE (BIOMES_GROUND_AUDIT: the COASTLINE
        // biome path is dead — classify never produces it — so
        // shores are detected here, where true water adjacency
        // is known): a land column touching water (nw) and
        // sitting just above its surface (sy vs ws) is a shore.
        //   frozen (bt=3)        -> sand + the snow layer the
        //                           snow rule below already adds
        //   wetland at sea level -> mud (mangrove shore)
        //   steep or rough coast -> gravel (stony shore)
        //   otherwise            -> sand (beach)
        // Dirt paths (bt=11) keep their surface. Only the top
        // and sub-surface blocks change; deep fill is untouched.
        BlockState shoreTop=null,shoreSub=null;
        if(shd>=1&&shd<=4&&ws>mb&&sy>SL-2&&sy-ws>=-1
            &&sy-ws<=6&&bt!=11){
            if(bt==3){shoreTop=SAND;shoreSub=SAND;}
            else if(bt==4&&sy<=SL+3&&shd==1){
                shoreTop=MUD;shoreSub=MUD;}
            else{
                boolean stony=false;
                if(shd==1){
                    double srg=bt==2?rg
                        :getDf().calculateRoughness(x,z);
                    stony=sy-ws>=5||srg>0.4;}
                if(stony){shoreTop=GRAVEL;shoreSub=GRAVEL;}
                else{shoreTop=SAND;shoreSub=SAND;}}
            if(shoreDbg.getAndIncrement()<20)
                LOGGER.info("SHORE [{},{}]: {} top sy={} "
                    +"waterSurface={} bt={} dist={} "
                    +"(Step 4 shore rule)",
                    x,z,shoreTop==SAND?"sand"
                        :shoreTop==MUD?"mud":"stony gravel",
                    sy,ws,bt,shd);}
        fillRegionalRock(c,p,x,z,sy,mb,true);
        if(nw&&sy-lw>4&&lw>MY+10){
            int ff=Math.max(mb+1,lw-2);
            int ft=Math.min(sy-8,lw+FMAW);
            for(int y=ff;y<=ft;y++){p.set(x,y,z);
                if(c.getBlockState(p).isAir())
                    c.setBlockState(p,
                        y<=0?DEEPSLATE:STONE,false);}}
        for(int y=Math.max(mb+1,sy-10);y<=sy-8;y++){
            p.set(x,y,z);
            if(c.getBlockState(p).isAir())
                c.setBlockState(p,STONE,false);}
        var db=TerraDensityFunctions
            .getDeepSubBlock(bt,rg);
        for(int y=Math.max(mb+1,sy-7);y<=sy-4;y++){
            p.set(x,y,z);
            c.setBlockState(p,db,false);}
        // Step 5: steep/rough ground shows bare rock (gorge
        // walls, broken slopes) whatever the flat palette
        // says. rk = height range over the 5x5 around this
        // column in the terraced height grid (>=6 means a
        // sustained steep slope). The shore rule above
        // keeps precedence on beaches; mesa (2), snow (3),
        // beach (9) and paths (11) keep their own surfaces.
        boolean rocky=shoreTop==null&&rk>=6
            &&(bt==0||bt==1||bt==4||bt==5||bt==6||bt==7);
        BlockState rockTop=bt==1?SANDSTONE
            :bt==7?Blocks.RED_SANDSTONE.defaultBlockState()
            :STONE;
        var sb=mappedSurface!=null?mappedSurface:shoreSub!=null?shoreSub
            :rocky?rockTop
            :resolveSoilSubSurfaceBlock(x,z,el,bt,rg);
        for(int y=Math.max(mb+1,sy-3);y<sy;y++){
            p.set(x,y,z);
            c.setBlockState(p,sb,false);}
        var sf=mappedSurface!=null?mappedSurface:shoreTop!=null?shoreTop
            :rocky?rockTop
            :getSurfaceBlock(bt,el,rg,x,z);
        p.set(x,sy,z);c.setBlockState(p,sf,false);
        if(sy+1<=XY&&(bt==3||el>4500
                ||(el>4000&&bt!=1))){
            p.set(x,sy+1,z);
            c.setBlockState(p,SNOW,false);}
        if(mappedSurface==null&&sy+1<=XY){
            int h=TerraDensityFunctions.blockHash(x,z);
            switch(bt){
                case 1->{
                    if(h%40==0){p.set(x,sy+1,z);
                        c.setBlockState(p,DBUSH,false);}
                    else if(h%120==0){
                        int ht2=1+(h%3);
                        for(int cy=1;
                                cy<=ht2&&sy+cy<=XY;
                                cy++){
                            p.set(x,sy+cy,z);
                            c.setBlockState(p,
                                CACTUS,false);}}}
                case 2->{
                    if(rg>0.4){if(h%25==0){
                        p.set(x,sy+1,z);
                        c.setBlockState(p,DBUSH,
                            false);}}
                    else if(h%20==0&&sf==RED_SAND){
                        p.set(x,sy+1,z);
                        c.setBlockState(p,DBUSH,
                            false);}}}}
        if(sy<SL){
            if(bt==9){
                for(int y=sy+1;y<=SL;y++){
                    p.set(x,y,z);
                    c.setBlockState(p,WATER,false);}}
            else{for(int y=sy+1;y<=SL+1;y++){
                p.set(x,y,z);
                if(c.getBlockState(p)
                        .is(Blocks.WATER))
                    c.setBlockState(p,AIR,false);}}}}
    private void pLand(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,int sy,double el,int mb){
        pLand(c,p,x,z,sy,el,mb,false,sy,sy,99,0,null);}

    private void pRiver(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,
            TerraDensityFunctions.TerrainColumn cl,
            int sf,int ws,int mb){
        int fl=Math.max(mb+4,sf);
        if(fl>ws-2)fl=ws-2;if(fl<mb+4)fl=mb+4;
        fillRegionalRock(c,p,x,z,fl,mb,false);
        for(int y=Math.max(mb+1,fl-5);y<=fl-3;y++){
            p.set(x,y,z);
            c.setBlockState(p,STONE,false);}
        int h=TerraDensityFunctions.blockHash(x,z);
        var bd=h%3==0?SAND:GRAVEL;
        for(int y=Math.max(mb+1,fl-2);y<=fl;y++){
            p.set(x,y,z);
            c.setBlockState(p,bd,false);}
        for(int y=fl+1;y<=ws;y++){
            p.set(x,y,z);
            c.setBlockState(p,WATER,false);}
        if(ws-fl>=3&&ws-fl<=5&&h%8==0){
            p.set(x,fl+1,z);
            c.setBlockState(p,SEAGRASS,false);}}

    private void pLake(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,
            TerraDensityFunctions.TerrainColumn cl,
            int sf,int ws,int mb){
        WaterBodyInfo wb=cl.waterBody;
        int fl=Math.max(mb+4,sf);
        if(fl>ws-2)fl=ws-2;if(fl<mb+4)fl=mb+4;
        fillRegionalRock(c,p,x,z,fl,mb,false);
        for(int y=Math.max(mb+1,fl-5);y<=fl-4;y++){
            p.set(x,y,z);
            c.setBlockState(p,STONE,false);}
        int h=TerraDensityFunctions.blockHash(x,z);
        double eg=wb!=null?wb.edgeFactor:0.5;
        var bd=eg<0.3?CLAY:eg<0.6
            ?(h%2==0?CLAY:GRAVEL)
            :(h%3==0?SAND:GRAVEL);
        for(int y=Math.max(mb+1,fl-3);y<=fl;y++){
            p.set(x,y,z);
            c.setBlockState(p,bd,false);}
        for(int y=fl+1;y<=ws;y++){
            p.set(x,y,z);
            c.setBlockState(p,WATER,false);}
        int wd=ws-fl;
        if(wd>=3&&wd<=4&&h%6==0){
            p.set(x,fl+1,z);
            c.setBlockState(p,SEAGRASS,false);}
        else if(wd>=4&&wd<=6&&h%10==0){
            p.set(x,fl+1,z);
            c.setBlockState(p,TSGL,false);
            if(fl+2<=ws){p.set(x,fl+2,z);
                c.setBlockState(p,TSGU,false);}}}

    private void pUW(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,int fy,double el,int mb){
        double dp=Math.abs(el);
        fillRegionalRock(c,p,x,z,fy,mb,false);
        for(int y=Math.max(mb+1,fy-3);y<=fy-1;y++){
            p.set(x,y,z);
            c.setBlockState(p,DIRT,false);}
        // Step 5: varied sea floor (was 100% gravel).
        // Warm shallow shelf gets sand patches like the
        // beach continuing underwater; deep floor mixes in
        // dirt patches. Coral/seagrass logic in pUWD is
        // untouched (it decorates or replaces this top).
        int pm=patchHash(x,z);
        BlockState floorTop;
        if(dp<60) floorTop=pm<50?SAND:GRAVEL;
        else if(dp<250) floorTop=pm<25?SAND:GRAVEL;
        else floorTop=pm<20?DIRT:GRAVEL;
        p.set(x,fy,z);
        c.setBlockState(p,floorTop,false);
        int ws=pUWD(c,p,x,z,fy,dp);
        for(int y=ws;y<=SL;y++){
            p.set(x,y,z);
            c.setBlockState(p,WATER,false);}}

    private static final net.buildtheearth.terraminusminus.dataset.builtin.Climate.Temperature CORAL_CLIMATE_TEMP =
        new net.buildtheearth.terraminusminus.dataset.builtin.Climate.Temperature();

    public static boolean isCoralReefClimate(double lat, double meanAnnualTempC) {
        return Double.isFinite(lat) && Math.abs(lat) <= 30.0
            && Double.isFinite(meanAnnualTempC) && meanAnnualTempC >= 20.0;
    }

    private boolean allowCoralReefAt(int x, int z) {
        try {
            double[] geo = getDf().toGeo(x, z);
            if (geo == null || geo.length < 2) return false;
            double lon = geo[0], lat = geo[1];
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lat) > 30.0) {
                return false;
            }
            double temp = CORAL_CLIMATE_TEMP.getAsync(lon, lat).join();
            return isCoralReefClimate(lat, temp);
        } catch (Exception ignored) {
            return false;
        }
    }

    private int pUWD(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,int fy,double dp){
        int h=TerraDensityFunctions.blockHash(x,z);
        int ch2=h%100,ws=fy+1;
        var zn=TerraDensityFunctions.OceanZone
            .fromDepth(dp);
        switch(zn){
            case COASTAL->{
                if(ch2<25&&fy+1<=SL){
                    p.set(x,fy+1,z);
                    c.setBlockState(p,SEAGRASS,false);
                    ws=fy+2;}
                else if(ch2<35&&fy+2<=SL){
                    p.set(x,fy+1,z);
                    c.setBlockState(p,TSGL,false);
                    p.set(x,fy+2,z);
                    c.setBlockState(p,TSGU,false);
                    ws=fy+3;}
                else if(ch2<45&&fy+1<=SL&&allowCoralReefAt(x,z)){
                    p.set(x,fy,z);
                    c.setBlockState(p,
                        TerraDensityFunctions
                        .getRandomCoralBlock(h),false);
                    p.set(x,fy+1,z);
                    c.setBlockState(p,
                        TerraDensityFunctions
                        .getRandomCoral(h>>4),false);
                    ws=fy+2;}}
            case SHELF->{
                if(ch2<25){
                    ws=pKelp(c,p,x,z,fy,h);}
                else if(ch2<40&&fy+1<=SL){
                    p.set(x,fy+1,z);
                    c.setBlockState(p,SEAGRASS,false);
                    ws=fy+2;}
                else if(ch2<48&&fy+1<=SL&&allowCoralReefAt(x,z)){
                    p.set(x,fy,z);
                    c.setBlockState(p,
                        TerraDensityFunctions
                        .getRandomCoralBlock(h),false);
                    p.set(x,fy+1,z);
                    c.setBlockState(p,
                        TerraDensityFunctions
                        .getRandomCoral(h>>4),false);
                    ws=fy+2;}}
            case SLOPE->{
                if(ch2<8&&dp<500){
                    ws=pKelp(c,p,x,z,fy,h);}
                else if(ch2<15&&dp<400&&fy+1<=SL){
                    p.set(x,fy+1,z);
                    c.setBlockState(p,SEAGRASS,false);
                    ws=fy+2;}}
            default->{}}
        return Math.min(ws,SL+1);}

    private int pKelp(ChunkAccess c,
            BlockPos.MutableBlockPos p,
            int x,int z,int fy,int h){
        int wa=SL-fy;
        int mx=Math.max(1,
            Math.min(5+(h%22),wa-2));
        for(int k=1;k<=mx;k++){
            int ky=fy+k;if(ky>SL)break;
            p.set(x,ky,z);
            c.setBlockState(p,k<mx
                ?Blocks.KELP_PLANT.defaultBlockState()
                :Blocks.KELP.defaultBlockState(),
                false);}
        return fy+mx+1;}

    // ── HEIGHT / COLUMN ───────────────────────────────────────
    @Override
    public int getBaseHeight(int x,int z,
            Heightmap.Types t,LevelHeightAccessor l,
            RandomState r){
        try{var c=getDf().classify(x,z);
            if(c.type==TerraDensityFunctions
                    .TerrainType.LAND)
                return Math.min(c.surfaceY+1,XY);}
        catch(Exception ig){}return SL+1;}
    @Override
    public NoiseColumn getBaseColumn(int x,int z,
            LevelHeightAccessor l,RandomState r){
        BlockState[] s=new BlockState[GD];
        Arrays.fill(s,STONE);
        return new NoiseColumn(MY,s);}

    // ── F3 DEBUG ──────────────────────────────────────────────
    @Override
    public void addDebugScreenInfo(List<String> info,
            RandomState rs,BlockPos bp){
        try{
            var d=getDf();var rl=getRle();
            var tb=getTerraBiomes();
            var esa=getWorldCover();
            var cl=d.classify(bp.getX(),bp.getZ());
            info.add(String.format(
                "[Terra++] proj:%s zoom:%d "
                +"Y:[%d,%d] src:%s",
                projectionName,zoom,MY,XY,
                activeSource));
            if(worldConfig.timeEnabled){
                int yr=TerraTimeManager.getCurrentYear();
                int sc=TerraTimeManager.getTimeScale();
                String era=
                    TerraTimeManager.getEraName(yr);
                String fmt=
                    TerraTimeManager.formatYear(yr);
                info.add(String.format(
                    "[Terra++] year:%s era:%s speed:%dx",
                    fmt,era,sc));
                if(worldConfig.ohmEnabled
                        &&ohmIndex!=null)
                    info.add(String.format(
                        "[Terra++] ohm:t=%d q=%d %s",
                        ohmIndex.getCacheSize(),
                        ohmIndex.getTotalQueries(),
                        ohmIndex.isEnabled()
                            ?"":"[OFF]"));}
            info.add(String.format(
                "[Terra++] lat:%.6f lon:%.6f",
                cl.latitude,cl.longitude));
            info.add(String.format(
                "[Terra++] elev:%.1fm type:%s surfY:%d",
                cl.elevationMeters,cl.type,
                cl.surfaceY));
            if(cl.invalidReason!=TerraDensityFunctions
                    .InvalidReason.NONE)
                info.add("[Terra++] warn: "
                    +cl.invalidReason.message);
            var wcClass=esa.getClassBlocking(
                cl.latitude,cl.longitude,500);
            info.add(String.format(
                "[Terra++] worldcover:%s loaded:%s",
                wcClass.displayName,
                esa.isTileLoaded(
                    cl.latitude,cl.longitude)));
            if(tb!=null
                    &&!Double.isNaN(cl.latitude)
                    &&!Double.isNaN(cl.longitude)
                    &&cl.latitude!=0
                    &&cl.longitude!=0){
                int bt=tb.getBiomeTypeCode(
                    cl.latitude,cl.longitude,
                    cl.elevationMeters,wcClass);
                String[] tn={"default","desert","mesa",
                    "frozen","swamp","savanna",
                    "shrubland","bare-hot","urban",
                    "beach"};
                String nm=bt>=0&&bt<tn.length
                    ?tn[bt]:"unknown";
                var bi=tb.classifyAt(cl.latitude,
                    cl.longitude,cl.elevationMeters,
                    wcClass);
                double rg=bt==2
                    ?d.calculateRoughness(
                        bp.getX(),bp.getZ()):0;
                info.add(String.format(
                    "[Terra++] biome:%s surf:%s "
                    +"rough:%.2f",
                    bi!=null?bi.toString():"null",
                    nm,rg));}
            if(cl.waterBody!=null
                    &&cl.waterBody.isWater){
                var wb=cl.waterBody;
                info.add(String.format(
                    "[Terra++] %s w:%dm d:%dblk "
                    +"e:%.2f sY:%d bsl:%s %s%s",
                    wb.type,wb.widthMeters,
                    wb.profileDepthBlocks(),
                    wb.edgeFactor,wb.waterSurfaceY,
                    wb.isBelowSeaLevel(),wb.source,
                    wb.name!=null
                        ?" \""+wb.name+"\"":""));}
            else if(worldConfig.waterBodies
                &&cl.type==TerraDensityFunctions
                    .TerrainType.LAND
                &&cl.elevationMeters>WEM
                &&cl.elevationMeters<5500){
                var wb=rl.analyze(bp.getX(),bp.getZ(),
                    cl.latitude,cl.longitude,
                    cl.elevationMeters);
                if(wb.isWater)info.add(String.format(
                    "[Terra++] %s w:%dm d:%dblk "
                    +"e:%.2f sY:%d %s%s",
                    wb.type,wb.widthMeters,
                    wb.profileDepthBlocks(),
                    wb.edgeFactor,wb.waterSurfaceY,
                    wb.source,
                    wb.name!=null
                        ?" \""+wb.name+"\"":""));
                else if(wb.isBank())
                    info.add(String.format(
                    "[Terra++] BANK %s %.1fm%s",
                    wb.type,wb.edgeFactor-1.0,
                    wb.name!=null
                        ?" \""+wb.name+"\"":""));}
            if(cl.type==TerraDensityFunctions
                    .TerrainType.OCEAN
                ||cl.type==TerraDensityFunctions
                    .TerrainType.SHALLOW_WATER){
                double dp=Math.abs(cl.elevationMeters);
                var zn=TerraDensityFunctions.OceanZone
                    .fromDepth(dp);
                int ns=ofn(bp.getX(),bp.getZ(),dp);
                int nf=Math.max(MY+4,
                    Math.min(SL-1,cl.surfaceY+ns));
                info.add(String.format(
                    "[Terra++] depth:%.0fm base:Y=%d "
                    +"noise:%+d floor:Y=%d zone:%s",
                    dp,cl.surfaceY,ns,nf,
                    zn.displayName));}
            else if(cl.type==TerraDensityFunctions
                    .TerrainType.LAND)
                info.add(String.format(
                    "[Terra++] real:%.0fm above_sea:%d",
                    cl.elevationMeters,
                    cl.surfaceY-SL));
            else if(cl.type==TerraDensityFunctions
                    .TerrainType.BELOW_SEA_WATER)
                info.add(String.format(
                    "[Terra++] bsw: elev:%.0fm sY:%d",
                    cl.elevationMeters,cl.surfaceY));
            if(worldConfig.hasAnyStructures()
                    &&structureIndex!=null)
                info.add(String.format(
                    "[Terra++] osm: t:%d q:%d%s",
                    structureIndex.getCacheSize(),
                    structureIndex.getTotalQueries(),
                    structureIndex.isEnabled()
                        ?"":" [OFF]"));
            var ov=overtureIndex;
            if(ov!=null)info.add(String.format(
                "[Terra++] ms: t:%d q:%d b:%d %s%s",
                ov.getCacheSize(),
                ov.getTotalQueries(),
                ov.getTotalBuildings(),
                worldConfig.overtureSupplement
                    ?"supp":"repl",
                ov.isEnabled()?"":" [OFF]"));
            var am=asyncManager;
            if(am!=null)info.add(String.format(
                "[Terra++] async: p:%d c:%d r:%d s:%d",
                am.getPendingCount(),
                am.getCompletedCount(),
                am.getTotalRetries(),
                am.getTotalSuccesses()));
            var pq=placementQueue;
            if(pq!=null)info.add(String.format(
                "[Terra++] queue: a:%d d:%d p:%d",
                pq.getActiveQueueSize(),
                pq.getDeferredSize(),
                pq.getTotalPlaced()));
            if(StructureTickHandler.isInitialized())
                info.add(String.format(
                    "[Terra++] tick: c:%d b:%d w:%d",
                    StructureTickHandler
                        .getTotalChunksPlaced(),
                    StructureTickHandler
                        .getTotalBlocksPlaced(),
                    StructureTickHandler
                        .getWaitingMapSize()));
            info.add(String.format(
                "[Terra++] track: t:%d s:%d "
                +"wr:%d veg:%d str:%d",
                terrChunks.size(),strChunks.size(),
                waterRetryChunks.size(),
                refreshQueue.size(),
                structureRefreshQueue.size()));
            info.add(String.format(
                "[Terra++] pidx: gen=%d loaded=%d "
                +"regions=%d dirty=%d lastYear=%d",
                PersistentChunkRefreshIndex
                    .getGeneration(),
                PersistentChunkRefreshIndex
                    .getLoadedChunkCount(),
                PersistentChunkRefreshIndex
                    .getRegionCacheSize(),
                PersistentChunkRefreshIndex
                    .getDirtyRegionCount(),
                PersistentChunkRefreshIndex
                    .getLastJumpYear()));
            var sb=new StringBuilder(
                "[Terra++] feat:");
            if(worldConfig.buildings)sb.append(" bld");
            if(worldConfig.roads)sb.append(" rd");
            if(worldConfig.railways)sb.append(" rl");
            if(worldConfig.bridges)sb.append(" br");
            if(worldConfig.walls)sb.append(" wl");
            if(worldConfig.gardens)sb.append(" pk");
            if(worldConfig.landuse)sb.append(" lu");
            if(worldConfig.streetLights)
                sb.append(" lt");
            if(worldConfig.overtureBuildings)
                sb.append(" ms");
            if(worldConfig.timeEnabled)
                sb.append(" time");
            if(worldConfig.ohmEnabled)
                sb.append(" ohm");
            sb.append(" d=")
                .append(worldConfig.buildingDetail);
            info.add(sb.toString());
            info.add(String.format(
                "[Terra++] wc: headers=%d iTiles=%d "
                +"results=%d q=%d hits=%d s3=%d %s",
                esa.getTileCacheSize(),
                esa.getResultCacheSize(),
                esa.getResultCacheSize(),
                esa.getTotalQueries(),
                esa.getCacheHits(),
                esa.getS3Fetches(),
                esa.isEnabled()?"":" [OFF]"));
           // ── IN addDebugScreenInfo() ───────────────────────────────
// Replace the existing water tile debug line:

            info.add(String.format(
                "[Terra++] tile:%d elev:%d "
                +"water(osm):%d osm:%d/%d%s "
                +"water(ohm):%d ohm:%d/%d%s",
                d.getCacheSize(),
                d.getElevationCacheSize(),
                rl.getOsmCacheSize(),
                rl.getOsmCacheSize(),
                rl.getOsmTotalQueries(),
                rl.isOsmEnabled()?"":" [OFF]",
                rl.getOhmCacheSize(),
                rl.getOhmCacheSize(),
                rl.getOhmTotalQueries(),
                rl.isOhmEnabled()?"":" [OFF]"));
        }catch(Exception e){
            info.add("[Terra++] err:"
                +e.getMessage());}}
}                                