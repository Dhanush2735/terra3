// ============================================================
// FILE: CohortAssigner.java
//
// M2 + M3 + M4 of the case-3 plan: stop giving each building an
// independent year and assign a COHORT instead.
//
// WHY
// ---
// Measured on 132 held-out Munich buildings, the per-building model
// produced 29 distinct years for 132 buildings, put 82 of them in
// runs of 5+ identical years, and scored Moran's I = 0.309 against
// a true 0.083 — 3.7x too clustered. It was copying a neighbour's
// year instead of placing a building near it. The player sees the
// street, not the metadata.
//
// HOW
// ---
// Per cell (2.2 km, shared with EraHistogram):
//
//   1. Buildings with a dated neighbour are ordered by that date.
//      Buildings without are ordered by distance from the nearest
//      dated building, so rings fill outward (measured creep:
//      3.1 m/yr in the Karimnagar district).
//   2. Scored buildings are placed at their own anchor date plus a
//      deterministic offset drawn from the LOCAL spread (p75-p25 of
//      the cell's dated years). The spread is measured per cell, so
//      a uniform new town gets almost no jitter and a layered old
//      town gets more — no global constant to defend.
//   3. Unscored buildings take QUANTILES of the cell's dated-year
//      distribution, so the cell reproduces the target distribution
//      exactly instead of sampling it (which is what produced the
//      52%-vs-25% decade inflation).
//   4. Everything is clamped by the settlement floor and by the
//      witness cap (M1: GHSL/WSF presence, VIDA/Microsoft/OSM).
//
// Determinism: order depends only on (score, distance, id) and the
// offset only on a hash of the id, so a chunk rebuilt tomorrow gets
// the same history.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class CohortAssigner {

    private CohortAssigner() {}

    /** One undated structure waiting for a cohort position. */
    public static final class Item {
        public final long   key;
        public final double lat, lon;
        /** Reference the caller reads the answer back from (an OsmStructure, usually). */
        public final Object ref;

        /** First year the structure is known to exist (witness), or Existence.NO_CAP. */
        public int cap   = Existence.NO_CAP;
        /** Settlement floor for this position. */
        public int floor = 0;
        /** Anchor year from dated neighbours, UNKNOWN_YEAR when there is none. */
        public int score = HistoricalDateParser.UNKNOWN_YEAR;
        /** Filled by assign(). */
        public int start = HistoricalDateParser.UNKNOWN_YEAR;
        /** Distance to the nearest dated building, metres (ordering key for the unscored). */
        public double coreDistance = Double.MAX_VALUE;
        /** BuildingClass of this structure, so it draws from its own class's distribution. */
        public int cls = BuildingClass.OTHER;

        public Item(long key, double lat, double lon, Object ref) {
            this.key = key;
            this.lat = lat;
            this.lon = lon;
            this.ref = ref;
        }
    }

    /**
     * Assign cohorts and write {@link Item#start}.
     *
     * @param items  every undated structure in the tile
     * @param dated  the dated structures of the same tile (cases 1 + 2)
     * @return number of items that received a year
     */
    public static int assign(List<Item> items, EraHistogram dated) {
        if (items.isEmpty()) return 0;

        // ── evidence per item, before ordering ──
        for (Item it : items) {
            int nb = dated == null ? HistoricalDateParser.UNKNOWN_YEAR
                                   : dated.neighbourMedian(it.lat, it.lon);
            it.score = nb;
            it.coreDistance = dated == null ? Double.MAX_VALUE
                                            : dated.distanceToNearest(it.lat, it.lon);
        }

        // ── group by cell so each neighbourhood gets its own distribution ──
        Map<Long, List<Item>> cells = new HashMap<>();
        for (Item it : items)
            cells.computeIfAbsent(EraHistogram.cellKey(it.lat, it.lon), k -> new ArrayList<>()).add(it);

        int assigned = 0;
        for (List<Item> cell : cells.values())
            assigned += assignCell(cell, dated);
        return assigned;
    }

    // ── which branch placed the building (diagnostics: proves where the model actually works) ──
    private static final java.util.concurrent.atomic.AtomicInteger
            N_SCORED = new java.util.concurrent.atomic.AtomicInteger(),
            N_QUANTILE = new java.util.concurrent.atomic.AtomicInteger(),
            N_ANCHOR = new java.util.concurrent.atomic.AtomicInteger(),
            N_UNPLACED = new java.util.concurrent.atomic.AtomicInteger();

    public static void resetStats() {
        N_SCORED.set(0); N_QUANTILE.set(0); N_ANCHOR.set(0); N_UNPLACED.set(0);
    }

    public static String statsLine() {
        return "placed by: dated-neighbour=" + N_SCORED.get()
             + " quantile=" + N_QUANTILE.get()
             + " nearest-anchor=" + N_ANCHOR.get()
             + " unplaced=" + N_UNPLACED.get();
    }

    /**
     * Buildings closer than this belong to one build episode (a terrace row, an estate, a
     * post-war reconstruction) and should not get independent decades. 60 m is roughly one
     * plot depth on either side of a lane — the scale at which OSM footprints in a block
     * actually touch each other.
     */
    public static final double BLOCK_RADIUS_M = 60.0;

    /**
     * Which rule places a building that has no dated neighbour inside 300 m:
     *
     *   quantile (default) — take a quantile of the local year distribution. Measured on a
     *                        75/25 Munich split: Moran's I 0.08 against a true -0.03, i.e.
     *                        the street mixes decades the way a real street does. Cost:
     *                        roughly 5 points of within-10-years accuracy.
     *   anchor            — anchor on the nearest dated building at any distance. Measured:
     *                        Moran's I 0.48 (too clustered — whole lanes share a decade),
     *                        but ~5 points better within-10-years.
     *
     * Default is quantile because the player sees the street, not the house's metadata.
     * -Dterra.time.cohortMode=anchor restores the accuracy-first behaviour.
     */
    private static final boolean QUANTILE_MODE;
    static {
        String v = System.getProperty("terra.time.cohortMode", "quantile");
        QUANTILE_MODE = !(v.equalsIgnoreCase("anchor") || v.equalsIgnoreCase("accuracy"));
    }

    private static int assignCell(List<Item> cell, EraHistogram dated) {
        // Order: dated-neighbour buildings first by their anchor year, then the rest by how
        // close they sit to existing building land. This is the ring ordering (M3).
        cell.sort(Comparator
                .comparingInt((Item i) -> i.score == HistoricalDateParser.UNKNOWN_YEAR ? 1 : 0)
                .thenComparingInt(i -> i.score)
                .thenComparingDouble(i -> i.coreDistance)
                .thenComparingLong(i -> i.key));

        // Target distribution: satellite stock weights when they exist (unbiased, M2b),
        // otherwise the dated sample of this cell (biased towards whatever people tag).
        // M2b + M2c: one target distribution per CLASS in this cell. Satellite stock weights,
        // when installed, replace the heritage-biased dated sample for the post-1985 share.
        double cLat = cell.get(0).lat, cLon = cell.get(0).lon;
        int[] distAll = dated == null ? new int[0]
                : dated.sortedYears(cLat, cLon, BuildingClass.OTHER);
        int[] weightedAll = StockWeights.get().targetYears(cLat, cLon, distAll);
        if (weightedAll != null && weightedAll.length > 0) distAll = weightedAll;
        java.util.Map<Integer, int[]> byClass = new java.util.HashMap<>();
        byClass.put(BuildingClass.OTHER, distAll);
        for (Item it : cell) {
            if (byClass.containsKey(it.cls)) continue;
            int[] d = dated == null ? new int[0] : dated.sortedYears(cLat, cLon, it.cls);
            int[] w = StockWeights.get().targetYears(cLat, cLon, d);
            byClass.put(it.cls, (w != null && w.length > 0) ? w : d);
        }
        int[] dist = distAll;
        int n = cell.size();
        int assigned = 0;

        // ── block clusters for the unscored buildings (M2, block-aware) ──
        int[] blockRoot = blockRoots(cell);

        for (int i = 0; i < n; i++) {
            Item it = cell.get(i);
            int[] own = byClass.get(it.cls);
            dist = (own != null && own.length > 0) ? own : distAll;
            int y;

            if (it.score != HistoricalDateParser.UNKNOWN_YEAR && dist.length > 0) {
                // M4: anchor on the neighbour date and offset it by the spread of the years
                // IMMEDIATELY AROUND the anchor (300 m), not the whole cell — so a uniform
                // estate barely jitters while a layered old town spreads, and neither number
                // is invented. Without this a street becomes one single year.
                double spread = dated.spreadWithin(it.lat, it.lon,
                        EraHistogram.NEIGHBOUR_RADIUS_M);
                double u = unitHash(it.key);              // 0..1, deterministic
                y = it.score + (int) Math.round((u - 0.5) * spread);
                N_SCORED.incrementAndGet();
            } else if (it.score != HistoricalDateParser.UNKNOWN_YEAR) {
                y = it.score;
            } else if (QUANTILE_MODE && dist.length > 0) {
                N_QUANTILE.incrementAndGet();
                int root = blockRoot[i];
                int pos = blockPosition(cell, blockRoot, root);
                y = dist[(int) ((long) pos * dist.length / Math.max(1, blockCount(blockRoot)))];
                y += (int) Math.round((unitHash(it.key ^ 0x5DEECE66DL) - 0.5) * 10);
            } else if (dated != null && dated.nearestYear(it.lat, it.lon)
                    != HistoricalDateParser.UNKNOWN_YEAR) {
                // No dated neighbour inside 300 m, but the cell has dates: anchor on the
                // NEAREST one and break the tie with the local spread. This keeps the
                // accuracy of the old rule while removing its identical-year blocks -- the
                // measured defect was 86 of 101 buildings sitting in runs of 5+ equal years.
                double spread = dated.spreadWithin(it.lat, it.lon,
                        EraHistogram.NEIGHBOUR_RADIUS_M);
                if (spread <= 0) spread = 10;   // one decade: the resolution of the data
                double u = unitHash(it.key);
                y = dated.nearestYear(it.lat, it.lon) + (int) Math.round((u - 0.5) * spread);
                N_ANCHOR.incrementAndGet();
            } else if (dist.length > 0) {
                // M2: every BLOCK takes one quantile of the local distribution, and the
                // buildings inside a block share it. Independent per-building quantiles
                // forced every lane to contain the whole city's history; a real block is
                // built in one episode.
                int root = blockRoot[i];
                int pos = blockPosition(cell, blockRoot, root);
                y = dist[(int) ((long) pos * dist.length / Math.max(1, blockCount(blockRoot)))];
                // spread inside the block by at most one decade, deterministically
                y += (int) Math.round((unitHash(it.key ^ 0x5DEECE66DL) - 0.5) * 10);
            } else {
                N_UNPLACED.incrementAndGet();
                continue;   // no evidence at all: caller leaves it unplaced
            }

            if (y < it.floor) y = it.floor;
            if (it.cap != Existence.NO_CAP && y > it.cap) y = it.cap;
            it.start = y;
            assigned++;
        }
        return assigned;
    }

    // ── block clustering (single linkage at BLOCK_RADIUS_M over unscored items) ──

    private static int[] blockRoots(List<Item> cell) {
        int n = cell.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        double cosLat = Math.cos(Math.toRadians(cell.get(0).lat));
        for (int i = 0; i < n; i++) {
            if (cell.get(i).score != HistoricalDateParser.UNKNOWN_YEAR) continue;
            for (int j = i + 1; j < n; j++) {
                if (cell.get(j).score != HistoricalDateParser.UNKNOWN_YEAR) continue;
                double dy = (cell.get(j).lat - cell.get(i).lat) * 111320.0;
                double dx = (cell.get(j).lon - cell.get(i).lon) * 111320.0 * cosLat;
                if (Math.sqrt(dx * dx + dy * dy) <= BLOCK_RADIUS_M) union(parent, i, j);
            }
        }
        for (int i = 0; i < n; i++) parent[i] = find(parent, i);
        return parent;
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra != rb) p[rb] = ra;
    }

    /** Ordinal of this block among the cell's blocks, in the cell's ring order. */
    private static int blockPosition(List<Item> cell, int[] root, int target) {
        int pos = 0;
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        for (int i = 0; i < cell.size(); i++) {
            if (root[i] == target) return pos;
            if (seen.add(root[i])) pos++;
        }
        return pos;
    }

    private static int blockCount(int[] root) {
        java.util.HashSet<Integer> s = new java.util.HashSet<>();
        for (int r : root) s.add(r);
        return s.size();
    }

    /** Deterministic 0..1 from an object key. */
    private static double unitHash(long key) {
        long z = key;
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        z = z ^ (z >>> 33);
        return (z >>> 11) * 0x1.0p-53;
    }
}
