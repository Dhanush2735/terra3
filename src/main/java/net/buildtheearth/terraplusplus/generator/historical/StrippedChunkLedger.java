// ============================================================
// FILE: StrippedChunkLedger.java
//
// A durable list of chunks that were CLEARED AND NOT PROPERLY REBUILT.
//
// newworld14 lost five chunks in a straight row at z=-126976: cleared by pass 1,
// refused by the guard, retried nowhere, and the refresh queue still reached 0.
// They were not in DeferredChunkRefreshLedger and nothing in the save said they
// existed - the only trace was their wool column. "queue 0" is not allowed to
// mean "nothing left behind", so every chunk that ends a refresh with less than
// half of what it should hold is written here, counted in
// terra_refresh_report.txt, and re-queued as soon as it is loaded and near a
// player again.
//
// Entry: 8 bytes chunk key, 4 bytes reason, 4 bytes blocks on record,
//        4 bytes year it was attempted for.  Reasons:
//   1 = BROKEN     - nothing stands where the record says content was
//   2 = ORPHANED   - blocks were placed but the ownership list came out empty
//                    (these cannot be cleared next jump: they will stack)
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class StrippedChunkLedger {

    public static final int BROKEN = 1;
    public static final int ORPHANED = 2;

    private static final int MAGIC = 0x54505343; // TPSC
    private static final int VERSION = 1;
    private static final int MAX_ENTRIES = 65_536;
    private static final Object LOCK = new Object();

    private static Path root, file;
    private static final Map<Long, int[]> entries = new LinkedHashMap<>();

    private StrippedChunkLedger() {}

    private static boolean init(ServerLevel level) {
        if (level == null || level.dimension() != Level.OVERWORLD) return false;
        Path requested = level.getServer().getWorldPath(LevelResource.ROOT);
        synchronized (LOCK) {
            if (requested.equals(root) && file != null) return true;
            root = requested;
            file = requested.resolve("data").resolve("terra_chunk_index")
                .resolve("stripped.bin");
            entries.clear();
            try {
                if (!Files.exists(file)) return true;
                try (DataInputStream in = new DataInputStream(
                        new BufferedInputStream(Files.newInputStream(file)))) {
                    if (in.readInt() != MAGIC || in.readInt() != VERSION) return false;
                    int count = in.readInt();
                    if (count < 0 || count > MAX_ENTRIES) return false;
                    for (int i = 0; i < count; i++) {
                        long key = in.readLong();
                        entries.put(key, new int[]{in.readInt(), in.readInt(), in.readInt()});
                    }
                }
                return true;
            } catch (Exception ignored) {
                entries.clear();
                return false;
            }
        }
    }

    /** Remember that this chunk came out of a refresh damaged. */
    public static void record(ServerLevel level, int cx, int cz,
                              int reason, int blocks, int year) {
        if (!init(level)) return;
        synchronized (LOCK) {
            long key = key(cx, cz);
            int[] previous = entries.get(key);
            if (previous != null && previous[0] == reason
                    && previous[1] == blocks) return;      // unchanged, no write
            if (previous == null && entries.size() >= MAX_ENTRIES) return;
            entries.put(key, new int[]{reason, blocks, year});
            save();
        }
    }

    /** The chunk is healthy again (or its blocks are owned again): forget it. */
    public static void remove(ServerLevel level, int cx, int cz) {
        if (!init(level)) return;
        synchronized (LOCK) {
            if (entries.remove(key(cx, cz)) != null) save();
        }
    }

    public static boolean isStripped(ServerLevel level, int cx, int cz) {
        if (!init(level)) return false;
        synchronized (LOCK) { return entries.containsKey(key(cx, cz)); }
    }

    public static int size() {
        synchronized (LOCK) { return entries.size(); }
    }

    /** -> [[cx, cz, reason, blocks, year], ...] */
    public static List<int[]> list() {
        synchronized (LOCK) {
            List<int[]> out = new ArrayList<>(entries.size());
            for (Map.Entry<Long, int[]> e : entries.entrySet()) {
                long k = e.getKey();
                int[] v = e.getValue();
                out.add(new int[]{(int) (k >> 32), (int) k,
                    v[0], v[1], v[2]});
            }
            return out;
        }
    }

    public static int brokenCount() {
        synchronized (LOCK) {
            int n = 0;
            for (int[] v : entries.values()) if (v[0] == BROKEN) n++;
            return n;
        }
    }

    public static int orphanedCount() {
        synchronized (LOCK) {
            int n = 0;
            for (int[] v : entries.values()) if (v[0] == ORPHANED) n++;
            return n;
        }
    }

    public static void flush() { synchronized (LOCK) { if (file != null) save(); } }

    private static void save() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(tmp, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING)))) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeInt(entries.size());
                for (Map.Entry<Long, int[]> e : entries.entrySet()) {
                    out.writeLong(e.getKey());
                    out.writeInt(e.getValue()[0]);
                    out.writeInt(e.getValue()[1]);
                    out.writeInt(e.getValue()[2]);
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {}
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }
}
