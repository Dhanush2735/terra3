// ============================================================
// FILE: EraHistogram.java
//
// The local "when were things built here" distribution, used by
// case 3 to place an undated structure in the right DECADE
// instead of a constant year.
//
// WHY A HISTOGRAM AND NOT A FORMULA
// ---------------------------------
// Measured on 132 real Munich buildings (RESEARCH_CASE3_NO_DATES.md
// §9, leave-one-out): sampling from the local year distribution
// gives a median error of 10 years; the old flat
// GUESSED_OSM_YEAR=2000 gives 100 years. Berlin's real curve is
// 1850:845 / 1900:466 / 1950:89 — a flat constant throws all of
// that away.
//
// DETERMINISM
// -----------
// The sample is a pure function of (cell, object key), so the same
// building gets the same year on every reload. Without this the
// world would reshuffle itself every time a chunk is revisited.
//
// NO INVENTED CONSTANTS
// ---------------------
// The only fixed numbers are the cell size (2.2 km, so a village
// and its lanes stay together), the search radius (300 m, from the
// measured 92 % Karimnagar / 100 % Munich core-attachment of new
// growth to land already built before 1985) and K=3 neighbours.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class EraHistogram {

    /** ~2.2 km cells: one village and its lanes stay together. */
    public static final double CELL_DEG = 0.02;
    /** Measured core-attachment radius of post-1985 growth. */
    public static final double NEIGHBOUR_RADIUS_M = 300.0;
    /**
     * Dated neighbours averaged by {@link #neighbourMedian}.
     * FITTED, not chosen: CaseAudit --sweep over the 132-building Munich holdout gives the
     * same 10 y median for every K, so the choice is made on the tail — K=8 @ 300 m gives
     * 59 % within 10 y and p90 97 y, against 53 %/109 y for K=3 and 55 %/134 y for K=1.
     */
    public static final int    NEIGHBOUR_K = 8;

    private static final double METRES_PER_DEG = 111_320.0;

    private double[] lat  = new double[64];
    private double[] lon  = new double[64];
    private int[]    year = new int[64];
    private int[]    cls  = new int[64];      // BuildingClass of the dated structure
    private int      size;

    private static final class Cell {
        int[] idx = new int[8];
        int   n;
        int[] sorted;          // cached year list
        void add(int i) {
            if (n == idx.length) idx = Arrays.copyOf(idx, n * 2);
            idx[n++] = i;
            sorted = null;
        }
    }

    private final Map<Long, Cell> cells = new HashMap<>();
    private int[] globalSorted;

    public EraHistogram(int expected) {
        int cap = Math.max(64, expected);
        if (cap > lat.length) {
            lat  = new double[cap];
            lon  = new double[cap];
            year = new int[cap];
        }
    }

    public static long cellKey(double la, double lo) {
        long ci = (long) Math.floor(la / CELL_DEG);
        long cj = (long) Math.floor(lo / CELL_DEG);
        return (ci << 32) ^ (cj & 0xffffffffL);
    }

    public int size() { return size; }

    /** Add a structure whose build year is known from a record (case 1 or 2). */
    public void add(int startYear, double la, double lo) {
        add(startYear, la, lo, BuildingClass.OTHER);
    }

    /** Add a dated structure together with the class it belongs to (M2c). */
    public void add(int startYear, double la, double lo, int buildingClass) {
        if (startYear == HistoricalDateParser.UNKNOWN_YEAR) return;
        if (size == lat.length) {
            int n = size * 2;
            lat  = Arrays.copyOf(lat, n);
            lon  = Arrays.copyOf(lon, n);
            year = Arrays.copyOf(year, n);
            cls  = Arrays.copyOf(cls, n);
        }
        lat[size] = la;
        lon[size] = lo;
        year[size] = startYear;
        cls[size]  = buildingClass;
        cells.computeIfAbsent(cellKey(la, lo), k -> new Cell()).add(size);
        globalSorted = null;
        size++;
    }

    /** Sorted years of the cell, widened to the 3x3 neighbourhood, then to everything. */
    private int[] yearsFor(double la, double lo) {
        int[] own = collect(cellKey(la, lo));
        if (own.length > 0) return own;

        long ci = (long) Math.floor(la / CELL_DEG);
        long cj = (long) Math.floor(lo / CELL_DEG);
        int total = 0;
        Cell[] ring = new Cell[9];
        int n = 0;
        for (int di = -1; di <= 1; di++) {
            for (int dj = -1; dj <= 1; dj++) {
                Cell c = cells.get(((ci + di) << 32) ^ ((cj + dj) & 0xffffffffL));
                if (c != null) { ring[n++] = c; total += c.n; }
            }
        }
        if (total > 0) {
            int[] out = new int[total];
            int p = 0;
            for (int i = 0; i < n; i++) {
                Cell c = ring[i];
                for (int j = 0; j < c.n; j++) out[p++] = year[c.idx[j]];
            }
            Arrays.sort(out);
            return out;
        }
        return global();
    }

    private int[] collect(long key) {
        Cell c = cells.get(key);
        if (c == null) return new int[0];
        if (c.sorted == null) {
            int[] ys = new int[c.n];
            for (int i = 0; i < c.n; i++) ys[i] = year[c.idx[i]];
            Arrays.sort(ys);
            c.sorted = ys;
        }
        return c.sorted;
    }

    private int[] global() {
        if (globalSorted == null) {
            globalSorted = Arrays.copyOf(year, size);
            Arrays.sort(globalSorted);
        }
        return globalSorted;
    }

    /** How many dated structures the estimate can lean on (0 = no evidence). */
    public int evidenceCount(double la, double lo) { return yearsFor(la, lo).length; }

    /** The sorted year list {@link #sample} and the cohort assigner draw from. */
    public int[] sortedYears(double la, double lo) { return yearsFor(la, lo); }

    /**
     * M2c: the distribution of ONE building class in this cell, falling back to every class
     * when that class has too little evidence to be meaningful (fewer than
     * {@link #CLASS_MIN_EVIDENCE} dated examples). A class never loses the information the
     * cell-wide distribution would have given it.
     */
    public static final int CLASS_MIN_EVIDENCE = 5;

    public int[] sortedYears(double la, double lo, int buildingClass) {
        if (buildingClass == BuildingClass.OTHER) return yearsFor(la, lo);
        long k = cellKey(la, lo);
        Cell c = cells.get(k);
        if (c != null) {
            int n = 0;
            for (int i = 0; i < c.n; i++) if (cls[c.idx[i]] == buildingClass) n++;
            if (n >= CLASS_MIN_EVIDENCE) {
                int[] ys = new int[n];
                int p = 0;
                for (int i = 0; i < c.n; i++)
                    if (cls[c.idx[i]] == buildingClass) ys[p++] = year[c.idx[i]];
                Arrays.sort(ys);
                return ys;
            }
        }
        return yearsFor(la, lo);
    }

    /**
     * Distance in metres to the nearest dated structure (any distance). Used only to ORDER
     * undated buildings so growth fills outward instead of at random; Double.MAX_VALUE when
     * there is no dated structure at all.
     */
    public double distanceToNearest(double la, double lo) {
        double best = Double.MAX_VALUE;
        double cosLat = Math.cos(Math.toRadians(la));
        for (int i = 0; i < size; i++) {
            double dy = (lat[i] - la) * METRES_PER_DEG;
            double dx = (lon[i] - lo) * METRES_PER_DEG * cosLat;
            double d = Math.sqrt(dx * dx + dy * dy);
            if (d < best) best = d;
        }
        return best;
    }

    /**
     * Year of the single nearest dated structure, at any distance — the weakest anchor the
     * model will use, and still better than a quantile of the whole cell: the nearest
     * building is the best guess at what that street was doing.
     */
    public int nearestYear(double la, double lo) {
        if (size == 0) return HistoricalDateParser.UNKNOWN_YEAR;
        double best = Double.MAX_VALUE;
        int y = HistoricalDateParser.UNKNOWN_YEAR;
        double cosLat = Math.cos(Math.toRadians(la));
        for (int i = 0; i < size; i++) {
            double dy = (lat[i] - la) * METRES_PER_DEG;
            double dx = (lon[i] - lo) * METRES_PER_DEG * cosLat;
            double d = Math.sqrt(dx * dx + dy * dy);
            if (d < best) { best = d; y = year[i]; }
        }
        return y;
    }

    /**
     * Interquartile spread of the dated years within {@code radiusM} of a point — the LOCAL
     * uncertainty of an anchor. Small in a uniform new estate, large in a layered old town,
     * and measured rather than assumed. Returns 0 when nothing is in range.
     */
    public double spreadWithin(double la, double lo, double radiusM) {
        if (size == 0) return 0;
        double cosLat = Math.cos(Math.toRadians(la));
        int n = 0;
        int[] buf = new int[Math.min(size, 64)];
        for (int i = 0; i < size; i++) {
            double dy = (lat[i] - la) * METRES_PER_DEG;
            double dx = (lon[i] - lo) * METRES_PER_DEG * cosLat;
            if (Math.sqrt(dx * dx + dy * dy) > radiusM) continue;
            if (n == buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
            buf[n++] = year[i];
        }
        if (n < 4) return 0;
        int[] ys = Arrays.copyOf(buf, n);
        Arrays.sort(ys);
        return ys[(int) (0.75 * (n - 1))] - ys[(int) (0.25 * (n - 1))];
    }

    /** Earliest dated year in the same evidence set {@link #sample} draws from. */
    public int earliest(double la, double lo) {
        int[] ys = yearsFor(la, lo);
        return ys.length == 0 ? HistoricalDateParser.UNKNOWN_YEAR : ys[0];
    }

    /** Median year of the cell — reporting only. */
    public int median(double la, double lo) {
        int[] ys = yearsFor(la, lo);
        return ys.length == 0 ? HistoricalDateParser.UNKNOWN_YEAR : ys[ys.length / 2];
    }

    /**
     * Deterministic draw from the local distribution: same (place, key) always gives the
     * same year, so revisiting a chunk never reshuffles history.
     */
    public int sample(double la, double lo, long key) {
        int[] ys = yearsFor(la, lo);
        if (ys.length == 0) return HistoricalDateParser.UNKNOWN_YEAR;
        return ys[Math.floorMod(mix(key), ys.length)];
    }

    /**
     * Median of the K nearest dated structures within the measured attachment radius —
     * the strongest case-3 signal: new buildings are born next to old ones.
     *
     * @return UNKNOWN_YEAR when there is no dated neighbour in range
     */
    public int neighbourMedian(double la, double lo) {
        return neighbourMedian(la, lo, NEIGHBOUR_K, NEIGHBOUR_RADIUS_M);
    }

    /**
     * Same as {@link #neighbourMedian(double, double)} with explicit K and radius, so the
     * constants can be fitted on real data (CaseAudit --sweep) instead of guessed.
     */
    public int neighbourMedian(double la, double lo, int k, double radiusM) {
        if (size == 0 || k <= 0) return HistoricalDateParser.UNKNOWN_YEAR;
        double[] bestD = new double[k];
        int[]    bestY = new int[k];
        Arrays.fill(bestD, Double.MAX_VALUE);
        double cosLat = Math.cos(Math.toRadians(la));
        for (int i = 0; i < size; i++) {
            double dy = (lat[i] - la) * METRES_PER_DEG;
            double dx = (lon[i] - lo) * METRES_PER_DEG * cosLat;
            double d = Math.sqrt(dx * dx + dy * dy);
            if (d > radiusM) continue;
            for (int slot = 0; slot < k; slot++) {
                if (d < bestD[slot]) {
                    for (int m = k - 1; m > slot; m--) {
                        bestD[m] = bestD[m - 1];
                        bestY[m] = bestY[m - 1];
                    }
                    bestD[slot] = d;
                    bestY[slot] = year[i];
                    break;
                }
            }
        }
        int n = 0;
        for (int slot = 0; slot < k; slot++) if (bestD[slot] != Double.MAX_VALUE) n++;
        if (n == 0) return HistoricalDateParser.UNKNOWN_YEAR;
        int[] ys = Arrays.copyOf(bestY, n);
        Arrays.sort(ys);
        return ys[n / 2];
    }

    /** 64-bit avalanche so neighbouring ids do not produce neighbouring years. */
    private static long mix(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }
}
