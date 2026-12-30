// ============================================================
// FILE: RefreshReport.java
//
// Answers, without a log file: "after my last jump, what actually
// happened?" Written to world/data/terra_refresh_report.txt on
// world stop, so the next time a world is zipped the state can be
// read instead of guessed.
//
// It exists because a world was received with 604 chunks stamped
// for year 1900, zero notebook entries, and no way to tell from
// the files whether the refresh had run, parked, or never started.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;

public final class RefreshReport {

    private static final Logger LOGGER = LogManager.getLogger("Terra++RefreshReport");

    private RefreshReport() {}

    public static void write(ServerLevel level) {
        if (level == null) return;
        try {
            Path out = level.getServer().getWorldPath(LevelResource.ROOT)
                .resolve("data").resolve("terra_refresh_report.txt");
            StringBuilder sb = new StringBuilder();
            sb.append("Terra++ refresh report\n");
            sb.append("written            : ").append(LocalDateTime.now()).append('\n');
            sb.append("year               : ").append(TerraTimeManager.getCurrentYear()).append('\n');
            sb.append("scale              : ").append(TerraTimeManager.getTimeScale()).append("x\n");
            sb.append("jump generation    : ").append(PersistentChunkRefreshIndex.getGeneration()).append('\n');
            sb.append("last jump year     : ").append(PersistentChunkRefreshIndex.getLastJumpYear()).append('\n');
            sb.append("loaded chunks      : ").append(PersistentChunkRefreshIndex.getLoadedChunkCount()).append('\n');
            sb.append("refresh queue      : ")
              .append(net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.getRefreshQueueSize())
              .append('\n');
            sb.append("notebook chunks    : ").append(GeneratedBlockOwnershipIndex.recordedChunkCount())
              .append("   (0 = every chunk built so far is un-clearable; next jump will stack)\n");
            sb.append("notebook storage   : data/terra_generated_ownership/chunks/r.<rx>.<rz>/<cx>.<cz>.bin\n");
            // Pending work that is NOT in the in-memory queue: without these
            // lines "refresh queue: 0" could hide finished-looking damage.
            sb.append("stripped chunks    : ").append(StrippedChunkLedger.size())
              .append("  (brown ").append(StrippedChunkLedger.brokenCount())
              .append(" / gray ").append(StrippedChunkLedger.orphanedCount())
              .append(")  -> data/terra_chunk_index/stripped.bin\n");
            sb.append("saved-away work    : boundary pairs ")
              .append(BoundaryPairRefreshLedger.pendingSize())
              .append(", deferred chunks ")
              .append(DeferredChunkRefreshLedger.pendingSize()).append('\n');
            sb.append('\n');
            sb.append("chunk year index (stamped chunks by year):\n");
            Map<Integer, Integer> hist = PersistentChunkRefreshIndex.yearHistogram();
            if (hist.isEmpty()) sb.append("  (none)\n");
            else hist.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(12)
                .forEach(e -> sb.append("  ").append(e.getKey()).append(" : ")
                    .append(e.getValue()).append(" chunks\n"));
            sb.append('\n');
            // ── LEDGER CROSS-CHECK ────────────────────────────────
            // The failure this catches: a chunk whose buildings were cleared
            // during a jump, never rebuilt, stamped as done, and whose notebook
            // was deleted because the new list was empty. From the files alone
            // that is invisible without comparing the two records.
            try {
                int attributed = 0, holes = 0;
                StringBuilder where = new StringBuilder();
                for (int[] e : net.buildtheearth.terraplusplus.generator.osm
                        .OsmBlockAttributionIndex.chunksWithBlocks()) {
                    attributed++;
                    var pos = new net.minecraft.world.level.ChunkPos(e[0], e[1]);
                    if (GeneratedBlockOwnershipIndex.ownedCount(level, pos) <= 0) {
                        holes++;
                        if (holes <= 5) where.append(" [").append(e[0]).append(',')
                            .append(e[1]).append(']');
                    }
                }
                sb.append("ledger             : ").append(attributed)
                  .append(" chunks with placed blocks, ").append(holes)
                  .append(" with no ownership list");
                if (holes > 0) sb.append(" -> cleared but not rebuilt?").append(where)
                    .append("  (repair: tools/mark_for_rebuild.py)");
                else sb.append("  (clean)");
                sb.append('\n');
            } catch (Exception e) {
                sb.append("ledger             : unavailable: ").append(e.getMessage()).append('\n');
            }
            sb.append('\n');
            sb.append("refresh engine     : ");
            try {
                var gen = net.buildtheearth.terraplusplus.generator.TerraChunkGenerator.activeInstance;
                sb.append(gen != null ? gen.getRefreshEngine().describe() : "no active generator");
            } catch (Exception e) {
                sb.append("unavailable: ").append(e.getMessage());
            }
            sb.append('\n');
            sb.append("evidence layers    : ").append(SettlementCaps.report())
              .append(" · ").append(StockWeights.report()).append('\n');
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString());
            LOGGER.info("Wrote refresh report to {}", out);
        } catch (Exception e) {
            LOGGER.warn("Refresh report not written: {}", e.getMessage());
        }
    }
}
