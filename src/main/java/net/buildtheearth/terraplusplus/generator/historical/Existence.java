// ============================================================
// FILE: Existence.java
//
// One existence claim per structure — the single record that
// cases 1, 2 and 3 all collapse into.
//
// CASE 1  OHM has the building, with dates      -> SOURCED  (conf 1.00)
// CASE 2  OSM / Wikidata have a date            -> SOURCED  (conf 0.85-0.90)
// CASE 3  nothing has a date                    -> BOUNDED  (conf 0.40)
//                                                  or ESTIMATED (conf 0.20)
//
// The tier is what separates the three cases; the player only
// ever sees `conf` and the source name.
//
// WHY "BOUNDED" AND NOT A GUESS
// -----------------------------
// A witness (VIDA 2022, Microsoft 2018, the OSM snapshot, a DLR
// WSF settlement year) proves a structure EXISTED BY that year.
// That is a fact, and it caps the model: a footprint Microsoft
// photographed in 2018 cannot get a start of 2020. So case 3 is
// not "we have no idea" — it is "we know an interval, and the
// position inside it is modelled".
//
// MEASURED (RESEARCH_CASE3_NO_DATES.md §9, 132 known Munich
// buildings, leave-one-out): the modelled position has a median
// error of 10 years and a 75th percentile of 60 — against 100
// years for the flat GUESSED_OSM_YEAR=2000 that this replaces.
// That is why the estimate is exposed as a decade-scale label
// and never as a precise year in the UI.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

public final class Existence {

    /** No end year known: still standing. */
    public static final int OPEN     = Integer.MAX_VALUE;
    /** No witness exists for this structure. */
    public static final int NO_CAP   = Integer.MAX_VALUE;

    // ── witness years ────────────────────────────────────────
    // Each is "we have imagery/presence evidence from this year".
    // These are dataset release/survey years, not judgements.
    /** OSM is a present-day survey; the build is pinned to its data pack. */
    public static final int OSM_SNAPSHOT_YEAR       = 2025;
    /** Google/VIDA open-buildings footprints: imagery year. */
    public static final int VIDA_SNAPSHOT_YEAR      = 2022;
    /** Microsoft building footprints (2014 and 2018 releases). */
    public static final int MICROSOFT_SNAPSHOT_YEAR = 2018;

    /**
     * M5: measured, not chosen.
     *
     * Share of held-out Munich buildings whose true year fell within 10 years of the year the
     * cohort model showed = 0.38 (CaseAudit --calibration, 75/25 split, 101 buildings). The
     * previous 0.40 was invented and happened to land within two points; it now cites the run
     * that produced it. Re-measure on a second continent before trusting it globally.
     */
    public static final double CONF_BOUNDED   = 0.38;
    /**
     * UNMEASURED. A structure with no record, no neighbour and no local histogram is placed at
     * its witness year; there is no held-out population of those yet, so this number is a
     * placeholder and is labelled as such rather than defended.
     */
    public static final double CONF_ESTIMATED = 0.10;

    public enum Tier {
        SOURCED,    // case 1 + 2: a real date from a real record
        BOUNDED,    // case 3a: an interval with a fact at both ends
        ESTIMATED   // case 3b: a model, nothing else
    }

    public enum Src {
        OHM, OSM, WIKIDATA,   // case 1 / 2 — records
        COHORT,               // case 3 — quantile position in the cell's cohort (M2)
        NEIGHBOUR,            // case 3 — dated buildings within 300 m
        HISTOGRAM,            // case 3 — era distribution of the cell
        HEURISTIC,            // case 3 — type/region model (last resort)
        WSF                   // case 3 — DLR settlement year (validator/optional)
    }

    public final int  startYear;      // year the structure becomes visible
    public final int  earliestStart;  // earliest it could possibly have started
    public final int  latestStart;    // latest it could have started (= cap, or start)
    public final int  endYear;        // OPEN when still standing
    public final Tier tier;
    public final Src  src;
    public final double conf;
    public final String rawStart;     // verbatim tag, so "1890s" stays "1890s"
    public final String rawEnd;

    public Existence(int startYear, int earliestStart, int latestStart, int endYear,
                     Tier tier, Src src, double conf, String rawStart, String rawEnd) {
        this.startYear     = startYear;
        this.earliestStart = Math.min(earliestStart, startYear);
        this.latestStart   = Math.max(latestStart, startYear);
        this.endYear       = endYear;
        this.tier          = tier;
        this.src           = src;
        this.conf          = conf;
        this.rawStart      = rawStart;
        this.rawEnd        = rawEnd;
    }

    /** Case 1: OHM supplied both ends. */
    public static Existence ohm(int start, int end) {
        return new Existence(start, start, start, end, Tier.SOURCED, Src.OHM, 1.00, null, null);
    }

    /** Case 2: an OSM tag. A range (decade/century) stays a range. */
    public static Existence osm(int earliest, int latest, int end, String raw) {
        // Visibility starts at the LATEST possible year: "1890s" is shown from 1899,
        // never from 1890. Showing it early would be an anachronism; showing it late
        // is merely cautious.
        return new Existence(latest, earliest, latest, end, Tier.SOURCED, Src.OSM,
                earliest == latest ? 0.90 : 0.70, raw, null);
    }

    /** Case 2 via Wikidata (precision already applied by the caller). */
    public static Existence wikidata(int earliest, int latest, int end) {
        return new Existence(latest, earliest, latest, end, Tier.SOURCED, Src.WIKIDATA,
                earliest == latest ? 0.85 : 0.65, null, null);
    }

    /** Case 3: modelled, inside a witness interval when one exists. */
    public static Existence inferred(int start, int earliest, int cap, Src src) {
        Tier t = (cap == NO_CAP) ? Tier.ESTIMATED : Tier.BOUNDED;
        return new Existence(start, earliest, cap == NO_CAP ? start : cap, OPEN, t,
                src, t == Tier.BOUNDED ? CONF_BOUNDED : CONF_ESTIMATED, null, null);
    }

    /**
     * The single visibility rule (plan §9). `guesses` is the world's guessMode: when it is
     * off, only records are drawn, which is how a player gets a "verified history only"
     * world without a second code path.
     */
    public boolean visibleIn(int year, boolean guesses) {
        if (tier != Tier.SOURCED && !guesses) return false;
        // An unplaced claim (no evidence and no witness) is never drawn in any year:
        // there is no year we could defend, so it must not be invented.
        if (startYear == HistoricalDateParser.UNKNOWN_YEAR) return false;
        if (year < startYear) return false;
        return endYear == OPEN || year <= endYear;
    }

    /**
     * Nothing at all: no record, no dated neighbour, no era evidence, no witness.
     * The only honest answer is "we cannot place this building", so it is never drawn
     * in any year rather than being placed at a floor that predates its town.
     */
    public static Existence unplaced() {
        return new Existence(HistoricalDateParser.UNKNOWN_YEAR,
                HistoricalDateParser.UNKNOWN_YEAR, HistoricalDateParser.UNKNOWN_YEAR,
                OPEN, Tier.ESTIMATED, Src.HEURISTIC, 0.0, null, null);
    }

    /** One-line provenance for /terra timeinfo and the debug log. */
    public String label() {
        StringBuilder sb = new StringBuilder();
        sb.append(tier).append(' ').append(src).append(" conf=")
          .append(String.format("%.2f", conf));
        if (startYear == HistoricalDateParser.UNKNOWN_YEAR) return sb.append(" unplaced").toString();
        sb.append(" start=").append(startYear);
        if (tier == Tier.BOUNDED) sb.append(" in[").append(earliestStart).append(", ").append(latestStart).append(']');
        if (tier == Tier.ESTIMATED) sb.append(" (model)");
        if (endYear != OPEN) sb.append(" end=").append(endYear);
        if (rawStart != null) sb.append(" raw=").append(rawStart);
        return sb.toString();
    }
}
