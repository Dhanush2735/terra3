package net.buildtheearth.terraplusplus.generator.osm;

import net.buildtheearth.terraplusplus.generator.historical.GeneratedBlockOwnershipIndex;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Compact per-chunk palette & column-elevation ledger linking every generated column's
 * exact real-world elevation ({@code meters}, {@code groundY}, {@code waterY}) and every
 * placed structure block back to its originating dataset ({@code OSM} {@code node}/{@code way}/
 * {@code relation}, {@code Overture}, {@code VIDA}, or {@code Microsoft}).
 *
 * <p>Format {@code VERSION = 3} adds a DEFLATE-compressed {@code 16x16} column elevation grid
 * per chunk (~140 bytes compressed) alongside the sparse 3D structure palette while remaining
 * 100% backward-compatible with {@code V1} and {@code V2} region files.
 */
@Mod.EventBusSubscriber(modid = "terraplusplus")
public final class OsmBlockAttributionIndex {
    private static final Logger LOGGER = LogManager.getLogger("Terra++OsmAttr");
    private static final int MAGIC = 0x54504F41; // "TPOA"
    private static final int VERSION_V1_RAW = 1;
    private static final int VERSION_V2_DEFLATE = 2;
    private static final int VERSION = 3;
    private static final int HAS_VERTEX_NODE_FLAG = 0x8000;
    private static final int FEATURE_INDEX_MASK = 0x7FFF;
    private static final int REGION_BITS = 5;
    private static final int REGION_MASK = (1 << REGION_BITS) - 1;
    private static final int Y_BIAS = 2048;
    private static final int MAX_CACHED_REGIONS = 64;
    private static final int FLUSH_INTERVAL_TICKS = 200;
    private static int flushTickCounter = 0;
    public static final short NO_WATER_Y = Short.MIN_VALUE;
    public static final int NO_ELEV_CM = Integer.MIN_VALUE;

    public record FeatureRecord(
            long osmId,
            String osmElementType,
            String structureType,
            String subType,
            String name,
            long startNodeId,
            long endNodeId,
            Map<String, String> tags) {

        public boolean isRealOsmElement() {
            if (osmId <= 0L) return false;
            if (osmElementType == null) return true;
            String t = osmElementType.toLowerCase(java.util.Locale.ROOT);
            return "node".equals(t) || "way".equals(t) || "relation".equals(t) || t.isEmpty();
        }

        public String osmUrl() {
            if (!isRealOsmElement()) return null;
            String t = (osmElementType == null || osmElementType.isBlank()) ? "way" : osmElementType;
            return "https://www.openstreetmap.org/" + t + "/" + osmId;
        }
    }

    public record BlockEntry(
            short featureIndex,
            int placedStateId,
            long vertexNodeId) {}

    public record ColumnElevation(
            int groundY,
            int waterY,
            double elevationMeters) {

        public boolean hasWater() {
            return waterY > NO_WATER_Y;
        }

        public int deltaAboveGround(int blockY) {
            return blockY - groundY;
        }
    }

    public record LookupResult(
            BlockPos pos,
            FeatureRecord feature,
            long vertexNodeId,
            int placedStateId,
            boolean modifiedByPlayer) {}

    public record PendingWrite(
            int localPosKey,
            int stateId,
            boolean isAir,
            OsmStructureIndex.OsmStructure structure,
            long vertexNodeId) {}

    public static int stateIdOf(BlockState state) {
        if (state == null || state.isAir()) return 0;
        int id = Block.getId(state);
        if (id > 0) return id;
        int h = state.toString().hashCode() & 0x7FFFFFFF;
        return h == 0 ? 1 : h;
    }

    private static final class ChunkLedger {
        final List<FeatureRecord> palette = new ArrayList<>();
        final Map<Long, Short> paletteByKey = new HashMap<>();
        final Map<Integer, BlockEntry> blocks = new HashMap<>();
        boolean hasTerrainGrid = false;
        short[] groundY;
        short[] waterY;
        int[] elevCm;

        synchronized short internFeature(FeatureRecord rec) {
            long key = rec.osmId() != 0L
                ? (rec.osmId() ^ ((long) rec.osmElementType().hashCode() << 48)
                    ^ ((long) rec.structureType().hashCode() << 32))
                : (((long) rec.structureType().hashCode() << 32)
                    ^ (rec.name() != null ? rec.name().hashCode() : 0)
                    ^ rec.tags().hashCode());
            Short existing = paletteByKey.get(key);
            if (existing != null) return existing;
            if (palette.size() >= FEATURE_INDEX_MASK) {
                return (short) (palette.size() - 1);
            }
            short idx = (short) palette.size();
            palette.add(rec);
            paletteByKey.put(key, idx);
            return idx;
        }

        boolean isCompletelyEmpty() {
            return blocks.isEmpty() && !hasTerrainGrid;
        }
    }

    private static final class RegionData {
        final int rx, rz;
        final ConcurrentHashMap<Integer, ChunkLedger> chunks = new ConcurrentHashMap<>();
        volatile boolean dirty = false;
        volatile long lastAccessMs = System.currentTimeMillis();

        RegionData(int rx, int rz) {
            this.rx = rx;
            this.rz = rz;
        }
    }

    private static final Object IO_LOCK = new Object();
    private static volatile Path worldRoot;
    private static volatile Path regionsDir;
    private static final ConcurrentHashMap<Long, RegionData> regions = new ConcurrentHashMap<>();

    private OsmBlockAttributionIndex() {}

    public static void ensureWorld(ServerLevel level) {
        if (level == null || level.dimension() != Level.OVERWORLD) return;
        setWorldRoot(level.getServer().getWorldPath(LevelResource.ROOT));
    }

    public static void setWorldRoot(Path root) {
        if (root == null) return;
        if (root.equals(worldRoot) && regionsDir != null) return;
        synchronized (IO_LOCK) {
            if (root.equals(worldRoot) && regionsDir != null) return;
            flushAll();
            regions.clear();
            worldRoot = root;
            regionsDir = root.resolve("data").resolve("terra_osm_attribution").resolve("regions");
            try {
                Files.createDirectories(regionsDir);
            } catch (Exception e) {
                LOGGER.warn("Could not create OSM attribution dir: {}", e.getMessage());
            }
        }
    }

    /** Clears all in-memory state (used on test resets or world switch). */
    public static void clearMemoryForTests() {
        synchronized (IO_LOCK) {
            regions.clear();
            worldRoot = null;
            regionsDir = null;
        }
    }

    public static int packLocalPos(int bx, int y, int bz) {
        int lx = bx & 15;
        int lz = bz & 15;
        int py = Math.max(0, Math.min(4095, y + Y_BIAS));
        return (lx << 20) | (lz << 16) | py;
    }

    public static BlockPos unpackWorldPos(int chunkX, int chunkZ, int localKey) {
        int lx = (localKey >>> 20) & 15;
        int lz = (localKey >>> 16) & 15;
        int y = (localKey & 0xFFFF) - Y_BIAS;
        return new BlockPos((chunkX << 4) + lx, y, (chunkZ << 4) + lz);
    }

    public static int columnIndex(int bx, int bz) {
        return ((bx & 15) << 4) | (bz & 15);
    }

    public static FeatureRecord toFeatureRecord(OsmStructureIndex.OsmStructure s) {
        String elemType = s.osmElementType != null ? s.osmElementType : (s.osmId < 0L ? "overture" : "way");
        String stType = s.type != null ? s.type.name() : "UNKNOWN";
        String sub = s.subType != null ? s.subType : "";
        String nm = s.name != null ? s.name : "";
        long startNid = (s.nodes != null && s.nodes.length > 0) ? s.nodes[0].nodeId : 0L;
        long endNid = (s.nodes != null && s.nodes.length > 1) ? s.nodes[s.nodes.length - 1].nodeId : startNid;
        Map<String, String> tags = s.rawTags != null ? s.rawTags : Map.of();
        return new FeatureRecord(s.osmId, elemType, stType, sub, nm, startNid, endNid, tags);
    }

    /**
     * Records the authoritative 16x16 DEM elevation (in cm), terrain groundY, and waterY
     * for {@code chunkPos} so every block in the chunk has O(1) elevation & ground-Y reference.
     */
    public static void recordChunkElevation(
            ServerLevel level,
            ChunkPos chunkPos,
            short[] groundY,
            short[] waterY,
            int[] elevCm) {
        if (chunkPos == null || groundY == null || groundY.length < 256) return;
        ensureWorld(level);
        RegionData reg = getOrLoadRegion(chunkPos.x >> REGION_BITS, chunkPos.z >> REGION_BITS);
        int cIdx = chunkLocalIndex(chunkPos.x, chunkPos.z);
        ChunkLedger ledger = reg.chunks.computeIfAbsent(cIdx, k -> new ChunkLedger());
        synchronized (ledger) {
            ledger.groundY = Arrays.copyOf(groundY, 256);
            if (waterY != null && waterY.length >= 256) {
                ledger.waterY = Arrays.copyOf(waterY, 256);
            } else {
                ledger.waterY = new short[256];
                Arrays.fill(ledger.waterY, NO_WATER_Y);
            }
            ledger.elevCm = (elevCm != null && elevCm.length >= 256)
                ? Arrays.copyOf(elevCm, 256)
                : new int[256];
            ledger.hasTerrainGrid = true;
        }
        reg.dirty = true;
        reg.lastAccessMs = System.currentTimeMillis();
        evictOldRegionsIfNeeded();
    }

    public static ColumnElevation lookupElevation(ServerLevel level, int bx, int bz) {
        ensureWorld(level);
        return lookupElevation(bx, bz);
    }

    public static ColumnElevation lookupElevation(int bx, int bz) {
        int cx = bx >> 4;
        int cz = bz >> 4;
        RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
        if (ledger == null) return null;
        int idx = columnIndex(bx, bz);
        synchronized (ledger) {
            if (!ledger.hasTerrainGrid || ledger.groundY == null) return null;
            int gy = ledger.groundY[idx];
            int wy = ledger.waterY != null ? ledger.waterY[idx] : NO_WATER_Y;
            double em = ledger.elevCm != null ? (ledger.elevCm[idx] / 100.0) : Double.NaN;
            return new ColumnElevation(gy, wy, em);
        }
    }

    /** Returns a snapshot of the 256 ground-Y values for chunk (cx, cz), or null if unrecorded. */
    public static short[] getChunkGroundY(int cx, int cz) {
        RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
        if (ledger == null) return null;
        synchronized (ledger) {
            return (ledger.hasTerrainGrid && ledger.groundY != null)
                ? Arrays.copyOf(ledger.groundY, 256) : null;
        }
    }

    public static void recordChunkElevation(
            ChunkPos chunkPos,
            short[] groundY,
            short[] waterY,
            int[] elevCm) {
        recordChunkElevation(null, chunkPos, groundY, waterY, elevCm);
    }

    public static int clearProvisionalBlocksInChunk(ServerLevel level, int cx, int cz) {
        return clearProvisionalBlocksInChunk(level, new ChunkPos(cx, cz));
    }

    /**
     * Removes provisional ("appetizer") negative-ID attributions in {@code chunkPos} right before
     * live OSM structures replace them, keeping terrain elevation & real OSM blocks intact.
     */
    public static int clearProvisionalBlocksInChunk(ServerLevel level, ChunkPos chunkPos) {
        if (chunkPos == null) return 0;
        ensureWorld(level);
        RegionData reg = getOrLoadRegion(chunkPos.x >> REGION_BITS, chunkPos.z >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(chunkPos.x, chunkPos.z));
        if (ledger == null) return 0;
        int removed = 0;
        synchronized (ledger) {
            var it = ledger.blocks.entrySet().iterator();
            while (it.hasNext()) {
                BlockEntry be = it.next().getValue();
                int idx = be.featureIndex();
                if (idx < 0 || idx >= ledger.palette.size()) continue;
                FeatureRecord fr = ledger.palette.get(idx);
                if (fr.osmId() < 0L || "overture".equalsIgnoreCase(fr.osmElementType())
                        || "overture_provisional".equalsIgnoreCase(fr.osmElementType())) {
                    it.remove();
                    removed++;
                }
            }
        }
        if (removed > 0) reg.dirty = true;
        return removed;
    }

    /**
     * Commits captured block placements for {@code chunkPos} into the attribution ledger,
     * always preserving any recorded 16x16 terrain elevation blueprint on the chunk.
     */
    public static void commitChunkWrites(
            ServerLevel level,
            ChunkPos chunkPos,
            List<PendingWrite> writes,
            boolean replaceExistingChunk) {
        if (chunkPos == null || writes == null || writes.isEmpty()) return;
        ensureWorld(level);
        RegionData reg = getOrLoadRegion(chunkPos.x >> REGION_BITS, chunkPos.z >> REGION_BITS);
        int cIdx = chunkLocalIndex(chunkPos.x, chunkPos.z);
        ChunkLedger ledger = reg.chunks.computeIfAbsent(cIdx, k -> new ChunkLedger());

        Map<OsmStructureIndex.OsmStructure, Short> localStructCache = new java.util.IdentityHashMap<>();

        synchronized (ledger) {
            if (replaceExistingChunk) {
                ledger.blocks.clear();
                ledger.palette.clear();
                ledger.paletteByKey.clear();
            }
            for (PendingWrite w : writes) {
                if (w.isAir() || w.stateId() == 0) {
                    ledger.blocks.remove(w.localPosKey());
                    continue;
                }
                if (w.structure() == null) continue;
                Short pIdx = localStructCache.get(w.structure());
                if (pIdx == null) {
                    pIdx = ledger.internFeature(toFeatureRecord(w.structure()));
                    localStructCache.put(w.structure(), pIdx);
                }
                ledger.blocks.put(
                    w.localPosKey(),
                    new BlockEntry(pIdx, w.stateId(), w.vertexNodeId()));
            }
            if (ledger.isCompletelyEmpty()) {
                reg.chunks.remove(cIdx);
            }
        }
        reg.dirty = true;
        reg.lastAccessMs = System.currentTimeMillis();
        evictOldRegionsIfNeeded();
    }

    public static LookupResult lookup(ServerLevel level, BlockPos pos) {
        if (pos == null) return null;
        ensureWorld(level);
        BlockState cur = level != null ? level.getBlockState(pos) : null;
        return lookup(pos, cur);
    }

    public static LookupResult lookup(BlockPos pos, BlockState currentState) {
        if (pos == null) return null;
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
        if (ledger == null) return null;
        int lKey = packLocalPos(pos.getX(), pos.getY(), pos.getZ());
        synchronized (ledger) {
            BlockEntry entry = ledger.blocks.get(lKey);
            if (entry == null) return null;
            int idx = entry.featureIndex();
            if (idx < 0 || idx >= ledger.palette.size()) return null;
            FeatureRecord rec = ledger.palette.get(idx);
            boolean modified = currentState != null
                && stateIdOf(currentState) != entry.placedStateId();
            return new LookupResult(pos.immutable(), rec, entry.vertexNodeId(), entry.placedStateId(), modified);
        }
    }

    /**
     * READ-ONLY: how many blocks attribution has on record for this chunk.
     * Used to tell "nothing was ever placed here" apart from "blocks are here
     * but the ownership list is missing" - the second one must never be
     * force-refreshed, because the refresh could not clear what it cannot see.
     */
    public static int recordedBlocks(ServerLevel level, int cx, int cz) {
        ensureWorld(level);
        RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
        if (ledger == null) return 0;
        synchronized (ledger) { return ledger.blocks.size(); }
    }

    /** Every chunk that still holds block records: {cx, cz, blockCount}. */
    public static List<int[]> chunksWithBlocks() {
        List<int[]> out = new ArrayList<>();
        for (RegionData reg : regions.values()) {
            for (Map.Entry<Integer, ChunkLedger> e : reg.chunks.entrySet()) {
                ChunkLedger cl = e.getValue();
                if (cl == null) continue;
                int size;
                synchronized (cl) { size = cl.blocks.size(); }
                if (size == 0) continue;
                int key = e.getKey();
                int cx = (key >>> REGION_BITS) | (reg.rx << REGION_BITS);
                int cz = (key & REGION_MASK) | (reg.rz << REGION_BITS);
                out.add(new int[]{cx, cz, size});
            }
        }
        return out;
    }

    /** Returns all attributed BlockEntries in chunk (cx, cz) with their resolved FeatureRecords. */
    public static List<LookupResult> getChunkAttributedBlocks(int cx, int cz) {
        RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
        if (ledger == null) return List.of();
        List<LookupResult> out = new ArrayList<>();
        synchronized (ledger) {
            for (var e : ledger.blocks.entrySet()) {
                BlockEntry be = e.getValue();
                int idx = be.featureIndex();
                if (idx < 0 || idx >= ledger.palette.size()) continue;
                out.add(new LookupResult(
                    unpackWorldPos(cx, cz, e.getKey()),
                    ledger.palette.get(idx),
                    be.vertexNodeId(),
                    be.placedStateId(),
                    false));
            }
        }
        return out;
    }

    public static int removeFeatureBlocksInChunk(
            net.minecraft.world.level.chunk.ChunkAccess chunk, long targetOsmId) {
        if (chunk == null || targetOsmId == 0L) return 0;
        int cx = chunk.getPos().x;
        int cz = chunk.getPos().z;
        RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
        ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
        if (ledger == null) return 0;
        List<BlockPos> toClear = new ArrayList<>();
        synchronized (ledger) {
            var it = ledger.blocks.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                BlockEntry be = e.getValue();
                if (be.featureIndex() < 0 || be.featureIndex() >= ledger.palette.size()) continue;
                FeatureRecord fr = ledger.palette.get(be.featureIndex());
                if (fr.osmId() != targetOsmId) continue;
                BlockPos wPos = unpackWorldPos(cx, cz, e.getKey());
                if (stateIdOf(chunk.getBlockState(wPos)) == be.placedStateId()) {
                    toClear.add(wPos);
                }
                it.remove();
            }
        }
        if (!toClear.isEmpty()) {
            BlockState air = Blocks.AIR.defaultBlockState();
            for (BlockPos p : toClear) {
                chunk.setBlockState(p, air, false);
            }
            reg.dirty = true;
        }
        return toClear.size();
    }

    public static int removeFeatureBlocks(
            ServerLevel level, long targetOsmId, BlockPos center, int chunkRadius) {
        if (level == null || targetOsmId == 0L || center == null) return 0;
        ensureWorld(level);
        int centerCx = center.getX() >> 4;
        int centerCz = center.getZ() >> 4;
        int removed = 0;
        BlockState air = Blocks.AIR.defaultBlockState();

        for (int cx = centerCx - chunkRadius; cx <= centerCx + chunkRadius; cx++) {
            for (int cz = centerCz - chunkRadius; cz <= centerCz + chunkRadius; cz++) {
                RegionData reg = getOrLoadRegion(cx >> REGION_BITS, cz >> REGION_BITS);
                ChunkLedger ledger = reg.chunks.get(chunkLocalIndex(cx, cz));
                if (ledger == null) continue;
                List<BlockPos> toClear = new ArrayList<>();
                synchronized (ledger) {
                    var it = ledger.blocks.entrySet().iterator();
                    while (it.hasNext()) {
                        var e = it.next();
                        BlockEntry be = e.getValue();
                        if (be.featureIndex() < 0 || be.featureIndex() >= ledger.palette.size()) continue;
                        FeatureRecord fr = ledger.palette.get(be.featureIndex());
                        if (fr.osmId() != targetOsmId) continue;
                        BlockPos wPos = unpackWorldPos(cx, cz, e.getKey());
                        if (stateIdOf(level.getBlockState(wPos)) == be.placedStateId()) {
                            toClear.add(wPos);
                        }
                        it.remove();
                    }
                }
                if (!toClear.isEmpty()) {
                    for (BlockPos p : toClear) {
                        level.setBlock(p, air, 3);
                        removed++;
                    }
                    reg.dirty = true;
                }
            }
        }
        return removed;
    }

    @SubscribeEvent
    public static void onLevelSave(LevelEvent.Save event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) {
            return;
        }
        flushAll();
        GeneratedBlockOwnershipIndex.flush();
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl.dimension() != Level.OVERWORLD) {
            return;
        }
        flushAll();
        GeneratedBlockOwnershipIndex.flush();
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        flushAll();
        GeneratedBlockOwnershipIndex.flush();
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (++flushTickCounter >= FLUSH_INTERVAL_TICKS) {
            flushTickCounter = 0;
            flushSomeDirtyRegions(2);
        }
    }

    public static int flushSomeDirtyRegions(int maxRegions) {
        if (regionsDir == null || maxRegions <= 0) return 0;
        int saved = 0;
        synchronized (IO_LOCK) {
            for (RegionData reg : regions.values()) {
                if (reg.dirty) {
                    saveRegion(reg);
                    if (!reg.dirty && ++saved >= maxRegions) {
                        break;
                    }
                }
            }
        }
        return saved;
    }

    public static void flushAll() {
        if (regionsDir == null) return;
        synchronized (IO_LOCK) {
            for (RegionData reg : regions.values()) {
                if (reg.dirty) {
                    saveRegion(reg);
                }
            }
        }
    }

    private static void evictOldRegionsIfNeeded() {
        if (regions.size() <= MAX_CACHED_REGIONS) return;
        synchronized (IO_LOCK) {
            if (regions.size() <= MAX_CACHED_REGIONS) return;
            long oldestKey = Long.MIN_VALUE;
            long oldestTime = Long.MAX_VALUE;
            for (var e : regions.entrySet()) {
                if (e.getValue().lastAccessMs < oldestTime) {
                    oldestTime = e.getValue().lastAccessMs;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != Long.MIN_VALUE) {
                RegionData evicted = regions.remove(oldestKey);
                if (evicted != null && evicted.dirty && regionsDir != null) {
                    saveRegion(evicted);
                }
            }
        }
    }

    private static RegionData getOrLoadRegion(int rx, int rz) {
        long rKey = regionKey(rx, rz);
        RegionData existing = regions.get(rKey);
        if (existing != null) {
            existing.lastAccessMs = System.currentTimeMillis();
            return existing;
        }
        synchronized (IO_LOCK) {
            existing = regions.get(rKey);
            if (existing != null) return existing;
            RegionData loaded = new RegionData(rx, rz);
            if (regionsDir != null) {
                loadRegionFromDisk(loaded);
            }
            regions.put(rKey, loaded);
            return loaded;
        }
    }

    private static void saveRegion(RegionData reg) {
        if (regionsDir == null) return;
        Path file = regionsDir.resolve("r." + reg.rx + "." + reg.rz + ".bin");
        Path tmp = regionsDir.resolve("r." + reg.rx + "." + reg.rz + ".bin.tmp");
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            Files.createDirectories(regionsDir);
            try (BufferedOutputStream rawOut = new BufferedOutputStream(
                    Files.newOutputStream(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE))) {
                DataOutputStream headerOut = new DataOutputStream(rawOut);
                headerOut.writeInt(MAGIC);
                headerOut.writeInt(VERSION);
                headerOut.flush();

                try (DataOutputStream out = new DataOutputStream(
                        new BufferedOutputStream(new DeflaterOutputStream(rawOut, deflater)))) {
                    List<Map.Entry<Integer, ChunkLedger>> nonEmpty = new ArrayList<>();
                    for (var e : reg.chunks.entrySet()) {
                        if (!e.getValue().isCompletelyEmpty()) nonEmpty.add(e);
                    }
                    out.writeInt(nonEmpty.size());
                    for (var e : nonEmpty) {
                        ChunkLedger cl = e.getValue();
                        synchronized (cl) {
                            out.writeInt(e.getKey());
                            boolean writeGrid = cl.hasTerrainGrid && cl.groundY != null && cl.groundY.length >= 256;
                            out.writeBoolean(writeGrid);
                            if (writeGrid) {
                                for (int i = 0; i < 256; i++) out.writeShort(cl.groundY[i]);
                                for (int i = 0; i < 256; i++) {
                                    out.writeShort(cl.waterY != null ? cl.waterY[i] : NO_WATER_Y);
                                }
                                for (int i = 0; i < 256; i++) {
                                    out.writeInt(cl.elevCm != null ? cl.elevCm[i] : 0);
                                }
                            }
                            out.writeShort(cl.palette.size());
                            for (FeatureRecord fr : cl.palette) {
                                out.writeLong(fr.osmId());
                                out.writeUTF(fr.osmElementType() != null ? fr.osmElementType() : "");
                                out.writeUTF(fr.structureType() != null ? fr.structureType() : "");
                                out.writeUTF(fr.subType() != null ? fr.subType() : "");
                                out.writeUTF(fr.name() != null ? fr.name() : "");
                                out.writeLong(fr.startNodeId());
                                out.writeLong(fr.endNodeId());
                                Map<String, String> tags = fr.tags() != null ? fr.tags() : Map.of();
                                out.writeShort(tags.size());
                                for (var te : tags.entrySet()) {
                                    out.writeUTF(te.getKey());
                                    out.writeUTF(te.getValue());
                                }
                            }
                            int[] sortedKeys = new int[cl.blocks.size()];
                            int ki = 0;
                            for (Integer k : cl.blocks.keySet()) {
                                sortedKeys[ki++] = k;
                            }
                            Arrays.sort(sortedKeys);
                            out.writeInt(sortedKeys.length);
                            for (int k : sortedKeys) {
                                BlockEntry val = cl.blocks.get(k);
                                int fIdx = val.featureIndex() & FEATURE_INDEX_MASK;
                                long vNodeId = val.vertexNodeId();
                                int packedIdx = vNodeId != 0L ? (fIdx | HAS_VERTEX_NODE_FLAG) : fIdx;
                                out.writeInt(k);
                                out.writeShort(packedIdx);
                                out.writeInt(val.placedStateId());
                                if (vNodeId != 0L) {
                                    out.writeLong(vNodeId);
                                }
                            }
                        }
                    }
                    out.flush();
                }
            }
            try {
                Files.move(tmp, file,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            reg.dirty = false;
        } catch (Exception e) {
            LOGGER.warn("Failed saving OSM attribution region [{},{}]: {}", reg.rx, reg.rz, e.getMessage());
        } finally {
            deflater.end();
        }
    }

    private static void loadRegionFromDisk(RegionData reg) {
        Path file = regionsDir.resolve("r." + reg.rx + "." + reg.rz + ".bin");
        if (!Files.exists(file)) return;
        try (InputStream fileIn = new BufferedInputStream(Files.newInputStream(file))) {
            DataInputStream headerIn = new DataInputStream(fileIn);
            if (headerIn.readInt() != MAGIC) return;
            int ver = headerIn.readInt();
            if (ver != VERSION_V1_RAW && ver != VERSION_V2_DEFLATE && ver != VERSION) return;
            try (DataInputStream in = (ver >= VERSION_V2_DEFLATE)
                    ? new DataInputStream(new BufferedInputStream(new InflaterInputStream(fileIn)))
                    : headerIn) {
                int chunkCount = in.readInt();
                for (int c = 0; c < chunkCount; c++) {
                    int cIdx = in.readInt();
                    ChunkLedger cl = new ChunkLedger();
                    if (ver >= VERSION) {
                        boolean hasGrid = in.readBoolean();
                        if (hasGrid) {
                            cl.groundY = new short[256];
                            cl.waterY = new short[256];
                            cl.elevCm = new int[256];
                            for (int i = 0; i < 256; i++) cl.groundY[i] = in.readShort();
                            for (int i = 0; i < 256; i++) cl.waterY[i] = in.readShort();
                            for (int i = 0; i < 256; i++) cl.elevCm[i] = in.readInt();
                            cl.hasTerrainGrid = true;
                        }
                    }
                    int palSize = in.readUnsignedShort();
                    for (int p = 0; p < palSize; p++) {
                        long osmId = in.readLong();
                        String elemType = in.readUTF();
                        String stType = in.readUTF();
                        String subType = in.readUTF();
                        String name = in.readUTF();
                        long sNode = in.readLong();
                        long eNode = in.readLong();
                        int tagCount = in.readUnsignedShort();
                        Map<String, String> tags = tagCount == 0 ? Map.of() : new LinkedHashMap<>(tagCount);
                        for (int t = 0; t < tagCount; t++) {
                            tags.put(in.readUTF(), in.readUTF());
                        }
                        cl.internFeature(new FeatureRecord(
                            osmId, elemType, stType, subType, name, sNode, eNode,
                            tagCount == 0 ? Map.of() : Collections.unmodifiableMap(tags)));
                    }
                    int blkCount = in.readInt();
                    for (int b = 0; b < blkCount; b++) {
                        int localKey = in.readInt();
                        if (ver >= VERSION_V2_DEFLATE) {
                            int packed = in.readUnsignedShort();
                            short fIdx = (short) (packed & FEATURE_INDEX_MASK);
                            int stateId = in.readInt();
                            long vNodeId = (packed & HAS_VERTEX_NODE_FLAG) != 0 ? in.readLong() : 0L;
                            cl.blocks.put(localKey, new BlockEntry(fIdx, stateId, vNodeId));
                        } else {
                            short fIdx = in.readShort();
                            int stateId = in.readInt();
                            long vNodeId = in.readLong();
                            cl.blocks.put(localKey, new BlockEntry(fIdx, stateId, vNodeId));
                        }
                    }
                    reg.chunks.put(cIdx, cl);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed loading OSM attribution region [{},{}]: {}", reg.rx, reg.rz, e.getMessage());
        }
    }

    private static long regionKey(int rx, int rz) {
        return (((long) rx) << 32) ^ (rz & 0xffffffffL);
    }

    private static int chunkLocalIndex(int cx, int cz) {
        return ((cx & REGION_MASK) << REGION_BITS) | (cz & REGION_MASK);
    }
}
