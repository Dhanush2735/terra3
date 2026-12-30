// ============================================================
// FILE: RefreshAudit.java   (read-only)
//
// Answers one question, and answers it WITHOUT touching a block:
//
//   "If I jump years in this world, will the old buildings be
//    replaced cleanly, or will the new ones be built on top of
//    the old ones?"
//
// The mod can replace cleanly ONLY where it has a notebook entry
// (GeneratedBlockOwnershipIndex) saying which blocks it placed.
// No notebook = it is not allowed to delete anything = overlap.
//
// So every loaded chunk falls into one of four buckets:
//
//   OK          notebook present, chunk already built for the
//               current year. Nothing to do.
//   WILL_SWAP   notebook present, chunk built for another year.
//               A jump replaces it cleanly. This is the normal,
//               healthy case for a world being explored over time.
//   UNTRACKED   no notebook AND no recorded year: the mod has no
//               record of ever building here. Either wilderness,
//               or a world older than the notebook.
//   SUSPECT     no notebook BUT a recorded year: the index claims
//               this chunk was built at year Y and yet there is no
//               list of what was built. That is the overlap risk —
//               this is the number that matters.
//
// This class only READS. It never clears, places, commits or
// marks anything. Running it is as safe as opening a map.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;

public final class RefreshAudit {

    private static final Logger LOGGER =
        LogManager.getLogger("Terra++RefreshAudit");

    /** How many example coordinates to print per problem bucket. */
    private static final int EXAMPLES = 5;

    private RefreshAudit() {}

    /** The four buckets, as a value so they can be tested without a
     *  running world (the classification is the part that decides
     *  whether a jump is safe — it must not be untestable). */
    public enum Bucket { OK, WILL_SWAP, UNTRACKED, SUSPECT }

    /** Pure classification. year = Integer.MIN_VALUE means "no record". */
    public static Bucket classify(int year, int owned, int current) {
        boolean hasNotebook = owned > 0;
        boolean hasYear = year != Integer.MIN_VALUE;
        if (hasNotebook) return year == current ? Bucket.OK : Bucket.WILL_SWAP;
        return hasYear ? Bucket.SUSPECT : Bucket.UNTRACKED;
    }

    public record Result(
            int currentYear,
            int loaded,
            int ok,
            int willSwap,
            int untracked,
            int suspect,
            List<String> suspectExamples,
            List<String> untrackedExamples) {

        /** True when nothing in this world can overlap. */
        public boolean clean() { return suspect == 0; }

        /** Plain-language one-liner for chat. */
        public String headline() {
            if (loaded == 0) {
                return "No chunks loaded yet — walk around, then run it again.";
            }
            if (suspect == 0) {
                return "Clean: " + willSwap + " chunk(s) will be replaced "
                    + "cleanly on a jump; nothing can end up doubled.";
            }
            return "RISK: " + suspect + " of " + loaded + " loaded chunk(s) "
                + "were built before the mod kept records. On a jump the new "
                + "year will be built on top of the old one there.";
        }
    }

    /**
     * Scan the currently loaded chunks. Read-only, no world writes,
     * no index writes. Safe to call on a live server.
     */
    public static Result scan(ServerLevel level) {
        int current = TerraTimeManager.getCurrentYear();
        List<ChunkPos> loaded = PersistentChunkRefreshIndex
            .getLoadedChunkSnapshot(level);

        int ok = 0, willSwap = 0, untracked = 0, suspect = 0;
        List<String> suspectEx = new ArrayList<>();
        List<String> untrackedEx = new ArrayList<>();

        for (ChunkPos pos : loaded) {
            int year = PersistentChunkRefreshIndex
                .getChunkYear(level, pos.x, pos.z);
            int owned = GeneratedBlockOwnershipIndex
                .ownedCount(level, pos);

            // owned == -1 means the notebook is not usable for this
            // world at all; count as unknown rather than pretend.
            switch (classify(year, owned, current)) {
                case OK -> ok++;
                case WILL_SWAP -> willSwap++;
                case UNTRACKED -> {
                    untracked++;
                    if (untrackedEx.size() < EXAMPLES) {
                        untrackedEx.add("[" + pos.x + "," + pos.z + "]");
                    }
                }
                case SUSPECT -> {
                    suspect++;
                    if (suspectEx.size() < EXAMPLES) {
                        suspectEx.add("[" + pos.x + "," + pos.z + "]"
                            + " year=" + year + " owned=" + owned);
                    }
                }
            }
        }

        Result r = new Result(current, loaded.size(), ok, willSwap,
            untracked, suspect, suspectEx, untrackedEx);

        LOGGER.info("REFRESH_AUDIT year={} loaded={} ok={} willSwap={} "
            + "untracked={} suspect={}",
            current, r.loaded(), ok, willSwap, untracked, suspect);
        return r;
    }

    /** Multi-line chat text. */
    public static String report(ServerLevel level) {
        Result r = scan(level);
        StringBuilder sb = new StringBuilder();
        sb.append("§6[Terra++] Refresh audit§r §7(read-only, nothing changed)§r\n");
        sb.append("§7  year now: §f").append(r.currentYear()).append("§r\n");
        sb.append("§7  loaded chunks: §f").append(r.loaded()).append("§r\n");
        sb.append("§7  already built for this year: §a").append(r.ok()).append("§r\n");
        sb.append("§7  will be replaced cleanly on a jump: §a")
          .append(r.willSwap()).append("§r\n");
        sb.append("§7  no record at all (wilderness or old world): §e")
          .append(r.untracked()).append("§r\n");
        sb.append("§7  built but no record (overlap risk): ")
          .append(r.suspect() == 0 ? "§a0" : "§c" + r.suspect()).append("§r\n");
        if (!r.suspectExamples().isEmpty()) {
            sb.append("§c  examples: §7")
              .append(String.join(" ", r.suspectExamples())).append("§r\n");
        }
        sb.append("§f  ").append(r.headline());
        return sb.toString();
    }
}
