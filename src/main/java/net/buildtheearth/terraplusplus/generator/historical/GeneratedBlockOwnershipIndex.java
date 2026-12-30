// ============================================================
// FILE: GeneratedBlockOwnershipIndex.java  (per-chunk storage)
//
// THE NOTEBOOK: for every chunk, which blocks this mod placed and
// what state they were left in. That is the ONLY thing that makes a
// time jump safe — a chunk can be cleared back to bare terrain only
// because the notebook says which blocks are ours.
//
// ── WHY THIS FILE WAS REWRITTEN ──────────────────────────────
// The old layout was one file per 32x32-chunk region, and BOTH
// clearOwnedBlocks() and commit() rewrote that whole file
// synchronously on the server thread. In a real jump that is:
//
//   blocks in a busy region      115,074        (measured: newworld6)
//   bytes per record             12
//   bytes per single write       ~1.38 MB
//   writes per chunk             2  (clear, then commit)
//   chunks in that region        323
//   total per jump               ~890 MB of disk writes
//
// ...for a jump that changes ~600 chunks. That is where the long
// saves came from. The attribution index (OsmBlockAttributionIndex)
// never had the problem because it flushes dirty regions on a
// timer; this index could not do that because the code promises
// "persist the cleanup intent BEFORE touching the world".
//
// Fix: one small file per chunk. A clear or a commit touches
// ~500 blocks x 12 B = ~6 KB instead of 1.38 MB, and the intent is
// still on disk before the world is mutated — the guarantee is
// kept, the cost is gone. Per-chunk files also mean no region load
// to find one chunk, and no whole-region rewrite to save it.
//
// Layout:
//   data/terra_generated_ownership/chunks/r.<rx>.<rz>/<cx>.<cz>.bin
//   int magic, int version, int cx, int cz, int count,
//   count x (long packedPos, int stateId)
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class GeneratedBlockOwnershipIndex {

    private static final Logger LOGGER =
        LogManager.getLogger("Terra++Ownership");

    private static final int MAGIC = 0x54504F57; // "TPOW"
    private static final int VERSION = 2;

    /** Guard against a corrupt count turning into a huge allocation. */
    private static final int MAX_BLOCKS_PER_CHUNK = 2_000_000;

    /** Hot chunks kept in memory. Disk is authoritative; the cache is
     *  only here to avoid re-reading a file we just wrote. */
    private static final int MAX_CACHED_CHUNKS = 4096;

    private static final Object LOCK = new Object();
    private static volatile Path baseDir;
    private static volatile Path chunksDir;
    private static volatile Path worldRoot;

    private static final ConcurrentHashMap<Long, List<OwnedBlock>> cache =
        new ConcurrentHashMap<>();

    private GeneratedBlockOwnershipIndex() {}

    /** A final state written by a structure generator. */
    public record OwnedBlock(long packedPos, int stateId) {}

    // ── PATHS ─────────────────────────────────────────────────

    private static boolean init(ServerLevel level) {
        if (level == null || level.dimension() != Level.OVERWORLD) return false;
        Path root;
        try {
            root = level.getServer().getWorldPath(LevelResource.ROOT);
        } catch (Exception e) {
            return false;
        }
        if (root.equals(worldRoot) && chunksDir != null) return true;
        synchronized (LOCK) {
            if (root.equals(worldRoot) && chunksDir != null) return true;
            cache.clear();
            worldRoot = root;
            baseDir = root.resolve("data").resolve("terra_generated_ownership");
            chunksDir = baseDir.resolve("chunks");
            // Do not create directories here: an unused index must not
            // leave an empty folder in every world. Created on first write.
            return true;
        }
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    private static Path chunkFile(int cx, int cz) {
        Path dir = chunksDir.resolve("r." + (cx >> 5) + "." + (cz >> 5));
        return dir.resolve(cx + "." + cz + ".bin");
    }

    // ── READ ──────────────────────────────────────────────────

    private static List<OwnedBlock> load(int cx, int cz) {
        List<OwnedBlock> cached = cache.get(key(cx, cz));
        if (cached != null) return cached;
        Path file = chunkFile(cx, cz);
        if (!Files.exists(file)) return List.of();
        List<OwnedBlock> out = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION
                    || in.readInt() != cx || in.readInt() != cz)
                throw new IllegalStateException("bad header");
            int count = in.readInt();
            if (count < 0 || count > MAX_BLOCKS_PER_CHUNK)
                throw new IllegalStateException("bad count");
            for (int i = 0; i < count; i++)
                out.add(new OwnedBlock(in.readLong(), in.readInt()));
        } catch (Exception e) {
            // Never guess ownership from a corrupt file. Preserve the world.
            LOGGER.warn("Ownership chunk [{},{}] ignored: {}",
                cx, cz, e.getMessage());
            return List.of();
        }
        remember(cx, cz, out);
        return out;
    }

    private static void remember(int cx, int cz, List<OwnedBlock> blocks) {
        if (cache.size() >= MAX_CACHED_CHUNKS) cache.clear();
        if (blocks.isEmpty()) cache.remove(key(cx, cz));
        else cache.put(key(cx, cz), blocks);
    }

    /** READ-ONLY: how many blocks the notebook has for this chunk.
     *  -1 when the index is unusable (so callers can tell that apart
     *  from "zero blocks recorded"). */
    public static int ownedCount(ServerLevel level, ChunkPos chunk) {
        if (!init(level) || chunk == null) return -1;
        return load(chunk.x, chunk.z).size();
    }

    // ── PLANT ADOPTION ────────────────────────────────────────
    /** Blocks the planters use. Trees are adopted too, otherwise a clear
     *  would strip the leaves and leave the trunk. */
    private static boolean isPlant(BlockState st) {
        Block b = st.getBlock();
        if (b instanceof LeavesBlock) return true;
        return b == Blocks.JUNGLE_LOG || b == Blocks.OAK_LOG
            || b == Blocks.BIRCH_LOG || b == Blocks.SPRUCE_LOG
            || b == Blocks.DARK_OAK_LOG || b == Blocks.ACACIA_LOG
            || b == Blocks.MANGROVE_LOG || b == Blocks.CHERRY_LOG
            || b == Blocks.GRASS || b == Blocks.TALL_GRASS
            || b == Blocks.FERN || b == Blocks.LARGE_FERN
            || b == Blocks.VINE || b == Blocks.BAMBOO
            || b == Blocks.SUGAR_CANE || b == Blocks.CACTUS
            || b == Blocks.WHEAT || b == Blocks.LILY_PAD
            || b == Blocks.DEAD_BUSH || b == Blocks.MOSS_CARPET
            || b == Blocks.AZALEA || b == Blocks.FLOWERING_AZALEA
            || b == Blocks.BIG_DRIPLEAF || b == Blocks.SMALL_DRIPLEAF
            || b == Blocks.SPORE_BLOSSOM || b == Blocks.MOSS_BLOCK
            || b == Blocks.KELP || b == Blocks.KELP_PLANT
            || b == Blocks.SEAGRASS || b == Blocks.TALL_SEAGRASS
            || b == Blocks.DANDELION || b == Blocks.POPPY
            || b == Blocks.OXEYE_DAISY || b == Blocks.CORNFLOWER
            || b == Blocks.AZURE_BLUET || b == Blocks.LILAC
            || b == Blocks.ROSE_BUSH || b == Blocks.PEONY
            || b == Blocks.SUNFLOWER || b == Blocks.BROWN_MUSHROOM
            || b == Blocks.RED_MUSHROOM || b == Blocks.GLOW_LICHEN;
    }

    /**
     * One-time catch-up: register the plants already standing in a chunk so the
     * clear that is about to run can remove them.
     *
     * Before this, plants were never recorded at all (newworld10: 275 owned
     * plants, 40,052 standing unowned), so old-year trees could never be
     * removed by any later jump. Only plants are adopted - never a building
     * block - and only inside the band above the ground.
     *
     * Off with -Dterra.refresh.adoptPlants=false. It is a repair, not a
     * guarantee: plants a player placed are inside the same band and will be
     * adopted as well.
     */
    public static int adoptPlants(ServerLevel level, ChunkPos chunk) {
        if (chunk == null || !init(level)) return 0;
        if (!Boolean.parseBoolean(
                System.getProperty("terra.refresh.adoptPlants", "true"))) return 0;
        try {
            List<OwnedBlock> existing = load(chunk.x, chunk.z);
            java.util.Set<Long> have = new java.util.HashSet<>(existing.size() * 2);
            for (OwnedBlock b : existing) have.add(b.packedPos());
            List<OwnedBlock> add = new ArrayList<>();
            int minX = chunk.getMinBlockX(), minZ = chunk.getMinBlockZ();
            for (int lx = 0; lx < 16; lx++)
                for (int lz = 0; lz < 16; lz++) {
                    int bx = minX + lx, bz = minZ + lz;
                    int ground = level.getHeight(
                        net.minecraft.world.level.levelgen.Heightmap.Types
                            .MOTION_BLOCKING_NO_LEAVES, bx, bz);
                    for (int y = ground - 2; y <= ground + 48; y++) {
                        BlockPos pos = new BlockPos(bx, y, bz);
                        long packed = pos.asLong();
                        if (have.contains(packed)) continue;
                        BlockState st = level.getBlockState(pos);
                        if (!isPlant(st)) continue;
                        add.add(new OwnedBlock(packed, Block.getId(st)));
                    }
                }
            if (add.isEmpty()) return 0;
            if (!merge(level, chunk, add)) {
                LOGGER.warn("PLANT_ADOPTION [{},{}]: {} plants could not be "
                    + "recorded - this jump cannot clear them",
                    chunk.x, chunk.z, add.size());
                return 0;
            }
            LOGGER.info("PLANT_ADOPTION [{},{}]: {} unowned plant blocks "
                + "registered so this jump can clear them",
                chunk.x, chunk.z, add.size());
            return add.size();
        } catch (Exception e) {
            LOGGER.warn("PLANT_ADOPTION [{},{}]: {}", chunk.x, chunk.z,
                e.getMessage());
            return 0;
        }
    }

    // ── WRITE ─────────────────────────────────────────────────

    /**
     * Clears old, tracked Terra++ blocks for this chunk. Blocks altered after
     * placement are preserved because they no longer match the recorded state.
     */
    public static boolean clearOwnedBlocks(ServerLevel level, ChunkPos chunk) {
        if (!init(level) || chunk == null) return false;
        List<OwnedBlock> old;
        Path file;
        synchronized (LOCK) {
            old = load(chunk.x, chunk.z);
            if (old.isEmpty()) {
                // Nothing recorded: nothing may be deleted. This is the
                // correct answer, not a failure.
                cache.remove(key(chunk.x, chunk.z));
                return true;
            }
            file = chunkFile(chunk.x, chunk.z);
            // Persist the cleanup intent BEFORE world mutation: the record
            // is gone from disk, so a crash mid-clear leaves blocks that a
            // later pass cannot mistake for current-year content.
            try {
                Files.deleteIfExists(file);
            } catch (Exception e) {
                LOGGER.warn("Ownership clear [{},{}] could not persist: {}",
                    chunk.x, chunk.z, e.getMessage());
                return false;
            }
            cache.remove(key(chunk.x, chunk.z));
        }
        int removed = 0;
        int relaxed = 0;
        for (OwnedBlock owned : old) {
            BlockPos pos = BlockPos.of(owned.packedPos());
            if ((pos.getX() >> 4) != chunk.x || (pos.getZ() >> 4) != chunk.z)
                continue; // corrupt / misfiled
            BlockState current = level.getBlockState(pos);
            if (Block.getId(current) != owned.stateId()) {
                // Exact state no longer matches. That is NOT automatically a
                // player edit: a block's own state changes when its neighbours
                // change. Clearing a wall removes the wall beside it, so the
                // survivor's east/west/north/south flip to "none"; stairs change
                // shape, fences connect and disconnect, panels and redstone wire
                // update. Skipping those left old-year fragments standing -
                // measured in newworld10: a 44-block cobblestone_wall line
                // hanging 34 blocks above a cleared lot, every side "none".
                //
                // Rule now: same block type -> ours, remove it. Different block
                // type -> the player replaced it, leave it alone.
                BlockState recorded;
                try {
                    recorded = Block.stateById(owned.stateId());
                } catch (Exception e) {
                    continue;
                }
                if (recorded.getBlock() != current.getBlock()) continue;
                relaxed++;
            }
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            removed++;
        }
        if (removed > 0)
            LOGGER.debug("Ownership cleanup [{},{}]: {} blocks ({} of them "
                + "matched by block type after a state change)",
                chunk.x, chunk.z, removed, relaxed);
        if (relaxed > 0)
            LOGGER.info("OWNERSHIP_CLEAR_RELAXED [{},{}]: {} blocks no longer "
                + "matched their recorded state but were still the same block - "
                + "clearing them (old fragments)", chunk.x, chunk.z, relaxed);
        return true;
    }

    /** Replace the chunk's record only after a successful placement. */
    public static boolean commit(ServerLevel level, ChunkPos chunk,
                                 List<OwnedBlock> blocks) {
        if (!init(level) || chunk == null) return false;
        int air = Block.getId(Blocks.AIR.defaultBlockState());
        // Last write wins per position; generators may set a position twice.
        Map<Long, Integer> finalStates = new HashMap<>();
        if (blocks != null) for (OwnedBlock block : blocks) {
            BlockPos pos = BlockPos.of(block.packedPos());
            if ((pos.getX() >> 4) != chunk.x || (pos.getZ() >> 4) != chunk.z)
                continue;
            if (block.stateId() == air) finalStates.remove(block.packedPos());
            else finalStates.put(block.packedPos(), block.stateId());
        }
        List<OwnedBlock> finalBlocks = new ArrayList<>(finalStates.size());
        for (Map.Entry<Long, Integer> e : finalStates.entrySet())
            finalBlocks.add(new OwnedBlock(e.getKey(), e.getValue()));

        Path file = chunkFile(chunk.x, chunk.z);
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            if (finalBlocks.isEmpty()) {
                // REVERTED 2026-12-30. This used to keep the notebook when the
                // attribution index still listed blocks (OWNERSHIP_COMMIT_EMPTY_KEPT).
                // Two reasons it was wrong:
                //  1. in the refresh path pass 1 has ALREADY deleted the file as
                //     the cleanup intent, so "keeping" it keeps nothing;
                //  2. it left a stale list behind, which makes ownedCount > 0 on a
                //     genuinely empty lot and hides it behind a green COMPLETE.
                // attribution is placement history, not a record of what stands.
                synchronized (LOCK) {
                    Files.deleteIfExists(file);
                    cache.remove(key(chunk.x, chunk.z));
                }
                LOGGER.debug("OWNERSHIP_COMMIT chunk=[{},{}] blocks=0",
                    chunk.x, chunk.z);
                return true;
            }
            Files.createDirectories(file.getParent());
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(temp,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)))) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeInt(chunk.x);
                out.writeInt(chunk.z);
                out.writeInt(finalBlocks.size());
                for (OwnedBlock b : finalBlocks) {
                    out.writeLong(b.packedPos());
                    out.writeInt(b.stateId());
                }
            }
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            remember(chunk.x, chunk.z, finalBlocks);
        } catch (Exception e) {
            LOGGER.warn("Ownership commit [{},{}] failed: {}",
                chunk.x, chunk.z, e.getMessage());
            try { Files.deleteIfExists(temp); } catch (Exception ignored) {}
            return false;
        }
        LOGGER.debug("OWNERSHIP_COMMIT chunk=[{},{}] blocks={}",
            chunk.x, chunk.z, finalBlocks.size());
        return true;
    }

    /**
     * Add writes to a chunk's record without discarding what is already there.
     *
     * The async placement queue places structures in BATCHES, and the first
     * build can happen on a worker thread. Both need "remember these blocks
     * too", not "replace the record" — replacing was how 360 chunks of
     * newworld7 ended up with buildings and no notebook.
     */
    public static boolean merge(ServerLevel level, ChunkPos chunk,
                                List<OwnedBlock> blocks) {
        if (!init(level) || chunk == null) return false;
        List<OwnedBlock> existing = load(chunk.x, chunk.z);
        List<OwnedBlock> combined = new ArrayList<>(
            existing.size() + (blocks == null ? 0 : blocks.size()));
        combined.addAll(existing);
        if (blocks != null) combined.addAll(blocks);
        return commit(level, chunk, combined);
    }

    // ── ADOPT STANDING BLOCKS THAT NOBODY OWNS ────────────────
    /**
     * The placement record knows every block the mod ever placed; the notebook
     * knows every block something is responsible for clearing. When the two
     * disagree, whatever stands is un-clearable debris: the next jump cannot
     * remove it and builds a second copy on top.
     *
     * Measured in newworld16: 84 tuff/dirt_path blocks at y=637 hanging in the
     * hole where six chunks of the Secunderabad West station used to be. They
     * belong to the metro bridge on record, they are in no notebook, so no clear
     * could ever find them.
     *
     * This sweep gives them an owner: for every block this chunk's record claims,
     * if the block is standing and is still exactly the state that was recorded,
     * and the notebook does not list it, add it. Nothing else is touched - not
     * terrain, not plants, not a block that changed, not a position the record
     * has never heard of. If the record does not cover it, it stays orphaned.
     *
     * Runs on the server thread only (it reads world blocks).
     */
    public static int adoptAttributedBlocks(ServerLevel level, ChunkPos chunk) {
        if (!init(level) || chunk == null) return 0;
        if (!Boolean.parseBoolean(
                System.getProperty("terra.owner.adoptAttributed", "true")))
            return 0;
        java.util.List<net.buildtheearth.terraplusplus.generator.osm
            .OsmBlockAttributionIndex.LookupResult> attributed;
        try {
            attributed = net.buildtheearth.terraplusplus.generator.osm
                .OsmBlockAttributionIndex.getChunkAttributedBlocks(
                    chunk.x, chunk.z);
        } catch (Exception e) {
            LOGGER.debug("ADOPT [{},{}]: record unreadable: {}", chunk.x, chunk.z,
                e.getMessage());
            return 0;
        }
        if (attributed.isEmpty()) return 0;
        List<OwnedBlock> existing = load(chunk.x, chunk.z);
        java.util.Set<Long> have = new java.util.HashSet<>(existing.size() * 2 + 16);
        for (OwnedBlock b : existing) have.add(b.packedPos());
        List<OwnedBlock> adopt = new ArrayList<>();
        int gone = 0, changed = 0;
        for (var r : attributed) {
            BlockPos pos = r.pos();
            if ((pos.getX() >> 4) != chunk.x || (pos.getZ() >> 4) != chunk.z)
                continue;                       // misfiled in the record
            if (r.placedStateId() <= 0) continue;         // an air entry
            if (have.contains(pos.asLong())) continue;    // already owned
            BlockState now = level.getBlockState(pos);
            if (now.isAir()) { gone++; continue; }        // record outlived it
            if (Block.getId(now) != r.placedStateId()) {
                changed++;                                // someone else's block
                continue;
            }
            adopt.add(new OwnedBlock(pos.asLong(), r.placedStateId()));
            have.add(pos.asLong());
        }
        if (adopt.isEmpty()) return 0;
        if (!merge(level, chunk, adopt)) return 0;
        LOGGER.warn("OWNERSHIP_ADOPT [{},{}]: {} block(s) were standing with no"
            + " owner and now have one, so the next clear can remove them"
            + " (record entries no longer standing: {}, replaced by another"
            + " block: {})", chunk.x, chunk.z, adopt.size(), gone, changed);
        return adopt.size();
    }

    // ── DEFERRED COMMITS (worker threads) ─────────────────────
    /** First-build placement runs on worldgen worker threads, where the
     *  server handle is not always reachable. Instead of silently dropping
     *  the notebook when that happens, the writes are queued and committed on
     *  the next server tick. Bounded, oldest dropped first, counted. */
    private record Pending(int cx, int cz, List<OwnedBlock> blocks) {}
    private static final java.util.concurrent.ConcurrentLinkedQueue<Pending>
        PENDING = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final int MAX_PENDING = 4096;
    private static final java.util.concurrent.atomic.AtomicLong DROPPED =
        new java.util.concurrent.atomic.AtomicLong();

    public static void commitLater(int cx, int cz, List<OwnedBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return;
        if (PENDING.size() >= MAX_PENDING) {
            Pending oldest = PENDING.poll();
            if (oldest != null) {
                DROPPED.incrementAndGet();
                // A dropped record must not vanish quietly. Write the chunk
                // coordinate to a file so it can be rebuilt from attribution
                // instead of becoming another invisible damaged chunk.
                noteUnrecorded(oldest.cx(), oldest.cz());
            }
        }
        PENDING.add(new Pending(cx, cz, blocks));
    }

    /** Append-only list of chunks whose notebook was dropped under load. */
    private static void noteUnrecorded(int cx, int cz) {
        if (chunksDir == null) return;
        try {
            Path f = chunksDir.getParent().resolve("unrecorded_chunks.txt");
            Files.createDirectories(f.getParent());
            Files.writeString(f, cx + " " + cz + System.lineSeparator(),
                java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            LOGGER.error("Could not record dropped notebook [{},{}]: {}", cx, cz, e.getMessage());
        }
    }

    public static long droppedCount() { return DROPPED.get(); }

    /** Called from the server tick: flush queued first-build records. */
    public static int drainPending(ServerLevel level) {
        if (PENDING.isEmpty() || !init(level)) return 0;
        int n = 0;
        Pending p;
        while (n < 64 && (p = PENDING.poll()) != null) {
            ChunkPos pos = new ChunkPos(p.cx(), p.cz());
            if (merge(level, pos, p.blocks())) n++;
        }
        if (n > 0 && DROPPED.get() > 0) {
            LOGGER.warn("Ownership deferred commits: {} flushed, {} dropped "
                + "(queue over {}), {}", n, DROPPED.get(), MAX_PENDING,
                "dropped chunks stay un-clearable");
        }
        return n;
    }

    public static int pendingCount() { return PENDING.size(); }

    /** Nothing is buffered any more: every clear and commit is already on
     *  disk. Kept so existing callers (world save, shutdown) stay valid. */
    public static void flush() {
        LOGGER.debug("Ownership flush: {} chunks cached, all writes already on disk",
            cache.size());
    }

    /** How many chunks this world has a notebook entry for (read-only). */
    public static int recordedChunkCount() {
        Path dir = chunksDir;
        if (dir == null || !Files.isDirectory(dir)) return 0;
        final int[] n = {0};
        try (var regions = Files.list(dir)) {
            regions.forEach(r -> {
                try (var files = Files.list(r)) {
                    files.forEach(f -> {
                        if (f.getFileName().toString().endsWith(".bin")) n[0]++;
                    });
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        return n[0];
    }
}
