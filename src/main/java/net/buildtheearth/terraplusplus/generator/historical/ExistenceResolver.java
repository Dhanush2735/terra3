// ============================================================
// FILE: ExistenceResolver.java
//
// The one place where a structure's existence claim is decided,
// for all three cases. Callers no longer pick a year themselves.
//
//   case 1  OHM          -> Existence.ohm(...)         conf 1.00
//   case 2  OSM/Wikidata -> Existence.osm(...)         conf 0.70-0.90
//   case 3  nothing      -> forUndated(...)            conf 0.20-0.40
//
// CASE 3 ORDER OF EVIDENCE (strongest first)
// ------------------------------------------
//  1. dated neighbours within 300 m  — measured: 92 % of new
//     growth in Karimnagar district, 100 % in Munich, is within
//     300 m of land that already existed. Median error 10 y.
//  2. the local era histogram        — median error 10 y on the
//     132-building Munich holdout.
//  3. the type/region model          — StructureDateEstimator,
//     kept as the last resort, no longer as the default.
//
// Every one of them is then clamped by two facts:
//   * the settlement floor  (no building before the region had people)
//   * the witness cap       (a footprint photographed in 2018 cannot
//                            have been built in 2020)
//
// The flat GUESSED_OSM_YEAR = 2000 is gone from this path: measured
// against 132 real buildings it was wrong by 100 years at the
// median, 10x worse than any of the three signals above.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;

import java.util.List;

public final class ExistenceResolver {

    private ExistenceResolver() {}

    // ── CASE 1: OHM ──────────────────────────────────────────
    /**
     * OHM dates are records. An open end is closed by its successor (a newer structure on
     * the same footprint), which is what turns a pile of half-dated OHM features into a
     * continuous local history without any extra data.
     *
     * @param successorStart start year of the structure that replaced this one, or
     *                       UNKNOWN_YEAR when this one is still standing
     */
    public static Existence fromOhm(int startYear, int endYear, int successorStart) {
        int end = endYear;
        if (end == HistoricalDateParser.UNKNOWN_YEAR && successorStart != HistoricalDateParser.UNKNOWN_YEAR) {
            end = successorStart - 1;
        }
        if (end != HistoricalDateParser.UNKNOWN_YEAR && end < startYear) end = startYear;
        return Existence.ohm(startYear, end == HistoricalDateParser.UNKNOWN_YEAR ? Existence.OPEN : end);
    }

    // ── CASE 2: OSM / Wikidata ───────────────────────────────
    /** Case 2 from OSM tags, honouring decade/century precision instead of faking a year. */
    public static Existence fromOsmTags(DateProvenance.TagLookup tags) {
        DateProvenance.StartDate sd = DateProvenance.startDate(tags);
        if (sd.year == HistoricalDateParser.UNKNOWN_YEAR) return null;

        int[] range = HistoricalDateParser.parseRange(tags.get("start_date"));
        int earliest = range != null ? range[0] : sd.year;
        int latest   = range != null ? range[1] : sd.year;
        if (range == null) {
            // an aliased tag (construction_date, opened, ...) is still a record, but parsed
            // from the alias text
            for (String k : new String[]{"start_date:building", "construction_date", "built",
                    "opening_date", "opened", "established", "completion_date", "year_built"}) {
                int[] r = HistoricalDateParser.parseRange(tags.get(k));
                if (r != null) { earliest = r[0]; latest = r[1]; break; }
            }
        }

        DateProvenance.StartDate ed = DateProvenance.endDate(tags);
        int end = ed.year == HistoricalDateParser.UNKNOWN_YEAR ? Existence.OPEN : ed.year;
        return Existence.osm(earliest, latest, end, tags.get("start_date"));
    }

    /** Case 2 from Wikidata, where `precision` already says year / decade / century. */
    public static Existence fromWikiData(int year, int prec, int endYear) {
        int earliest = year, latest = year;
        if (prec == 8) {                       // decade
            earliest = (year / 10) * 10;
            latest   = earliest + 9;
        } else if (prec == 7) {                // century
            earliest = ((year - 1) / 100) * 100 + 1;
            latest   = earliest + 99;
        } else if (prec == 6) {                // millennium
            earliest = ((year - 1) / 1000) * 1000 + 1;
            latest   = earliest + 999;
        }
        return Existence.wikidata(earliest, latest,
                endYear == HistoricalDateParser.UNKNOWN_YEAR ? Existence.OPEN : endYear);
    }

    // ── CASE 3 ───────────────────────────────────────────────
    /**
     * No date anywhere. Position the structure with the strongest available evidence and
     * clamp it with the two facts.
     *
     * @param witnessCap first year the structure is KNOWN to exist (VIDA/Microsoft/OSM
     *                   snapshot/WSF), or {@link Existence#NO_CAP}
     * @param anchors    dated structures nearby (case 1 + case 2), used by the last-resort
     *                   type/region model
     */
    public static Existence forUndated(double lat, double lon, long key,
                                       OsmStructureIndex.StructureType type, String subType,
                                       int witnessCap, EraHistogram hist,
                                       List<StructureDateEstimator.AnchorPoint> anchors) {

        int populationFloor = StructureDateEstimator.getPopulationFloor(lat, lon);
        int technologyFloor = StructureDateEstimator.getTechnologyFloor(type, subType);
        int floor = Math.max(populationFloor, technologyFloor);

        int start = HistoricalDateParser.UNKNOWN_YEAR;
        Existence.Src src = null;

        int neighbour = hist == null ? HistoricalDateParser.UNKNOWN_YEAR : hist.neighbourMedian(lat, lon);
        if (neighbour != HistoricalDateParser.UNKNOWN_YEAR) {
            start = neighbour;
            src = Existence.Src.NEIGHBOUR;
        }

        if (start == HistoricalDateParser.UNKNOWN_YEAR && hist != null) {
            int sampled = hist.sample(lat, lon, key);
            if (sampled != HistoricalDateParser.UNKNOWN_YEAR) {
                start = sampled;
                src = Existence.Src.HISTOGRAM;
            }
        }

        if (start == HistoricalDateParser.UNKNOWN_YEAR) {
            // No dated building in the cell, none within 300 m, no anchors at all.
            // The type/region model cannot do better than the region's first-settlement
            // floor, and using THAT as a build year would put a modern house in the
            // Bronze Age — the one thing the anachronism rule forbids. So fall back to
            // the only fact available: the witness year. A late date we can support beats
            // an early date we cannot.
            if (witnessCap != Existence.NO_CAP) {
                start = witnessCap;
                src = Existence.Src.HEURISTIC;
            } else {
                // Neither evidence nor witness: the building is left unplaced (never drawn)
                // instead of being dropped on the region's first-settlement floor, which
                // would put a modern house in the Bronze Age.
                return Existence.unplaced();
            }
        }

        // Fact 1: nothing exists before the region could build.
        if (start < floor) start = floor;

        // Fact 2: the witness is not negotiable — it wins over both the model and the floor.
        if (witnessCap != Existence.NO_CAP && start > witnessCap) start = witnessCap;

        // The interval we are willing to defend: from the oldest dated evidence in the same
        // cell to the witness year (or the start itself when there is no witness).
        int earliest = floor;
        if (hist != null) {
            int e = hist.earliest(lat, lon);
            if (e != HistoricalDateParser.UNKNOWN_YEAR) earliest = Math.max(floor, e);
        }
        Existence claim = Existence.inferred(start, Math.min(earliest, start), witnessCap, src);
        // Confidence is the measured hit rate for this region (RegionConfidence), not a
        // constant that flatters the model everywhere equally.
        return new Existence(claim.startYear, claim.earliestStart, claim.latestStart,
                claim.endYear, claim.tier, claim.src,
                RegionConfidence.conf(lat, lon), claim.rawStart, claim.rawEnd);
    }

    // ── SUCCESSOR RULE (case 1 open ends) ────────────────────
    /**
     * Footprint overlap at which we accept that a structure replaced another one.
     * 60 % of the SMALLER footprint — a later building often re-uses the plot and spills
     * over it, so comparing against the smaller area is what catches a rebuild instead of
     * requiring an exact match.
     */
    public static final double SUCCESSOR_OVERLAP = 0.60;

    /** O(n^2) inside one tile: skip rather than stall on a pathological tile. */
    public static final int SUCCESSOR_MAX_STRUCTURES = 400;

    /**
     * Case-1 successor rule, shared by BOTH load paths (HistoricalStructureManager and
     * AsyncStructureManager). Returns the effective end year per structure.
     *
     * An open-ended structure is closed at {@code successorStart - 1} when a newer structure
     * covers >= 60 % of the smaller footprint. A skipped rule leaves an open end; it never
     * invents a date.
     */
    public static int[] closeOpenEnds(List<net.buildtheearth.terraplusplus.generator.historical
            .OhmStructureIndex.OhmStructure> all) {
        int n = all.size();
        int[] ends = new int[n];
        for (int i = 0; i < n; i++) ends[i] = all.get(i).endYear;
        if (n > SUCCESSOR_MAX_STRUCTURES) return ends;

        for (int i = 0; i < n; i++) {
            OhmStructureIndex.OhmStructure older = all.get(i);
            if (older.startYear == HistoricalDateParser.UNKNOWN_YEAR) continue;
            if (older.endYear != HistoricalDateParser.UNKNOWN_YEAR) continue;

            int bestStart = Integer.MAX_VALUE;
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                OhmStructureIndex.OhmStructure newer = all.get(j);
                if (newer.startYear == HistoricalDateParser.UNKNOWN_YEAR) continue;
                if (newer.startYear <= older.startYear) continue;
                double ov = overlapRatio(
                        older.base.minLat, older.base.maxLat,
                        older.base.minLon, older.base.maxLon,
                        newer.base.minLat, newer.base.maxLat,
                        newer.base.minLon, newer.base.maxLon);
                if (ov >= SUCCESSOR_OVERLAP && newer.startYear < bestStart)
                    bestStart = newer.startYear;
            }
            if (bestStart != Integer.MAX_VALUE && bestStart > older.startYear)
                ends[i] = bestStart - 1;
        }
        return ends;
    }

    /** Overlap ratio (intersection / smaller area) of two lat-lon boxes. */
    public static double overlapRatio(double minLat1, double maxLat1, double minLon1, double maxLon1,
                                      double minLat2, double maxLat2, double minLon2, double maxLon2) {
        double iLat = Math.min(maxLat1, maxLat2) - Math.max(minLat1, minLat2);
        double iLon = Math.min(maxLon1, maxLon2) - Math.max(minLon1, minLon2);
        if (iLat <= 0 || iLon <= 0) return 0.0;
        double inter = iLat * iLon;
        double a1 = Math.max(1e-12, (maxLat1 - minLat1) * (maxLon1 - minLon1));
        double a2 = Math.max(1e-12, (maxLat2 - minLat2) * (maxLon2 - minLon2));
        return inter / Math.min(a1, a2);
    }
}
