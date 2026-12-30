// ============================================================
// FILE: CaseAudit.java
//
// Turns "the date model is better now" into a number.
//
// Leave-one-out test: take buildings whose build year is KNOWN
// from a record, hide that year, resolve them again as if they
// were case 3, and compare.
//
//   java ... CaseAudit <file.tsv>
//
// File format: id <TAB> lat <TAB> lon <TAB> trueYear [ <TAB> rawDate ]
//
// Prints, for the SAME buildings:
//   BEFORE — the old path (type/region model, flat guess floor)
//   AFTER  — existence model (neighbour -> histogram -> model), clamped by the witness cap
// plus the violation count, which is the number that must be 0:
// a start later than the year we have photographic proof the building existed.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class CaseAudit {

    private CaseAudit() {}

    private static final class Row {
        long id; double lat, lon; int year; String raw; String subType;
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--dates")) {
            rangeCheck();
            return;
        }
        if (args.length > 1 && args[0].equals("--sweep")) {
            sweep(args[1]);
            return;
        }
        if (args.length > 1 && args[0].equals("--isolated")) {
            isolated(args[1]);
            return;
        }
        if (args.length > 1 && (args[0].equals("--calibration") || args[0].equals("--snapshot"))) {
            split(args[1], args[0].equals("--snapshot"));
            return;
        }
        if (args.length > 1 && args[0].equals("--cohort")) {
            cohort(args[1]);
            return;
        }
        if (args.length > 1 && args[0].equals("--dump")) {
            dump(args[1]);
            return;
        }
        if (args[0].equals("--rules")) {
            rules();
            return;
        }
        if (args.length == 0) {
            System.out.println("usage: CaseAudit <file.tsv> | --dates");
            return;
        }
        List<Row> rows = load(args[0]);
        System.out.println("CaseAudit: " + rows.size() + " buildings with a known build year");
        if (rows.size() < 10) { System.out.println("too few rows"); return; }

        // Leave-one-out: for each target, build the evidence from everyone else.
        List<Integer> before = new ArrayList<>(), after = new ArrayList<>();
        int violCap = 0, violFloor = 0, viaNeighbour = 0, viaHist = 0, viaHeuristic = 0;
        int unchanged2000 = 0;

        for (int i = 0; i < rows.size(); i++) {
            Row t = rows.get(i);

            EraHistogram hist = new EraHistogram(rows.size());
            List<StructureDateEstimator.AnchorPoint> anchors = new ArrayList<>(rows.size());
            for (int j = 0; j < rows.size(); j++) {
                if (j == i) continue;
                Row o = rows.get(j);
                hist.add(o.year, o.lat, o.lon);
                anchors.add(new StructureDateEstimator.AnchorPoint(
                        o.lat, o.lon, o.year,
                        OsmStructureIndex.StructureType.BUILDING, null));
            }

            // BEFORE: the old path — what the shipped jar does for an undated building.
            int oldYear = StructureDateEstimator.estimate(
                    t.lat, t.lon, OsmStructureIndex.StructureType.BUILDING, null, anchors);
            before.add(Math.abs(oldYear - t.year));
            if (oldYear == 2000) unchanged2000++;

            // AFTER: the existence model.
            Existence ex = ExistenceResolver.forUndated(
                    t.lat, t.lon, t.id,
                    OsmStructureIndex.StructureType.BUILDING, null,
                    Existence.OSM_SNAPSHOT_YEAR, hist, anchors);
            after.add(Math.abs(ex.startYear - t.year));

            if (ex.startYear > Existence.OSM_SNAPSHOT_YEAR) violCap++;
            if (ex.startYear < StructureDateEstimator.getPopulationFloor(t.lat, t.lon)) violFloor++;
            switch (ex.src) {
                case NEIGHBOUR: viaNeighbour++; break;
                case HISTOGRAM: viaHist++;      break;
                default:        viaHeuristic++; break;
            }
        }

        report("BEFORE (old path)", before);
        report("AFTER  (existence model)", after);
        System.out.printf("%ncase-3 evidence used: neighbour=%d  histogram=%d  heuristic=%d%n",
                viaNeighbour, viaHist, viaHeuristic);
        System.out.printf("violations: start>witnessCap=%d  start<settlementFloor=%d  (must be 0)%n",
                violCap, violFloor);
        System.out.printf("buildings still placed at the old flat 2000: %d%n", unchanged2000);
    }

    /**
     * Self-test for the three cases: prints what each rule actually decides, so the
     * case-1 and case-2 behaviour is evidence rather than a claim.
     */
    private static void rules() {
        System.out.println("── CASE 1: OHM, with the successor rule ──");
        // 14th century building, rebuilt on the same plot in 1971
        double[] oldB = {48.1370, 48.1371, 11.5750, 11.5752};
        double[] newB = {48.1370, 48.1371, 11.5750, 11.5753};
        double ov = ExistenceResolver.overlapRatio(oldB[0], oldB[1], oldB[2], oldB[3],
                                                   newB[0], newB[1], newB[2], newB[3]);
        Existence closed = ExistenceResolver.fromOhm(1330, HistoricalDateParser.UNKNOWN_YEAR, 1971);
        Existence open   = ExistenceResolver.fromOhm(1330, HistoricalDateParser.UNKNOWN_YEAR,
                HistoricalDateParser.UNKNOWN_YEAR);
        System.out.printf("  overlap of the two versions = %.2f (threshold %.2f)%n", ov,
                ExistenceResolver.SUCCESSOR_OVERLAP);
        System.out.println("  replaced building      -> " + closed.label());
        System.out.println("  still standing         -> " + open.label());
        System.out.println("  visible 1500? " + closed.visibleIn(1500, true)
                + "    visible 1980? " + closed.visibleIn(1980, true));

        System.out.println("\n── CASE 2: OSM / Wikidata precision ──");
        java.util.Map<String, String> tags = new java.util.HashMap<>();
        tags.put("start_date", "1890s");
        Existence osmRange = ExistenceResolver.fromOsmTags(tags::get);
        System.out.println("  start_date=1890s       -> " + osmRange.label()
                + "   visible 1895? " + osmRange.visibleIn(1895, true)
                + "   visible 1899? " + osmRange.visibleIn(1899, true));
        tags.clear();
        tags.put("construction_date", "1893");
        tags.put("demolished:date", "1971");
        Existence osmFull = ExistenceResolver.fromOsmTags(tags::get);
        System.out.println("  construction+demolished-> " + osmFull.label()
                + "   visible 1950? " + osmFull.visibleIn(1950, true)
                + "   visible 1980? " + osmFull.visibleIn(1980, true));
        Existence wiki = ExistenceResolver.fromWikiData(1890, 8, HistoricalDateParser.UNKNOWN_YEAR);
        System.out.println("  Wikidata P571 1890s    -> " + wiki.label());

        System.out.println("\n── CASE 3: witness cap and settlement floor ──");
        EraHistogram hist = new EraHistogram(8);
        hist.add(1900, 48.1371, 11.5751);
        hist.add(1902, 48.1371, 11.5752);
        hist.add(1904, 48.1371, 11.5753);
        Existence bounded = ExistenceResolver.forUndated(
                48.1371, 11.5751, 42L,
                OsmStructureIndex.StructureType.BUILDING, null,
                Existence.MICROSOFT_SNAPSHOT_YEAR, hist, new ArrayList<>());
        System.out.println("  dated neighbours 1900-04, MS cap 2018 -> " + bounded.label());
        Existence capped = ExistenceResolver.forUndated(
                48.1371, 11.5751, 42L,
                OsmStructureIndex.StructureType.BUILDING, null,
                1890, hist, new ArrayList<>());
        System.out.println("  same, but witness says 1890         -> " + capped.label()
                + "   (cap wins over the neighbours)");
        Existence est = ExistenceResolver.forUndated(
                24.86, 67.00, 7L,
                OsmStructureIndex.StructureType.BUILDING, null,
                Existence.NO_CAP, new EraHistogram(4), new ArrayList<>());
        System.out.println("  Karachi, nothing at all             -> " + est.label()
                + "   (settlement floor " + StructureDateEstimator.getPopulationFloor(24.86, 67.00) + ")");
        System.out.println("  guessMode off hides modelled ones: "
                + "bounded=" + bounded.visibleIn(2000, false)
                + " sourced=" + open.visibleIn(2000, false));
    }

    /**
     * The honest worst case: what happens to a building that has NO dated neighbour within
     * 300 m — which is the situation of most rural buildings in the world.
     *
     * For every target, all other dated buildings inside the attachment radius are removed
     * before the estimate is made, so the neighbour rule cannot fire and the estimator is
     * forced onto the era histogram, exactly as it would be in a village with no records.
     */
    private static void isolated(String path) throws Exception {
        List<Row> rows = load(path);
        List<Integer> withNb = new ArrayList<>(), without = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Row t = rows.get(i);
            EraHistogram near = new EraHistogram(rows.size());
            EraHistogram far = new EraHistogram(rows.size());
            List<StructureDateEstimator.AnchorPoint> anchors = new ArrayList<>();
            double cosLat = Math.cos(Math.toRadians(t.lat));
            for (int j = 0; j < rows.size(); j++) {
                if (j == i) continue;
                Row o = rows.get(j);
                double dy = (o.lat - t.lat) * 111320.0;
                double dx = (o.lon - t.lon) * 111320.0 * cosLat;
                boolean near300 = Math.sqrt(dx * dx + dy * dy) <= EraHistogram.NEIGHBOUR_RADIUS_M;
                far.add(o.year, o.lat, o.lon);
                if (!near300) { near.add(o.year, o.lat, o.lon); anchors.add(
                        new StructureDateEstimator.AnchorPoint(o.lat, o.lon, o.year,
                                OsmStructureIndex.StructureType.BUILDING, null)); }
            }
            Existence a = ExistenceResolver.forUndated(t.lat, t.lon, t.id,
                    OsmStructureIndex.StructureType.BUILDING, null,
                    Existence.OSM_SNAPSHOT_YEAR, far, anchors);
            Existence b = ExistenceResolver.forUndated(t.lat, t.lon, t.id,
                    OsmStructureIndex.StructureType.BUILDING, null,
                    Existence.OSM_SNAPSHOT_YEAR, near, anchors);
            withNb.add(Math.abs(a.startYear - t.year));
            without.add(Math.abs(b.startYear - t.year));
        }
        report("WITH dated neighbour", withNb);
        report("WITHOUT (rural case)", without);
        System.out.println("\nthe second line is the number that matters for rural areas:");
        System.out.println("with no adjacent record, only the era histogram and the type model remain.");
    }

    /**
     * Emits true/predicted/lat/lon for every building, so the QUALITY OF THE PATTERN can be
     * measured — not just the per-building error. Case 3 exists to make a village look right,
     * and a set of independently drawn years can be individually plausible and collectively
     * nonsense (1900 next to 2010 on the same lane).
     */
    private static void dump(String path) throws Exception {
        List<Row> rows = load(path);
        StringBuilder sb = new StringBuilder("id\tlat\tlon\ttrue\tpred\n");
        for (int i = 0; i < rows.size(); i++) {
            Row t = rows.get(i);
            EraHistogram hist = new EraHistogram(rows.size());
            List<StructureDateEstimator.AnchorPoint> anchors = new ArrayList<>();
            for (int j = 0; j < rows.size(); j++) {
                if (j == i) continue;
                Row o = rows.get(j);
                hist.add(o.year, o.lat, o.lon);
                anchors.add(new StructureDateEstimator.AnchorPoint(o.lat, o.lon, o.year,
                        OsmStructureIndex.StructureType.BUILDING, null));
            }
            Existence ex = ExistenceResolver.forUndated(t.lat, t.lon, t.id,
                    OsmStructureIndex.StructureType.BUILDING, null,
                    Existence.OSM_SNAPSHOT_YEAR, hist, anchors);
            sb.append(t.id).append('\t').append(t.lat).append('\t').append(t.lon)
              .append('\t').append(t.year).append('\t').append(ex.startYear).append('\n');
        }
        Files.writeString(Path.of("/tmp/case3_dump.tsv"), sb.toString());
        System.out.println("wrote /tmp/case3_dump.tsv (" + rows.size() + " rows)");
    }

    /**
     * The realistic test: 25 % of the buildings keep their real dates (the evidence a real
     * tile has), the other 75 % are treated as undated and placed by the model. Both the old
     * per-building rule and the new cohort rule are applied to the SAME 75 %, so the
     * comparison is like-for-like.
     *
     * Writes /tmp/case3_baseline.tsv and /tmp/case3_cohort.tsv for the spatial analysis.
     */
    private static void cohort(String path) throws Exception {
        List<Row> rows = load(path);

        // Deterministic 75/25 split by id, so the test is reproducible.
        java.util.List<Row> evidence = new ArrayList<>(), unknown = new ArrayList<>();
        for (Row r : rows) {
            long h = r.id * 0x9E3779B97F4A7C15L;
            if (((h >>> 33) & 0x3) == 0) evidence.add(r); else unknown.add(r);
        }
        System.out.printf("evidence (dated) %d, to be placed %d%n", evidence.size(), unknown.size());

        EraHistogram hist = new EraHistogram(evidence.size() + 8);
        List<StructureDateEstimator.AnchorPoint> anchors = new ArrayList<>();
        for (Row r : evidence) {
            hist.add(r.year, r.lat, r.lon, BuildingClass.of(r.subType));
            anchors.add(new StructureDateEstimator.AnchorPoint(r.lat, r.lon, r.year,
                    OsmStructureIndex.StructureType.BUILDING, null));
        }

        // ── baseline: the per-building rule that shipped ──
        List<Integer> baseErr = new ArrayList<>();
        StringBuilder baseOut = new StringBuilder("id\tlat\tlon\ttrue\tpred\n");
        for (Row r : unknown) {
            Existence ex = ExistenceResolver.forUndated(r.lat, r.lon, r.id,
                    OsmStructureIndex.StructureType.BUILDING, null,
                    Existence.OSM_SNAPSHOT_YEAR, hist, anchors);
            baseErr.add(Math.abs(ex.startYear - r.year));
            baseOut.append(r.id).append('\t').append(r.lat).append('\t').append(r.lon)
                   .append('\t').append(r.year).append('\t').append(ex.startYear).append('\n');
        }
        Files.writeString(Path.of("/tmp/case3_baseline.tsv"), baseOut.toString());

        // ── cohort rule ──
        List<CohortAssigner.Item> items = new ArrayList<>();
        Map<Long, Row> byKey = new java.util.HashMap<>();
        for (Row r : unknown) {
            CohortAssigner.Item it = new CohortAssigner.Item(r.id, r.lat, r.lon, r);
            it.cap = Existence.OSM_SNAPSHOT_YEAR;
            it.cls = BuildingClass.of(r.subType);
            it.floor = StructureDateEstimator.getPopulationFloor(r.lat, r.lon);
            items.add(it);
            byKey.put(it.key, r);
        }
        int assigned = CohortAssigner.assign(items, hist);
        List<Integer> cohErr = new ArrayList<>();
        StringBuilder cohOut = new StringBuilder("id\tlat\tlon\ttrue\tpred\n");
        for (CohortAssigner.Item it : items) {
            Row r = byKey.get(it.key);
            int pred = it.start == HistoricalDateParser.UNKNOWN_YEAR ? Existence.OSM_SNAPSHOT_YEAR : it.start;
            cohErr.add(Math.abs(pred - r.year));
            cohOut.append(it.key).append('\t').append(r.lat).append('\t').append(r.lon)
                  .append('\t').append(r.year).append('\t').append(pred).append('\n');
        }
        Files.writeString(Path.of("/tmp/case3_cohort.tsv"), cohOut.toString());

        report("BASELINE (per building)", baseErr);
        report("COHORT (M2/M3/M4)     ", cohErr);
        System.out.println("cohort assigned " + assigned + " of " + items.size());
        System.out.println(CohortAssigner.statsLine());
        System.out.println("dumps: /tmp/case3_baseline.tsv  /tmp/case3_cohort.tsv");
    }

    /**
     * M5 + M6 in one pass over the realistic 75/25 split.
     *
     * calibration: the share of held-out buildings whose true year is within 5/10/20 years of
     *              the year the model shows. That share IS the confidence the UI should print;
     *              anything else is a number someone liked the look of.
     * snapshot   : for 1900 / 1950 / 2000, treat "does this building exist in year Y?" as a
     *              binary decision and report precision / recall / F1, against the old
     *              behaviour (everything appears in the flat 2000) as the floor.
     */
    private static void split(String path, boolean snapshots) throws Exception {
        List<Row> rows = load(path);
        java.util.List<Row> evidence = new ArrayList<>(), unknown = new ArrayList<>();
        for (Row r : rows) {
            long h = r.id * 0x9E3779B97F4A7C15L;
            if (((h >>> 33) & 0x3) == 0) evidence.add(r); else unknown.add(r);
        }
        EraHistogram hist = new EraHistogram(evidence.size() + 8);
        List<StructureDateEstimator.AnchorPoint> anchors = new ArrayList<>();
        for (Row r : evidence) {
            hist.add(r.year, r.lat, r.lon, BuildingClass.of(r.subType));
            anchors.add(new StructureDateEstimator.AnchorPoint(r.lat, r.lon, r.year,
                    OsmStructureIndex.StructureType.BUILDING, null));
        }

        // cohort predictions (shipped default)
        List<CohortAssigner.Item> items = new ArrayList<>();
        Map<Long, Row> byKey = new java.util.HashMap<>();
        for (Row r : unknown) {
            CohortAssigner.Item it = new CohortAssigner.Item(r.id, r.lat, r.lon, r);
            it.cap = Existence.OSM_SNAPSHOT_YEAR;
            it.cls = BuildingClass.of(r.subType);
            it.floor = StructureDateEstimator.getPopulationFloor(r.lat, r.lon);
            items.add(it); byKey.put(it.key, r);
        }
        CohortAssigner.assign(items, hist);

        // old rule predictions
        Map<Long, Integer> old = new java.util.HashMap<>();
        for (Row r : unknown) {
            Existence ex = ExistenceResolver.forUndated(r.lat, r.lon, r.id,
                    OsmStructureIndex.StructureType.BUILDING, null,
                    Existence.OSM_SNAPSHOT_YEAR, hist, anchors);
            old.put(r.id, ex.startYear);
        }

        if (!snapshots) {
            System.out.println("M5 CALIBRATION — share of buildings whose true year is within N years");
            int[][] tol = {{5}, {10}, {20}, {40}};
            System.out.printf("%-18s %-8s %-8s%n", "window", "cohort", "old rule");
            for (int[] t : tol) {
                int c = 0, o = 0, n = 0;
                for (CohortAssigner.Item it : items) {
                    Row r = byKey.get(it.key);
                    if (it.start == HistoricalDateParser.UNKNOWN_YEAR) continue;
                    n++;
                    if (Math.abs(it.start - r.year) <= t[0]) c++;
                    if (Math.abs(old.get(r.id) - r.year) <= t[0]) o++;
                }
                System.out.printf("±%-17d %-8.2f %-8.2f%n", t[0], (double) c / n, (double) o / n);
            }
            System.out.println();
            System.out.println("Set Existence.CONF_BOUNDED to the ±10 figure above — that is the");
            System.out.println("confidence the player is actually being given.");
            return;
        }

        System.out.println("M6 SNAPSHOT — 'does this building exist in year Y?'");
        System.out.printf("%-8s %-10s %-10s %-10s %-10s%n",
                "year", "F1 cohort", "F1 old", "F1 flat-2000", "P/R cohort");
        for (int y : new int[]{1900, 1950, 2000}) {
            int tp = 0, fp = 0, fn = 0, tpO = 0, fpO = 0, fnO = 0, tpF = 0, fpF = 0, fnF = 0;
            for (CohortAssigner.Item it : items) {
                Row r = byKey.get(it.key);
                boolean truth = r.year <= y;
                boolean pred = it.start != HistoricalDateParser.UNKNOWN_YEAR && it.start <= y;
                if (pred && truth) tp++; else if (pred) fp++; else if (truth) fn++;
                boolean predO = old.get(r.id) <= y;
                if (predO && truth) tpO++; else if (predO) fpO++; else if (truth) fnO++;
                boolean predF = Existence.OSM_SNAPSHOT_YEAR <= y;   // old flat guess
                if (predF && truth) tpF++; else if (predF) fpF++; else if (truth) fnF++;
            }
            System.out.printf("%-8d %-10.3f %-10.3f %-10.3f P=%.2f R=%.2f%n", y,
                    f1(tp, fp, fn), f1(tpO, fpO, fnO), f1(tpF, fpF, fnF),
                    tp + fp == 0 ? 0 : (double) tp / (tp + fp),
                    tp + fn == 0 ? 0 : (double) tp / (tp + fn));
        }
    }

    private static double f1(int tp, int fp, int fn) {
        if (tp == 0) return 0;
        double p = (double) tp / (tp + fp), r = (double) tp / (tp + fn);
        return 2 * p * r / (p + r);
    }

    private static List<Row> load(String path) throws Exception {
        List<Row> rows = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(path))) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] f = line.split("\t");
            if (f.length < 4) continue;
            Row r = new Row();
            r.id   = Long.parseLong(f[0].trim());
            r.lat  = Double.parseDouble(f[1].trim());
            r.lon  = Double.parseDouble(f[2].trim());
            r.year = Integer.parseInt(f[3].trim());
            r.raw  = f.length > 4 ? f[4].trim() : null;
            r.subType = f.length > 5 ? f[5].trim() : null;
            rows.add(r);
        }
        return rows;
    }

    /**
     * Fits the two constants of the neighbour rule (how many neighbours, how far) on the
     * holdout instead of picking them by taste. Prints median error for every combination.
     */
    private static void sweep(String path) throws Exception {
        List<Row> rows = load(path);
        System.out.println("sweep on " + rows.size() + " known buildings");
        System.out.printf("%-6s %-8s %-8s %-9s %-9s%n", "K", "radius", "median", "within10", "p90");
        int bestK = 0; double bestR = 0, bestScore = -1;
        for (int k : new int[]{1, 2, 3, 5, 8}) {
            for (double r : new double[]{50, 100, 150, 200, 300, 500, 800}) {
                List<Integer> errs = new ArrayList<>();
                for (int i = 0; i < rows.size(); i++) {
                    Row t = rows.get(i);
                    EraHistogram hist = new EraHistogram(rows.size());
                    for (int j = 0; j < rows.size(); j++) if (j != i)
                        hist.add(rows.get(j).year, rows.get(j).lat, rows.get(j).lon);
                    int y = hist.neighbourMedian(t.lat, t.lon, k, r);
                    if (y == HistoricalDateParser.UNKNOWN_YEAR) y = hist.sample(t.lat, t.lon, t.id);
                    if (y == HistoricalDateParser.UNKNOWN_YEAR) y = 1900;
                    int floor = StructureDateEstimator.getPopulationFloor(t.lat, t.lon);
                    if (y < floor) y = floor;
                    if (y > Existence.OSM_SNAPSHOT_YEAR) y = Existence.OSM_SNAPSHOT_YEAR;
                    errs.add(Math.abs(y - t.year));
                }
                int[] a = errs.stream().mapToInt(Integer::intValue).toArray();
                Arrays.sort(a);
                double med = pct(a, 0.50);
                System.out.printf("%-6d %-8.0f %-8.0f %-9.0f%% %-9.0f%n",
                        k, r, med, 100.0 * count(a, 10) / a.length, pct(a, 0.90));
                // median saturates at 10 y for every K, so fit on the tail instead:
                // score = share within 10 years (higher is better), tie-break on p90.
                double score = 100.0 * count(a, 10) / a.length - pct(a, 0.90) / 1000.0;
                if (score > bestScore) { bestScore = score; bestK = k; bestR = r; }
            }
        }
        System.out.printf("%nbest (max within-10y, tie-break p90): K=%d radius=%.0fm"
                + " -> set EraHistogram.NEIGHBOUR_K / NEIGHBOUR_RADIUS_M%n", bestK, bestR);
    }

    private static void report(String name, List<Integer> errs) {
        int[] a = errs.stream().mapToInt(Integer::intValue).toArray();
        Arrays.sort(a);
        double sum = 0;
        for (int v : a) sum += v;
        System.out.printf("%-26s n=%d  median=%.0fy  mean=%.1fy  p75=%.0fy  p90=%.0fy  "
                        + "within5=%.0f%%  within10=%.0f%%  within20=%.0f%%%n",
                name, a.length, pct(a, 0.50), sum / a.length, pct(a, 0.75), pct(a, 0.90),
                100.0 * count(a, 5) / a.length, 100.0 * count(a, 10) / a.length,
                100.0 * count(a, 20) / a.length);
    }

    private static double pct(int[] sorted, double q) {
        return sorted[Math.min(sorted.length - 1, (int) Math.round(q * (sorted.length - 1)))];
    }

    private static int count(int[] sorted, int limit) {
        int n = 0;
        for (int v : sorted) if (v <= limit) n++;
        return n;
    }

    /** Case 2 must keep "1890s" a range instead of pretending it is 1890. */
    private static void rangeCheck() {
        String[] in = {"1893", "1890s", "C18", "18th century", "late 19th century",
                       "early 18th century", "mid 19th century", "~1890", "circa 1450",
                       "1893-04-15", "1700s", "2010s"};
        for (String s : in) {
            int[] r = HistoricalDateParser.parseRange(s);
            System.out.printf("%-20s -> %s%n", s,
                    r == null ? "null" : "[" + r[0] + ", " + r[1] + "]");
        }
    }
}
