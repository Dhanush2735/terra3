// ============================================================
// FILE: HistoricalStructureManager.java
// REWRITTEN: Full OHM → OSM → WikiData → Gravity → Population
// hierarchy as specified.
//
// Step 1 — OHM (primary):
//   All OHM structures parsed with their known dates.
//   OHM visible structures become anchors for gravity model.
//   OHM osmIds tracked to skip exact duplicates from OSM.
//   OHM anchors only used if OHM returned data for this chunk.
//
// Step 2 — OSM (secondary):
//   Explicit dates → used directly.
//   No date → WikiData lookup by name → Gravity → Population.
//   OHM anchor dates NOT used if OHM had no data here.
//
// Step 3 — Overture (supplemental):
//   No dates ever → WikiData (if named) → Gravity →
//   Population.
//   Skipped if footprint overlaps OHM or OSM footprint.
//
// Population floor is always the hard minimum.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;
import net.buildtheearth.terraplusplus.generator.osm.MicrosoftIndex;
import net.buildtheearth.terraplusplus.generator.osm.SourceCooperativeIndex;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class HistoricalStructureManager {

    private static final Logger LOGGER =
        LogManager.getLogger("Terra++Historical");

    // Forest clearing starts this many years before
    // a structure's start date
    public static final int FOREST_CLEAR_LEAD_YEARS
        = 50;

    // Timeout split: OHM gets half, OSM gets half,
    // Overture shares OSM's half
    // (caller passes full timeout)

    private final OhmStructureIndex  ohmIndex;
    private final OsmStructureIndex  osmIndex;
    private final SourceCooperativeIndex vidaIndex;
    private final MicrosoftIndex      overtureIndex;
    private final TerraWorldConfig   config;
    private final WikiDataLookup     wikiData;

    public HistoricalStructureManager(
            OhmStructureIndex ohmIndex,
            OsmStructureIndex osmIndex,
            TerraWorldConfig config) {
        // Overture index obtained from singleton
        // pattern to avoid circular dependency
        this.ohmIndex      = ohmIndex;
        this.osmIndex      = osmIndex;
        this.vidaIndex     = SourceCooperativeIndex.getInstance();
        this.overtureIndex = MicrosoftIndex.getInstance();
        this.config        = config;
        this.wikiData      = WikiDataLookup
            .getInstance();
        LOGGER.info(
            "HistoricalStructureManager init "
            + "(ohm→osm→vida→microsoft, "
            + "dates: wiki→gravity→population)");
    }

    // ── RESULT ────────────────────────────────────────────────

    public static class MergedStructures {
        public final List<OsmStructureIndex
            .OsmStructure> visible;
        public final List<OhmStructureIndex
            .OhmStructure> upcoming;
        public final int currentYear;

        public MergedStructures(
                List<OsmStructureIndex
                    .OsmStructure> visible,
                List<OhmStructureIndex
                    .OhmStructure> upcoming,
                int currentYear) {
            this.visible     = visible;
            this.upcoming    = upcoming;
            this.currentYear = currentYear;
        }
    }

    /** Four-by-four local building coverage gate for expensive ML sources. */
    private static boolean hasBuildingGap(
            List<OsmStructureIndex.OsmStructure> structures,
            double minLat, double maxLat, double minLon, double maxLon) {
        final int grid = 4;
        final double margin = 0.00045;
        boolean[][] covered = new boolean[grid][grid];
        int count = 0;
        double dLat = Math.max(1e-9, (maxLat - minLat) / grid);
        double dLon = Math.max(1e-9, (maxLon - minLon) / grid);
        for (OsmStructureIndex.OsmStructure st : structures) {
            if (st.type != OsmStructureIndex.StructureType.BUILDING
                    && st.type != OsmStructureIndex.StructureType.BUILDING_PART) continue;
            int x0 = Math.max(0, Math.min(grid - 1, (int) Math.floor((st.minLat - margin - minLat) / dLat)));
            int x1 = Math.max(0, Math.min(grid - 1, (int) Math.floor((st.maxLat + margin - minLat) / dLat)));
            int z0 = Math.max(0, Math.min(grid - 1, (int) Math.floor((st.minLon - margin - minLon) / dLon)));
            int z1 = Math.max(0, Math.min(grid - 1, (int) Math.floor((st.maxLon + margin - minLon) / dLon)));
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++)
                if (!covered[x][z]) { covered[x][z] = true; count++; }
        }
        return count < 14;
    }

    // ── MAIN METHOD ───────────────────────────────────────────

    public MergedStructures getStructuresForChunk(
            double minLat, double maxLat,
            double minLon, double maxLon,
            long timeoutMs) {

        int currentYear =
            TerraTimeManager.getCurrentYear();
        double centreLat = (minLat + maxLat) / 2.0;
        double centreLon = (minLon + maxLon) / 2.0;

        List<OsmStructureIndex.OsmStructure> visible =
            new ArrayList<>();
        List<OhmStructureIndex.OhmStructure> upcoming =
            new ArrayList<>();

        // Tracks osmIds from OHM to skip duplicates
        Set<Long> ohmOsmIds = new HashSet<>();

        // Anchor points for gravity model —
        // only populated if OHM has data here
        List<StructureDateEstimator.AnchorPoint>
            anchors = new ArrayList<>();

        boolean ohmHasDataHere = false;

        // ── STEP 1: OHM ───────────────────────────
        if (ohmIndex.isEnabled()) {
            List<OhmStructureIndex.OhmStructure>
                ohmAll = ohmIndex
                .getStructuresForChunkBlocking(
                    minLat, maxLat,
                    minLon, maxLon,
                    config,
                    timeoutMs / 2);

            // OHM timed out — signal retry
            if (ohmAll == null) return null;

            if (!ohmAll.isEmpty()) {
                ohmHasDataHere = true;

                // ── SUCCESSOR RULE ────────────────────
                // An OHM structure with a start and no end is
                // closed by the newer structure that replaced it
                // on the same footprint (>= 60 % of the smaller
                // area). Without this, a demolished medieval
                // building stays drawn next to its replacement
                // for ever.
                int[] closedEnds = closeOpenEnds(ohmAll);

                for (int ohmIdx = 0; ohmIdx < ohmAll.size(); ohmIdx++) {

                    OhmStructureIndex.OhmStructure s =
                        ohmAll.get(ohmIdx);

                    // Track osmId for dedup
                    if (s.base.osmId != 0)
                        ohmOsmIds.add(s.base.osmId);

                    if (ohmVisible(s, closedEnds[ohmIdx], currentYear)
                            && WorldLineRegistry.structureAllowed(
                                s.base.osmId,
                                (s.base.minLat + s.base.maxLat) / 2.0,
                                (s.base.minLon + s.base.maxLon) / 2.0)) {
                        visible.add(s.base);

                        // OHM visible structures
                        // become gravity anchors
                        // (only if OHM has data)
                        if (s.startYear !=
                                HistoricalDateParser
                                    .UNKNOWN_YEAR)
                            anchors.add(
                                StructureDateEstimator
                                .AnchorPoint
                                .fromOhm(s));

                    } else {
                        int yearsUntil =
                            s.yearsUntilAppear(
                                currentYear);
                        if (yearsUntil > 0
                                && yearsUntil <=
                                FOREST_CLEAR_LEAD_YEARS)
                            upcoming.add(s);
                    }
                }

                LOGGER.debug(
                    "OHM [{},{}] visible={} "
                    + "upcoming={} anchors={}",
                    String.format(
                        "%.4f", centreLat),
                    String.format(
                        "%.4f", centreLon),
                    visible.size(),
                    upcoming.size(),
                    anchors.size());
            }
        }

        // Case-3 evidence for the whole chunk. Built once from the COMPLETE structure
        // list, never while iterating, so the year a building gets cannot depend on
        // iteration order (same building -> same year on every reload).
        EraHistogram eraHist = null;

        // ── STEP 2: OSM ───────────────────────────
        if (osmIndex.isEnabled()) {
            List<OsmStructureIndex.OsmStructure>
                osmAll = osmIndex
                .getStructuresForChunkBlocking(
                    minLat, maxLat,
                    minLon, maxLon,
                    config,
                    timeoutMs / 2);

            // OSM timed out — signal retry
            if (osmAll == null) return null;

            eraHist = new EraHistogram(anchors.size() + osmAll.size());
            for (StructureDateEstimator.AnchorPoint a : anchors)
                eraHist.add(a.year, a.lat, a.lon);
            for (OsmStructureIndex.OsmStructure d : osmAll)
                if (d.startYear != HistoricalDateParser.UNKNOWN_YEAR)
                    eraHist.add(d.startYear,
                        (d.minLat + d.maxLat) / 2.0,
                        (d.minLon + d.maxLon) / 2.0);

            for (OsmStructureIndex.OsmStructure s
                    : osmAll) {

                // Skip exact OHM duplicates
                if (s.osmId != 0
                        && ohmOsmIds.contains(
                            s.osmId))
                    continue;

                int effectiveStart;
                int effectiveEnd = s.endYear;

                if (s.startYear !=
                        HistoricalDateParser
                            .UNKNOWN_YEAR) {
                    // ── EXPLICIT DATE ──────────────
                    effectiveStart = s.startYear;

                    // Dated OSM structures also
                    // become anchors (regardless of
                    // whether OHM had data — dated
                    // OSM is reliable)
                    anchors.add(
                        StructureDateEstimator
                        .AnchorPoint.fromOsm(s));

                } else {
                    // ── NO EXPLICIT DATE ───────────
                    // Step A: WikiData by name
                    int wikiYear =
                        HistoricalDateParser
                            .UNKNOWN_YEAR;
                    if (s.name != null
                            && !s.name.isBlank()) {
                        WikiDataLookup.WikiResult wr =
                            wikiData.lookup(
                                s.name,
                                (s.minLat + s.maxLat)
                                    / 2.0,
                                (s.minLon + s.maxLon)
                                    / 2.0);
                        if (wr.found())
                            wikiYear = wr.year;
                    }

                    if (wikiYear !=
                            HistoricalDateParser
                                .UNKNOWN_YEAR) {
                        // WikiData found a date
                        effectiveStart = wikiYear;
                    } else {
                        // ── CASE 3: no date anywhere ──
                        // OSM itself is a witness: this footprint is
                        // known to exist by the data snapshot, which
                        // caps the model. Evidence order inside the
                        // resolver: dated neighbours (300 m) ->
                        // local era histogram -> type/region model.
                        double cLat = (s.minLat + s.maxLat) / 2.0;
                        double cLon = (s.minLon + s.maxLon) / 2.0;
                        Existence ex = ExistenceResolver.forUndated(
                                cLat, cLon,
                                s.osmId != 0 ? s.osmId : osmKey(cLat, cLon),
                                s.type, s.subType,
                                Existence.OSM_SNAPSHOT_YEAR,
                                eraHist,
                                ohmHasDataHere
                                    ? anchors
                                    : anchorsOsmOnly(anchors));
                        effectiveStart = ex.startYear;
                        DateProvenance.countTier(ex.tier);
                        DateProvenance.countCase3Src(ex.src);
                    }
                }

                // Check visibility with resolved date
                if (HistoricalDateParser.isVisibleAt(
                        effectiveStart,
                        effectiveEnd,
                        currentYear,
                        false)
                        && WorldLineRegistry.structureAllowed(
                            s.osmId,
                            (s.minLat + s.maxLat) / 2.0,
                            (s.minLon + s.maxLon) / 2.0))
                    visible.add(s);
            }

            LOGGER.debug(
                "OSM [{},{}] totalVisible={}",
                String.format("%.4f", centreLat),
                String.format("%.4f", centreLon),
                visible.size());
        }

        // Lower ML tiers carry no historical dates. Apply an inexpensive,
        // conservative year/coverage gate before triggering their potentially
        // large source downloads. This is only a "definitely too early" skip.
        boolean lowerTierYearEligible = currentYear >=
                StructureDateEstimator.getPopulationFloor(centreLat, centreLon);
        boolean lowerTierGap = hasBuildingGap(visible, minLat, maxLat, minLon, maxLon);

        // ── STEP 3: VIDA (Google/MS/OSM open buildings) ──
        // Sits below OSM, above Microsoft. Gap-fill only.
        // Carries no dates, so it uses the same
        // WikiData -> Gravity -> Population chain, minus
        // WikiData (VIDA footprints are unnamed).
        List<SourceCooperativeIndex.VidaBuilding>
            vidaAccepted = new ArrayList<>();
        if (config.vidaBuildings && lowerTierYearEligible && lowerTierGap) {

            List<SourceCooperativeIndex.VidaBuilding>
                vidaAll = vidaIndex
                .getBuildingsForChunkBlocking(
                    minLat, maxLat,
                    minLon, maxLon,
                    timeoutMs / 4,
                    null);

            // null => shard still downloading; retry chunk
            if (vidaAll == null) return null;

            for (SourceCooperativeIndex.VidaBuilding b
                    : vidaAll) {

                // Skip if it collides with an OHM or
                // OSM footprint already accepted.
                if (SourceCooperativeIndex
                        .overlapsExisting(b, visible))
                    continue;

                // Reject ML footprints sitting on a road. There is no
                // building there to collide with, so nothing above
                // catches them and they render in the carriageway.
                if (net.buildtheearth.terraplusplus.generator.osm
                        .FootprintAlignment.sitsOnRoad(
                            net.buildtheearth.terraplusplus.generator.osm
                                .FootprintAlignment.Print.of(b), visible))
                    continue;

                // VIDA footprints are photographed: they exist by
                // the imagery year, which caps the estimate.
                Existence vidaEx = ExistenceResolver.forUndated(
                        b.centerLat, b.centerLon,
                        osmKey(b.centerLat, b.centerLon),
                        OsmStructureIndex.StructureType.BUILDING,
                        null,
                        Existence.VIDA_SNAPSHOT_YEAR,
                        eraHistOrAnchors(eraHist, anchors),
                        ohmHasDataHere ? anchors : anchorsOsmOnly(anchors));
                DateProvenance.countTier(vidaEx.tier);
                DateProvenance.countCase3Src(vidaEx.src);
                int effectiveStart = vidaEx.startYear;

                if (HistoricalDateParser.isVisibleAt(
                        effectiveStart,
                        HistoricalDateParser
                            .UNKNOWN_YEAR,
                        currentYear,
                        false)
                        && WorldLineRegistry.structureAllowed(
                            0L, b.centerLat, b.centerLon)) {
                    vidaAccepted.add(b);
                    visible.add(b.toOsmStructure());
                }
            }

            LOGGER.debug(
                "VIDA [{},{}] accepted={}",
                String.format("%.4f", centreLat),
                String.format("%.4f", centreLon),
                vidaAccepted.size());
        }

        if (config.vidaBuildings && (!lowerTierYearEligible || !lowerTierGap)) {
            LOGGER.debug("VIDA skipped [{},{}]: yearEligible={} gap={}",
                    String.format("%.4f", centreLat), String.format("%.4f", centreLon),
                    lowerTierYearEligible, lowerTierGap);
        }

        // ── STEP 4: OVERTURE (MICROSOFT) ──────────
        boolean microsoftGap = hasBuildingGap(visible, minLat, maxLat, minLon, maxLon);
        if (config.overtureBuildings
                && overtureIndex.isEnabled()
                && lowerTierYearEligible && microsoftGap) {

            List<MicrosoftIndex.MicrosoftBuilding>
                ovAll = overtureIndex
                .getBuildingsForChunkBlocking(
                    minLat, maxLat,
                    minLon, maxLon,
                    config,
                    timeoutMs / 4);

            if (ovAll != null && !ovAll.isEmpty()) {

                // Build a quick footprint set from
                // already-visible OSM+OHM structures
                // for overlap detection
                List<OsmStructureIndex.OsmStructure>
                    existingFootprints =
                    new ArrayList<>(visible);

                for (MicrosoftIndex.MicrosoftBuilding b
                        : ovAll) {

                    // Skip if overlaps existing
                    // OHM or OSM footprint
                    if (overlapsExisting(
                            b, existingFootprints))
                        continue;

                    // Microsoft is the lowest tier:
                    // also yield to accepted VIDA.
                    if (SourceCooperativeIndex
                            .overlapsVida(
                                b, vidaAccepted))
                        continue;

                    // Reject footprints on the carriageway; see the
                    // matching guard in the VIDA tier above.
                    if (net.buildtheearth.terraplusplus.generator.osm
                            .FootprintAlignment.sitsOnRoad(
                                net.buildtheearth.terraplusplus.generator.osm
                                    .FootprintAlignment.Print.of(b),
                                existingFootprints))
                        continue;

                    // All Overture buildings have
                    // no dates — go straight to
                    // WikiData → Gravity → Population

                    int effectiveStart;

                    // Step A: WikiData by name
                    // (most MS buildings have no name
                    //  so this usually skips quickly)
                    int wikiYear =
                        HistoricalDateParser
                            .UNKNOWN_YEAR;
                    if (b.name != null
                            && !b.name.isBlank()) {
                        WikiDataLookup.WikiResult wr =
                            wikiData.lookup(
                                b.name,
                                b.centerLat,
                                b.centerLon);
                        if (wr.found())
                            wikiYear = wr.year;
                    }

                    if (wikiYear !=
                            HistoricalDateParser
                                .UNKNOWN_YEAR) {
                        effectiveStart = wikiYear;
                    } else {
                        // ── CASE 3 ──────────────────
                        Existence msEx = ExistenceResolver.forUndated(
                                b.centerLat, b.centerLon,
                                osmKey(b.centerLat, b.centerLon),
                                OsmStructureIndex.StructureType.BUILDING,
                                b.subtype,
                                Existence.MICROSOFT_SNAPSHOT_YEAR,
                                eraHistOrAnchors(eraHist, anchors),
                                ohmHasDataHere
                                    ? anchors
                                    : anchorsOsmOnly(anchors));
                        DateProvenance.countTier(msEx.tier);
                        DateProvenance.countCase3Src(msEx.src);
                        effectiveStart = msEx.startYear;
                    }

                    // Check visibility
                    if (HistoricalDateParser
                            .isVisibleAt(
                                effectiveStart,
                                HistoricalDateParser
                                    .UNKNOWN_YEAR,
                                currentYear,
                                false)) {
                        OsmStructureIndex.OsmStructure
                            osmForm =
                            b.toOsmStructure();
                        if (WorldLineRegistry.structureAllowed(
                                osmForm.osmId,
                                (osmForm.minLat + osmForm.maxLat) / 2.0,
                                (osmForm.minLon + osmForm.maxLon) / 2.0))
                            visible.add(osmForm);
                    }
                }
            }
        }

        return new MergedStructures(
            visible, upcoming, currentYear);
    }

    // ── ANCHOR FILTER ─────────────────────────────────────────
    // Returns only OSM-derived anchors (those that came from
    // dated OSM features, not OHM).
    // Used when OHM had no data here — we must not use OHM
    // anchor dates to inform OSM date estimation.

    private static List<StructureDateEstimator
            .AnchorPoint> anchorsOsmOnly(
            List<StructureDateEstimator.AnchorPoint>
                all) {
        // OSM anchors were added AFTER OHM anchors.
        // OHM anchors are those added during step 1
        // before any OSM processing.
        // Since ohmHasDataHere=false when this is
        // called, the anchors list only contains
        // OSM-sourced entries anyway — return as-is.
        return all;
    }

    // ── EXISTENCE MODEL HELPERS ──────────────────────────────

    /** Case-1 successor rule — the implementation lives in ExistenceResolver, shared with
     *  AsyncStructureManager so the two load paths cannot drift apart again. */
    private static int[] closeOpenEnds(
            List<OhmStructureIndex.OhmStructure> all) {
        return ExistenceResolver.closeOpenEnds(all);
    }

    /** OHM visibility using the successor-closed end year. */
    private static boolean ohmVisible(
            OhmStructureIndex.OhmStructure s,
            int effectiveEndYear,
            int currentYear) {
        return HistoricalDateParser.isVisibleAt(
                s.startYear, effectiveEndYear, currentYear, false);
    }

    /** Stable key for structures with no id: quantised position (deterministic, not random). */
    private static long osmKey(double lat, double lon) {
        long a = Math.round(lat * 1_000_000.0);
        long b = Math.round(lon * 1_000_000.0);
        return (a << 21) ^ b;
    }

    /** Case-3 evidence source; never null so the resolver cannot skip the model. */
    private static EraHistogram eraHistOrAnchors(
            EraHistogram hist,
            List<StructureDateEstimator.AnchorPoint> anchors) {
        if (hist != null) return hist;
        EraHistogram fallback = new EraHistogram(anchors.size());
        for (StructureDateEstimator.AnchorPoint a : anchors)
            fallback.add(a.year, a.lat, a.lon);
        return fallback;
    }

    // ── OVERLAP DETECTION ────────────────────────────────────

    private static boolean overlapsExisting(
            MicrosoftIndex.MicrosoftBuilding b,
            List<OsmStructureIndex.OsmStructure>
                existing) {
        for (OsmStructureIndex.OsmStructure s
                : existing) {
            // Built OSM/OHM geometry of any kind, not buildings
            // only: platforms, piers, aprons, runways, pools,
            // parking areas and towers must survive Microsoft
            // footprints too (see SourceCooperativeIndex
            // .isBuiltStructure).
            if (!net.buildtheearth.terraplusplus.generator.osm
                    .SourceCooperativeIndex.isBuiltStructure(s))
                continue;
            // Quick bbox check first
            if (b.maxLat < s.minLat
                    || b.minLat > s.maxLat
                    || b.maxLon < s.minLon
                    || b.minLon > s.maxLon)
                continue;
            // Center-in-polygon check
            if (s.containsPoint(
                    b.centerLat, b.centerLon))
                return true;
            // Polygon-center-in-overture check
            double sCentreLat =
                (s.minLat + s.maxLat) / 2.0;
            double sCentreLon =
                (s.minLon + s.maxLon) / 2.0;
            if (pointInOverturePolygon(
                    sCentreLat, sCentreLon,
                    b.polygon))
                return true;
            // STRICT: OSM/OHM outrank Microsoft, so ANY shared area removes
            // the Microsoft footprint even when it is a different building.
            if (s.isArea && s.nodes != null && s.nodes.length >= 3) {
                OsmStructureIndex.OsmNode[] mn =
                        new OsmStructureIndex.OsmNode[b.polygon.length];
                for (int i = 0; i < b.polygon.length; i++)
                    mn[i] = new OsmStructureIndex.OsmNode(
                            b.polygon[i][0], b.polygon[i][1]);
                if (net.buildtheearth.terraplusplus.generator.osm
                        .FootprintAlignment.footprintsIntersect(
                            mn, b.minLat, b.maxLat, b.minLon, b.maxLon,
                            s.nodes, s.minLat, s.maxLat, s.minLon, s.maxLon))
                    return true;
            }
        }
        return false;
    }

    private static boolean pointInOverturePolygon(
            double lat, double lon,
            double[][] polygon) {
        boolean inside = false;
        for (int i = 0, j = polygon.length - 1;
                i < polygon.length; j = i++) {
            if (((polygon[i][0] > lat)
                        != (polygon[j][0] > lat))
                    && (lon < (polygon[j][1]
                        - polygon[i][1])
                        * (lat - polygon[i][0])
                        / (polygon[j][0]
                            - polygon[i][0])
                        + polygon[i][1]))
                inside = !inside;
        }
        return inside;
    }

    // ── FOREST DENSITY ────────────────────────────────────────

    public static double getForestDensity(
            double lat, double lon,
            List<OhmStructureIndex.OhmStructure>
                upcoming,
            List<OsmStructureIndex.OsmStructure>
                visible,
            int currentYear) {

        for (var s : visible) {
            if (s.containsPoint(lat, lon))
                return 0.0;
            if (s.distanceToLine(lat, lon) < 0.0001)
                return 0.0;
        }

        for (var s : upcoming) {
            if (!s.base.containsPoint(lat, lon))
                continue;
            int yearsUntil =
                s.yearsUntilAppear(currentYear);
            if (yearsUntil <= 0)  return 0.0;
            if (yearsUntil >
                    FOREST_CLEAR_LEAD_YEARS)
                continue;
            return (double) yearsUntil
                / FOREST_CLEAR_LEAD_YEARS;
        }

        return 1.0;
    }

    // ── ROAD MATERIAL BY YEAR ─────────────────────────────────

    public static String getRoadMaterialKey(
            int year) {
        if (year < -500)  return "dirt_path";
        if (year < 500)   return "cobblestone";
        if (year < 1500)  return "gravel";
        if (year < 1800)  return "smooth_stone";
        if (year < 1900)  return "cobblestone";
        if (year < 1950)  return "gray_concrete";
        return "black_concrete";
    }

    // ── STATS ─────────────────────────────────────────────────

    public int getOhmCacheSize() {
        return ohmIndex.getCacheSize(); }
    public int getOsmCacheSize() {
        return osmIndex.getCacheSize(); }
    public boolean isOhmEnabled() {
        return ohmIndex.isEnabled(); }
    public boolean isOsmEnabled() {
        return osmIndex.isEnabled(); }
}