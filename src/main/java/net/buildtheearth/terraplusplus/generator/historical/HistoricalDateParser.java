// ============================================================
// FILE: HistoricalDateParser.java
// Parses OSM/OHM start_date and end_date tag strings into
// integer years. Handles all known OSM date formats including
// BCE dates, centuries, decades, approximations.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class HistoricalDateParser {

    private static final Logger LOGGER =
            LogManager.getLogger("Terra++DateParser");

    public static final int UNKNOWN_YEAR  = Integer.MIN_VALUE;
    /** The conservative year given to an undated OSM object: a labelled guess, capped here. */
    public static final int DEFAULT_OSM_YEAR = DateProvenance.GUESSED_OSM_YEAR;
    public static final int DEFAULT_OHM_YEAR = Integer.MIN_VALUE;

    /**
     * Parse an OSM/OHM date string into an integer year.
     * Returns UNKNOWN_YEAR if unparseable.
     *
     * Supported formats:
     *   "1823"           → 1823
     *   "1823-04"        → 1823
     *   "1823-04-15"     → 1823
     *   "-500"           → -500
     *   "BCE 500"        → -500
     *   "BC 500"         → -500
     *   "500 BCE"        → -500
     *   "500 BC"         → -500
     *   "~1900"          → 1900
     *   "circa 1900"     → 1900
     *   "1940s"          → 1940
     *   "C18"            → 1700
     *   "18th century"   → 1700
     *   "early 19th century" → 1800
     *   "mid 19th century"   → 1850
     *   "late 19th century"  → 1880
     *   "early modern"   → 1500
     *   "medieval"       → 1000
     *   "ancient"        → -500
     *   "prehistoric"    → -3000
     */
    public static int parse(String dateStr) {
        if (dateStr == null || dateStr.isBlank())
            return UNKNOWN_YEAR;

        String s = dateStr.trim().toLowerCase();

        // ── SPECIAL WORDS ────────────────────────────────────
        if (s.equals("prehistoric") || s.equals("prehistory"))
            return -3000;
        if (s.equals("ancient"))
            return -500;
        if (s.equals("medieval") || s.equals("middle ages"))
            return 1000;
        if (s.equals("early modern"))
            return 1500;
        if (s.equals("modern"))
            return 1900;

        // ── BCE / BC FORMATS ─────────────────────────────────
        // "BCE 500", "BC 500"
        if (s.startsWith("bce ") || s.startsWith("bc ")) {
            String num = s.replaceAll("[^0-9]", "");
            try { return -Integer.parseInt(num); }
            catch (NumberFormatException e) { return UNKNOWN_YEAR; }
        }
        // "500 BCE", "500 BC"
        if (s.endsWith(" bce") || s.endsWith(" bc")) {
            String num = s.replaceAll("[^0-9]", "");
            try { return -Integer.parseInt(num); }
            catch (NumberFormatException e) { return UNKNOWN_YEAR; }
        }

        // ── CENTURY FORMATS ───────────────────────────────────
        // "C18", "c18"
        if (s.matches("c\\d{1,2}")) {
            try {
                int century = Integer.parseInt(s.substring(1));
                return (century - 1) * 100;
            } catch (NumberFormatException e) { return UNKNOWN_YEAR; }
        }
        // "18th century", "19th century"
        if (s.contains("century")) {
            String prefix = "";
            if (s.startsWith("early "))  prefix = "early";
            if (s.startsWith("mid "))    prefix = "mid";
            if (s.startsWith("late "))   prefix = "late";
            String num = s.replaceAll("[^0-9]", "");
            if (!num.isEmpty()) {
                try {
                    int century = Integer.parseInt(num);
                    int baseYear = (century - 1) * 100;
                    return switch (prefix) {
                        case "early" -> baseYear;
                        case "mid"   -> baseYear + 50;
                        case "late"  -> baseYear + 80;
                        default      -> baseYear;
                    };
                } catch (NumberFormatException e) {
                    return UNKNOWN_YEAR;
                }
            }
        }

        // ── DECADE FORMAT ─────────────────────────────────────
        // "1940s", "1940's"
        if (s.matches("\\d{4}s") || s.matches("\\d{4}'s")) {
            try {
                return Integer.parseInt(s.substring(0, 4));
            } catch (NumberFormatException e) { return UNKNOWN_YEAR; }
        }

        // ── APPROXIMATE ───────────────────────────────────────
        // "~1900", "circa 1900", "ca. 1900", "ca 1900"
        s = s.replaceAll("^[~≈]", "");
        s = s.replaceAll("^circa\\s+", "");
        s = s.replaceAll("^ca\\.?\\s*", "");
        s = s.trim();

        // ── NEGATIVE YEAR ────────────────────────────────────
        // "-500"
        if (s.startsWith("-")) {
            String num = s.substring(1).replaceAll("[^0-9]", "");
            if (!num.isEmpty()) {
                try { return -Integer.parseInt(num); }
                catch (NumberFormatException e) { return UNKNOWN_YEAR; }
            }
        }

        // ── STANDARD DATE ────────────────────────────────────
        // "1823", "1823-04", "1823-04-15"
        String[] parts = s.split("-");
        if (parts.length >= 1) {
            String yearStr = parts[0].replaceAll("[^0-9]", "");
            if (!yearStr.isEmpty()) {
                try {
                    int year = Integer.parseInt(yearStr);
                    // Sanity check
                    if (year >= -10000 && year <= 9999) return year;
                } catch (NumberFormatException e) {
                    return UNKNOWN_YEAR;
                }
            }
        }

        LOGGER.debug("Unparseable date: '{}'", dateStr);
        return UNKNOWN_YEAR;
    }

    /** "circa"/"~" is a ±5 year assumption, not a parsing artefact — keep it visible here. */
    public static final int APPROX_SLACK_YEARS = 5;

    /**
     * Parse a date string into the RANGE it actually states, instead of faking a year.
     *
     * "1893"      -> [1893, 1893]
     * "1890s"     -> [1890, 1899]     a decade is a range
     * "C18"       -> [1701, 1800]     a century is a range
     * "late C19"  -> [1870, 1899]
     * "~1890"     -> [1885, 1895]     approximation slack (see APPROX_SLACK_YEARS)
     *
     * A caller that needs one year for visibility should use {@code hi}: showing a
     * "1890s" building from 1890 would be an anachronism, showing it from 1899 is
     * merely cautious. A caller that needs a lower bound for a successor rule uses
     * {@code lo}.
     *
     * @return {lo, hi} or null when the string states nothing usable
     */
    public static int[] parseRange(String dateStr) {
        if (dateStr == null || dateStr.isBlank()) return null;
        String s = dateStr.trim().toLowerCase().replace('\u2013', '-').replace('\u2014', '-');

        // decade: 1890s / 1890's / 1890ies
        java.util.regex.Matcher dec = java.util.regex.Pattern
                .compile("(\\d{3,4})\\s*(?:'|’)?\\s*(?:s|ies)\\b").matcher(s);
        if (dec.find()) {
            int y = Integer.parseInt(dec.group(1));
            return new int[]{y, y + 9};
        }

        // century: c18 / 18th century / 19th century [early|mid|late]
        java.util.regex.Matcher cen = java.util.regex.Pattern
                .compile("(\\d{1,2})(?:st|nd|rd|th)\\s+century").matcher(s);
        int lo, hi;
        if (cen.find()) {
            int n = Integer.parseInt(cen.group(1));
            lo = (n - 1) * 100 + 1;
            hi = n * 100;
        } else {
            java.util.regex.Matcher c = java.util.regex.Pattern
                    .compile("\\bc\\s*(\\d{1,2})\\b").matcher(s);
            if (c.find()) {
                int n = Integer.parseInt(c.group(1));
                lo = (n - 1) * 100 + 1;
                hi = n * 100;
            } else {
                int y = parse(dateStr);
                if (y == UNKNOWN_YEAR) return null;
                if (s.contains("~") || s.contains("circa") || s.contains("approx")
                        || s.contains("c.") || s.contains("ca."))
                    return new int[]{y - APPROX_SLACK_YEARS, y + APPROX_SLACK_YEARS};
                return new int[]{y, y};
            }
        }
        if (s.contains("early"))      { hi = lo + 30; }
        else if (s.contains("mid"))   { lo = lo + 30; hi = lo + 39; }
        else if (s.contains("late"))  { lo = hi - 30; }
        return new int[]{lo, hi};
    }

    /** The tags OSM actually uses for a build date, primary first. */
    public static final String[] START_TAGS = {
            "start_date", "start_date:building", "construction_date", "built",
            "opening_date", "opened", "established", "completion_date", "year_built"};

    /**
     * CASE 2, live path: the year a tagged building becomes visible.
     *
     * A tag that states a RANGE is shown from the LATEST year it allows — "1890s" appears in
     * 1899, "C18" in 1800. Showing it from the earliest year would be an anachronism (the
     * building may not exist yet); showing it late is only cautious.
     *
     * @return the visibility year, or UNKNOWN_YEAR when no tag states a date
     */
    public static int startYearForVisibility(
            net.buildtheearth.terraplusplus.generator.historical.DateProvenance.TagLookup tags) {
        if (tags == null) return UNKNOWN_YEAR;
        for (String key : START_TAGS) {
            int[] r = parseRange(tags.get(key));
            if (r != null) return r[1];
        }
        return UNKNOWN_YEAR;
    }

    /**
     * Returns true if the structure should be visible at the given year.
     *
     * @param startYear  Parsed start year (UNKNOWN_YEAR = no start date)
     * @param endYear    Parsed end year   (UNKNOWN_YEAR = no end date)
     * @param currentYear Current game year
     * @param isOsm      True if from OSM (undated = 2000+),
     *                   False if from OHM (undated = always)
     */
    public static boolean isVisibleAt(int startYear, int endYear,
                                       int currentYear, boolean isOsm) {
        // Resolve effective start year
        int effectiveStart;
        if (startYear == UNKNOWN_YEAR) {
            // Should be unreachable: both load paths now resolve every undated structure
            // through ExistenceResolver before asking. Counted so a live log proves it.
            if (isOsm) DateProvenance.countUnresolvedFallback();
            effectiveStart = isOsm ? DEFAULT_OSM_YEAR : Integer.MIN_VALUE;
        } else {
            effectiveStart = startYear;
        }

        // Check start date
        if (currentYear < effectiveStart) return false;

        // Check end date (UNKNOWN_YEAR = never ends)
        if (endYear != UNKNOWN_YEAR && currentYear >= endYear) return false;

        return true;
    }

    /**
     * Returns how many years until a structure appears.
     * Negative means it already appeared.
     * Used for forest clearing logic.
     */
    public static int yearsUntilAppear(int startYear, int currentYear,
                                        boolean isOsm) {
        int effectiveStart = (startYear == UNKNOWN_YEAR)
                ? (isOsm ? DEFAULT_OSM_YEAR : Integer.MIN_VALUE)
                : startYear;
        return effectiveStart - currentYear;
    }

    /**
     * Clamp a year to the valid game range.
     */
    public static int clampYear(int year) {
        return Math.max(-3000, Math.min(9999, year));
    }
}