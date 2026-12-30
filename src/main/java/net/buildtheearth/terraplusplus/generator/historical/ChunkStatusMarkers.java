// ============================================================
// FILE: ChunkStatusMarkers.java
//
// A wool block per chunk that says what happened to it, so the
// refresh can be watched in the world instead of inferred from a
// save afterwards.
//
// STACKED (2026-12-29, owner's suggestion): an update does not
// overwrite the old block, it is placed ON TOP of it. The column
// at the chunk centre is therefore that chunk's history, read
// bottom -> top:
//
//        y+3   lime      newest status
//        y+2   purple
//        y+1   orange
//        y     yellow    first status this chunk ever had
//
// A repeat of the same status is NOT stacked (markDone writes
// COMPLETE right after pass 2 wrote COMPLETE; one block is right).
// When the column reaches MAX_DEPTH the topmost block is replaced,
// so the newest status stays visible and the visible depth is
// capped instead of growing into the sky.
//
//   light blue  queued      waiting for its turn
//   yellow      clearing    pass 1 running
//   orange      cleared     old blocks removed, nothing placed yet
//   purple      placing     pass 2 running
//   lime        complete    placed AND a block list was written
//   red         EMPTY       pass 2 finished with nothing placed
//   magenta     refused     guard stopped it from becoming an empty lot
//   black       failed      a stage errored
//   cyan        deferred    (defined; a deferred chunk is usually unloaded)
//   white       stamped     (defined; markDone writes lime/red)
//   brown       rebuilt over itself: the chunk was already complete for this
//               year, was cleared and rebuilt again anyway, and now owns
//               FEWER blocks than before (neworld13: 2333 -> 183).
//   gray        orphaned: blocks were written this pass but the ownership list
//               ended up empty, so nothing owns them and the next jump will
//               stack a second copy on top (neworld14: 49 chunks).
//
// Off by default.  /terra markers on   (or -Dterra.debug.markers=true)
// Height: -Dterra.debug.markerY=700    Depth: -Dterra.debug.markerDepth=16
//
// tools/marker_read.py reads these columns back out of a save.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ChunkStatusMarkers {

    private static final Logger LOGGER = LogManager.getLogger("Terra++Markers");

    public enum Status {
        QUEUED("light_blue_wool", "queued"),
        CLEARING("yellow_wool", "clearing (pass 1)"),
        CLEARED("orange_wool", "cleared, nothing placed yet"),
        PLACING("purple_wool", "placing (pass 2)"),
        COMPLETE("lime_wool", "complete - placed and recorded"),
        EMPTY("red_wool", "REBUILD EMPTY - nothing placed"),
        REFUSED("magenta_wool", "refused: would have been empty"),
        FAILED("black_wool", "stage failed"),
        DEFERRED("cyan_wool", "deferred to the ledger"),
        STAMPED("white_wool", "stamped for the year"),
        /**
         * The chunk was ALREADY finished for this year, the engine cleared it
         * again anyway, and the second pass left it with fewer blocks than it
         * had. It used to be stamped COMPLETE (lime) because "owned > 0".
         * Brown says: this was a good chunk and the rebuild damaged it.
         * Read the column bottom -> top: lime ... purple brown.
         */
        REBUILT_LOSS("brown_wool", "REBUILT OVER ITSELF - was complete, now has fewer blocks"),
        /**
         * The pass placed blocks but the ownership list came out EMPTY, so those
         * blocks belong to nobody. They still stand in the world, the next jump
         * cannot clear them, and it will stack a second copy on top.
         *
         * newworld14: 49 chunks / 22,719 blocks in this state. They used to be
         * painted lime because markDone only looked at "did this chunk end up
         * with any ownership list" - which was true for the pass, false for the
         * blocks. Gray is the will-stack warning.
         */
        ORPHANED("gray_wool", "ORPHANED - blocks placed but no ownership list: next jump will stack");

        public final String blockName;
        public final String meaning;

        Status(String blockName, String meaning) {
            this.blockName = blockName;
            this.meaning = meaning;
        }
    }

    private static volatile boolean enabled =
        Boolean.getBoolean("terra.debug.markers");
    private static final int MARKER_Y =
        Integer.getInteger("terra.debug.markerY", 700);
    /** how many status blocks one column may stack */
    private static final int MAX_DEPTH =
        Math.max(1, Integer.getInteger("terra.debug.markerDepth", 16));

    /** in-memory history per chunk, for the chat summary */
    private static final Map<Long, List<Status>> history =
        new ConcurrentHashMap<>();

    private ChunkStatusMarkers() {}

    public static boolean isEnabled() { return enabled; }

    public static void setEnabled(boolean value) {
        enabled = value;
        LOGGER.info("Chunk status markers {}", value ? "ON" : "OFF");
    }

    public static int markerY() { return MARKER_Y; }

    public static int maxDepth() { return MAX_DEPTH; }

    private static long key(int cx, int cz) {
        return (((long) cx) << 32) ^ (cz & 0xffffffffL);
    }

    private static BlockState stateFor(Status status) {
        Block block = BuiltInRegistries.BLOCK.get(
            new ResourceLocation("minecraft", status.blockName));
        if (block == Blocks.AIR) block = Blocks.WHITE_WOOL;
        return block.defaultBlockState();
    }

    /** which marker status (if any) is standing at this position */
    private static Status statusAt(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.isAir()) return null;
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(st.getBlock());
        if (id == null || !"minecraft".equals(id.getNamespace())) return null;
        String path = id.getPath();
        for (Status s : Status.values())
            if (s.blockName.equals(path)) return s;
        return null;
    }

    /** height of the first free slot above the existing marker stack */
    private static int freeSlot(ServerLevel level, int cx, int cz, Status[] topOut) {
        int y = MARKER_Y;
        int steps = 0;
        while (steps <= MAX_DEPTH) {
            BlockPos pos = new BlockPos(cx * 16 + 8, y, cz * 16 + 8);
            Status here = statusAt(level, pos);
            if (here == null) break;
            topOut[0] = here;
            y++;
            steps++;
        }
        return y;
    }

    /**
     * Mark a chunk: stack the new status on top of whatever the column already
     * shows. Silently does nothing unless markers are on, and nothing if the
     * chunk is not loaded (writing there would force-load it and change what we
     * are trying to measure).
     */
    public static void set(ServerLevel level, int cx, int cz, Status status) {
        if (!enabled || level == null || status == null) return;
        try {
            if (!level.hasChunk(cx, cz)) return;
            Status[] top = new Status[1];
            int y = freeSlot(level, cx, cz, top);
            int depth = y - MARKER_Y;
            if (depth >= MAX_DEPTH) {
                // capped: replace the newest block instead of growing
                if (top[0] == status) return;   // neworld15: two browns in a row
                BlockPos pos = new BlockPos(cx * 16 + 8, y - 1, cz * 16 + 8);
                level.setBlock(pos, stateFor(status), Block.UPDATE_ALL);
                List<Status> h = history.computeIfAbsent(key(cx, cz),
                    k -> new ArrayList<>());
                h.add(status);
                LOGGER.info("MARKER [{},{}] depth={} (capped) {}",
                    cx, cz, MAX_DEPTH, status);
                return;
            }
            if (top[0] == status) {
                // same status twice in a row is one fact, not two
                return;
            }
            BlockPos pos = new BlockPos(cx * 16 + 8, y, cz * 16 + 8);
            level.setBlock(pos, stateFor(status), Block.UPDATE_ALL);
            List<Status> h = history.computeIfAbsent(key(cx, cz),
                k -> new ArrayList<>());
            h.add(status);
            LOGGER.info("MARKER [{},{}] depth={} {} (was {})",
                cx, cz, depth + 1, status, top[0]);
        } catch (Exception e) {
            LOGGER.debug("marker [{},{}] {} failed: {}", cx, cz, status,
                e.getMessage());
        }
    }

    /** Convenience for the deferred ledger, which only has coordinates. */
    public static void set(ServerLevel level, ChunkPos pos, Status status) {
        if (pos != null) set(level, pos.x, pos.z, status);
    }

    /**
     * Read a chunk's whole column back out of the world, bottom first.
     *
     * This is the durable record: it survives a restart, a reconnect and a
     * jar swap, because the wool is in the save. The in-memory history is only
     * a convenience for the chat summary.
     */
    public static List<Status> readColumn(ServerLevel level, int cx, int cz) {
        List<Status> out = new ArrayList<>();
        if (level == null || !level.hasChunk(cx, cz)) return out;
        for (int i = 0; i <= MAX_DEPTH + 2; i++) {
            Status here = statusAt(level,
                new BlockPos(cx * 16 + 8, MARKER_Y + i, cz * 16 + 8));
            if (here == null) break;
            out.add(here);
        }
        return out;
    }

    /** "orange>purple>lime" for one chunk, read from the world. */
    public static String historyAt(ServerLevel level, int cx, int cz) {
        List<Status> col = readColumn(level, cx, cz);
        if (col.isEmpty()) return "no markers at [" + cx + "," + cz + "]";
        StringBuilder sb = new StringBuilder("[").append(cx).append(',')
            .append(cz).append("] depth=").append(col.size()).append("  ");
        for (int i = 0; i < col.size(); i++)
            sb.append(i == 0 ? "" : ">").append(col.get(i).name());
        return sb.toString();
    }

    /** The whole stack per chunk, bottom first, as far as this session saw it. */
    public static Map<String, String> historySnapshot() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<Long, List<Status>> e : history.entrySet()) {
            long k = e.getKey();
            StringBuilder sb = new StringBuilder();
            for (Status s : e.getValue())
                sb.append(sb.length() == 0 ? "" : ">").append(s.name());
            out.put("[" + (int) (k >> 32) + "," + (int) (long) k + "]", sb.toString());
        }
        return out;
    }

    /** Remove every marker block in the columns inside a radius. */
    public static int clear(ServerLevel level, ChunkPos centre, int radius) {
        if (level == null) return 0;
        int removed = 0;
        java.util.Set<Long> keys = new java.util.LinkedHashSet<>(history.keySet());
        if (centre != null) {
            // markers from an earlier session are in the world, not in memory
            for (int dx = -radius; dx <= radius; dx++)
                for (int dz = -radius; dz <= radius; dz++)
                    if (!readColumn(level, centre.x + dx, centre.z + dz).isEmpty())
                        keys.add(key(centre.x + dx, centre.z + dz));
        }
        for (Long k : keys) {
            int cx = (int) (k >> 32);
            int cz = (int) (long) k;
            if (centre != null && (Math.abs(cx - centre.x) > radius
                    || Math.abs(cz - centre.z) > radius)) continue;
            if (level.hasChunk(cx, cz)) {
                for (int i = 0; i <= MAX_DEPTH + 2; i++) {
                    BlockPos pos = new BlockPos(cx * 16 + 8, MARKER_Y + i, cz * 16 + 8);
                    if (statusAt(level, pos) == null) break;
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(),
                        Block.UPDATE_ALL);
                    removed++;
                }
            }
            history.remove(k);
        }
        LOGGER.info("Cleared {} marker blocks within {} chunks of {}",
            removed, radius, centre);
        return removed;
    }

    public static String legend() {
        StringBuilder sb = new StringBuilder("chunk status markers: ")
            .append(enabled ? "ON" : "OFF")
            .append(" at y=").append(MARKER_Y)
            .append(", stacked up to ").append(MAX_DEPTH)
            .append(" (bottom = first, top = latest)\n");
        for (Status s : Status.values())
            sb.append("  ").append(s.blockName.replace("_wool", ""))
              .append(" - ").append(s.meaning).append('\n');
        sb.append("  marked chunks: ").append(history.size());
        return sb.toString();
    }

    /** Counts by status, for the chat report. */
    public static String summary() {
        if (history.isEmpty()) return "no markers placed";
        int[] counts = new int[Status.values().length];
        int[] firsts = new int[Status.values().length];
        int[] lasts = new int[Status.values().length];
        java.util.Map<String, Integer> seqs = new java.util.LinkedHashMap<>();
        for (List<Status> h : history.values()) {
            if (h.isEmpty()) continue;
            firsts[h.get(0).ordinal()]++;
            lasts[h.get(h.size() - 1).ordinal()]++;
            StringBuilder sb = new StringBuilder();
            for (Status s : h) sb.append(sb.length() == 0 ? "" : ">").append(s.name());
            seqs.merge(sb.toString(), 1, Integer::sum);
            for (Status s : h) counts[s.ordinal()]++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("now: ");
        for (Status s : Status.values())
            if (lasts[s.ordinal()] > 0)
                sb.append(s.name().toLowerCase()).append('=')
                  .append(lasts[s.ordinal()]).append(' ');
        sb.append("\nfirst: ");
        for (Status s : Status.values())
            if (firsts[s.ordinal()] > 0)
                sb.append(s.name().toLowerCase()).append('=')
                  .append(firsts[s.ordinal()]).append(' ');
        sb.append("\nsequences (bottom>top):");
        int shown = 0;
        for (Map.Entry<String, Integer> e : seqs.entrySet()) {
            if (shown++ >= 6) { sb.append("  ..."); break; }
            sb.append("\n  ").append(e.getValue()).append("  ").append(e.getKey());
        }
        return sb.toString().trim();
    }
}
