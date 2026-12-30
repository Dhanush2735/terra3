// ============================================================
// FILE: DateProvenance.java
// WHERE A STRUCTURE'S DATE CAME FROM, and what the time jump
// is allowed to do with a date nobody mapped.
//
// Two rules, both from the acceptance criteria:
//   1. a date that was GUESSED must be labelled as guessed and
//      capped, so a guessed structure can never be drawn in a
//      century it has no evidence for;
//   2. the coverage of real dates (an OSM/OHM tag) must be
//      countable, so "OHM-real vs inferred" is a number and not
//      an impression.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class DateProvenance {

    private DateProvenance() {}

    /** Where an effective date came from, in decreasing order of trust. */
    public static final int TAGGED     = 0;  // start_date / end_date written in the map data
    public static final int ALIASED    = 1;  // construction_date, opening_date, demolished:date...
    public static final int ESTIMATED  = 2;  // StructureDateEstimator (population/type model)
    public static final int GUESSED    = 3;  // no date at all: the conservative default year

    public static final String[] SOURCE_NAME = {"tagged", "aliased", "estimated", "guessed"};

    /**
     * The year used for an undated OSM object. OSM is a present-day survey: a building with no
     * start_date is known to exist NOW and nothing is known about before that. Assuming it has
     * always been there would put every unmapped-date building in 3000 BCE; assuming it appeared
     * in {@code 2000} keeps it out of every earlier year, which is the conservative side of the
     * anachronism rule. It is a guess, so it is labelled as one and it is capped here rather
     * than being scattered through the callers.
     */
    public static final int GUESSED_OSM_YEAR = 2000;

    /** No estimated date may claim a structure is older than this without a tagged date. */
    public static final int ESTIMATE_FLOOR = 1700;

    /**
     * The year used for an undated OSM object BEFORE the existence model existed.
     * Kept only so old call sites still compile; the resolver no longer uses it, because
     * measured against 132 real buildings it was wrong by 100 years at the median
     * (RESEARCH_CASE3_NO_DATES.md §9). Do not reintroduce it as a default.
     */
    @Deprecated
    public static final int LEGACY_FLAT_GUESS_YEAR = GUESSED_OSM_YEAR;

    /**
     * Player-facing summary for /terra timeinfo: how much of what is loaded is RECORD and how
     * much is MODEL, plus which evidence placed the modelled ones. A world that says
     * "43 % record" is honest; one that silently guesses is not.
     */
    public static String caseMixLine() {
        int sourced = tierN(Existence.Tier.SOURCED);
        int bounded = tierN(Existence.Tier.BOUNDED);
        int est     = tierN(Existence.Tier.ESTIMATED);
        int all     = sourced + bounded + est;
        if (all == 0) return "no structures dated yet";
        return String.format(
                "record %.0f%% (%d) - bounded %.0f%% (%d) - modelled %.0f%% (%d)"
                + " | evidence: cohort %d, neighbour %d, histogram %d, heuristic %d"
                + " | unplaced %d",
                100.0 * sourced / all, sourced,
                100.0 * bounded / all, bounded,
                100.0 * est / all, est,
                srcN(Existence.Src.COHORT), srcN(Existence.Src.NEIGHBOUR),
                srcN(Existence.Src.HISTOGRAM), srcN(Existence.Src.HEURISTIC),
                UNRESOLVED_FALLBACK.get());
    }

    /** Counters, printed by the generator when -Dterra.time.stats=true. */
    private static final Map<Integer, AtomicInteger> COUNTS = new ConcurrentHashMap<>();
    private static final AtomicInteger ANACHRONISM_RISK = new AtomicInteger();

    /** Case mix: how many structures fell into case 1/2 (sourced), 3a (bounded), 3b (estimated). */
    private static final Map<Existence.Tier, AtomicInteger> TIERS = new ConcurrentHashMap<>();
    /** Which evidence resolved the case-3 structures. */
    private static final Map<Existence.Src, AtomicInteger> CASE3_SRC = new ConcurrentHashMap<>();

    /**
     * -Dterra.time.guessMode=off hides every modelled (case-3) structure, so a world can be
     * played on verified records only. Default is on, which is what the game did before.
     * Read once: this is consulted for every structure on every chunk build.
     */
    private static final boolean GUESS_ENABLED;
    static {
        String v = System.getProperty("terra.time.guessMode", "cohort");
        GUESS_ENABLED = !(v.equalsIgnoreCase("off") || v.equalsIgnoreCase("none")
                || v.equalsIgnoreCase("false") || v.equalsIgnoreCase("0"));
    }

    public static boolean guessEnabled() { return GUESS_ENABLED; }

    public static void countTier(Existence.Tier tier) {
        TIERS.computeIfAbsent(tier, k -> new AtomicInteger()).incrementAndGet();
    }

    public static void countCase3Src(Existence.Src src) {
        CASE3_SRC.computeIfAbsent(src, k -> new AtomicInteger()).incrementAndGet();
    }

    private static int tierN(Existence.Tier t) {
        AtomicInteger a = TIERS.get(t);
        return a == null ? 0 : a.get();
    }

    private static int srcN(Existence.Src s) {
        AtomicInteger a = CASE3_SRC.get(s);
        return a == null ? 0 : a.get();
    }

    public static void count(int source) {
        COUNTS.computeIfAbsent(source, k -> new AtomicInteger()).incrementAndGet();
    }

    /** Times an undated structure reached the visibility rule without a case-3 resolution. */
    private static final AtomicInteger UNRESOLVED_FALLBACK = new AtomicInteger();

    public static void countUnresolvedFallback() {
        UNRESOLVED_FALLBACK.incrementAndGet();
    }

    public static void countAnachronismRisk() {
        ANACHRONISM_RISK.incrementAndGet();
    }

    public static String report() {
        StringBuilder sb = new StringBuilder("DATES");
        int tagged = n(TAGGED) + n(ALIASED);
        int all = tagged + n(ESTIMATED) + n(GUESSED);
        sb.append(" structures=").append(all);
        for (int i = 0; i < SOURCE_NAME.length; i++)
            sb.append(' ').append(SOURCE_NAME[i]).append('=').append(n(i));
        sb.append(String.format(" real-date-coverage=%.1f%%", all == 0 ? 0.0 : 100.0 * tagged / all));
        sb.append(" guessed-cap=").append(GUESSED_OSM_YEAR);
        sb.append(" estimate-floor=").append(ESTIMATE_FLOOR);
        sb.append(" anachronism-risk=").append(ANACHRONISM_RISK.get());
        sb.append(" unresolved-fallback=").append(UNRESOLVED_FALLBACK.get());
        sb.append(" cases sourced=").append(tierN(Existence.Tier.SOURCED))
          .append(" bounded=").append(tierN(Existence.Tier.BOUNDED))
          .append(" estimated=").append(tierN(Existence.Tier.ESTIMATED));
        sb.append(" case3-evidence cohort=").append(srcN(Existence.Src.COHORT))
          .append(" neighbour=").append(srcN(Existence.Src.NEIGHBOUR))
          .append(" histogram=").append(srcN(Existence.Src.HISTOGRAM))
          .append(" heuristic=").append(srcN(Existence.Src.HEURISTIC))
          .append(" wsf=").append(srcN(Existence.Src.WSF));
        return sb.toString();
    }

    private static int n(int i) {
        AtomicInteger a = COUNTS.get(i);
        return a == null ? 0 : a.get();
    }

    /** Reads one tag value; a JsonObject of tags and a Map both fit. */
    public interface TagLookup { String get(String key); }

    /** The start date read from a tag map, with the tag it came from. */
    public static final class StartDate {
        public final int year;
        public final int source;
        StartDate(int year, int source) { this.year = year; this.source = source; }
    }

    /**
     * Read a start year, preferring the tags that state a build date and falling back through the
     * aliases OSM actually uses. {@code start_date} was the only tag read before, so a building
     * tagged {@code construction_date=1893} (or {@code opening_date}) looked undated and was
     * treated as having appeared in 2000 - a 19th century building that vanished from every year
     * before 2000 in the time jump.
     */
    public static StartDate startDate(Map<String, String> tags) {
        return startDate(tags::get);
    }

    public static StartDate startDate(TagLookup tags) {
        int y = HistoricalDateParser.parse(tag(tags, "start_date"));
        if (y != HistoricalDateParser.UNKNOWN_YEAR) return new StartDate(y, TAGGED);
        for (String k : new String[]{"start_date:building", "construction_date", "built",
                "opening_date", "opened", "established", "completion_date", "year_built"}) {
            y = HistoricalDateParser.parse(tag(tags, k));
            if (y != HistoricalDateParser.UNKNOWN_YEAR) return new StartDate(y, ALIASED);
        }
        return new StartDate(HistoricalDateParser.UNKNOWN_YEAR, GUESSED);
    }

    /**
     * Read an end year: the year the structure stopped existing. {@code end_date} first, then the
     * tags OSM uses for demolition and destruction. A demolished building with only
     * {@code demolished:date} used to be drawn for ever.
     */
    public static StartDate endDate(Map<String, String> tags) {
        return endDate(tags::get);
    }

    public static StartDate endDate(TagLookup tags) {
        int y = HistoricalDateParser.parse(tag(tags, "end_date"));
        if (y != HistoricalDateParser.UNKNOWN_YEAR) return new StartDate(y, TAGGED);
        for (String k : new String[]{"end_date:building", "demolished:date", "demolished",
                "destroyed:date", "destroyed", "removed:date", "removed", "ruined:date"}) {
            y = HistoricalDateParser.parse(tag(tags, k));
            if (y != HistoricalDateParser.UNKNOWN_YEAR) return new StartDate(y, ALIASED);
        }
        return new StartDate(HistoricalDateParser.UNKNOWN_YEAR, GUESSED);
    }

    private static String tag(TagLookup tags, String key) {
        if (tags == null) return null;
        String v = tags.get(key);
        if (v == null || v.isBlank()) return null;
        return v;
    }
}
