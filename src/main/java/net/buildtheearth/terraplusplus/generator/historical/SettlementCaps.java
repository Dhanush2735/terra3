// ============================================================
// FILE: SettlementCaps.java
//
// M1 of the case-3 plan: the measured SETTLEMENT EXTENT is a cap,
// not a hint.
//
// If a cell was already built-up in 1975 (GHSL epoch), no undated
// building inside it can have been built in 2010. That single fact
// removes the worst error class in the current model (placing old
// buildings in recent decades) BY CONSTRUCTION rather than by
// tuning.
//
// WHERE THE NUMBERS COME FROM
// ---------------------------
// This class ships NO data. It reads a plain TSV the server owner
// generates from an open dataset:
//
//     config/terra/settlement_caps.tsv
//     # lat<TAB>lon<TAB>year
//     48.1372  11.5755  1975
//     48.1373  11.5758  1990
//
// or the file named by -Dterra.settlementCaps=<path>.
//
// Suggested sources (all free):
//   * GHSL built-up epochs 1975 / 1990 / 2000 / 2015  (30 m, global)
//   * DLR WSF Evolution 1985-2015 (year per 30 m pixel, global)
//   * Google Open Buildings Temporal 2016-2023 (Global South)
//
// The convention: the row's year is the first year the cell was
// seen built-up. A building there cannot start later than that.
// Rows are grouped into 0.01 deg cells (~1.1 km) so a file only
// needs one row per cell that matters.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class SettlementCaps {

    /** ~1.1 km cells: coarse enough that one row covers a district block. */
    public static final double CELL_DEG = 0.01;
    public static final String DEFAULT_PATH = "config/terra/settlement_caps.tsv";

    private static volatile SettlementCaps instance;
    private static volatile boolean loaded;

    private final Map<Long, Integer> caps;

    private SettlementCaps(Map<Long, Integer> caps) { this.caps = caps; }

    private static long key(double lat, double lon) {
        long ci = (long) Math.floor(lat / CELL_DEG);
        long cj = (long) Math.floor(lon / CELL_DEG);
        return (ci << 32) ^ (cj & 0xffffffffL);
    }

    private static SettlementCaps load() {
        Map<Long, Integer> map = new HashMap<>();
        String path = System.getProperty("terra.settlementCaps", DEFAULT_PATH);
        Path p = Path.of(path);
        if (Files.isReadable(p)) {
            try {
                List<String> lines = Files.readAllLines(p);
                for (String line : lines) {
                    if (line.isBlank() || line.startsWith("#")) continue;
                    String[] f = line.trim().split("[\\t ,]+");
                    if (f.length < 3) continue;
                    try {
                        double lat = Double.parseDouble(f[0]);
                        double lon = Double.parseDouble(f[1]);
                        int year = (int) Double.parseDouble(f[2]);
                        if (year < 1000 || year > 2100) continue;
                        long k = key(lat, lon);
                        Integer prev = map.get(k);
                        // earliest year wins: the cell was built-up AT LEAST by then
                        if (prev == null || year < prev) map.put(k, year);
                    } catch (NumberFormatException ignored) {
                        // a malformed row must not break the world
                    }
                }
            } catch (IOException e) {
                // unreadable file = no caps; the model degrades to its previous behaviour
            }
        }
        return new SettlementCaps(map);
    }

    public static SettlementCaps get() {
        if (!loaded) {
            synchronized (SettlementCaps.class) {
                if (!loaded) {
                    instance = load();
                    loaded = true;
                }
            }
        }
        return instance;
    }

    /** Year the cell is known to be built-up by, or NO_CAP. */
    public int capAt(double lat, double lon) {
        Integer v = caps.get(key(lat, lon));
        return v == null ? Existence.NO_CAP : v;
    }

    public int size() { return caps.size(); }

    /** For the log line: proves whether a cap file was actually loaded. */
    public static String report() {
        SettlementCaps c = get();
        return "settlement-caps=" + c.size() + (c.size() == 0
                ? " (none: place config/terra/settlement_caps.tsv to enable M1)"
                : " cells");
    }
}
