// ============================================================
// FILE: TerraTimeManager.java
// FIX: getWorldPath() returns a Path directly in Forge 1.20.1.
//      Removed the incorrect .toPath() call.
//      Used server.getWorldPath(LevelResource.ROOT) correctly.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.buildtheearth.terraplusplus.config.TerraWorldConfig;

import java.io.*;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;

@Mod.EventBusSubscriber(modid = "terraplusplus")
public class TerraTimeManager {

    private static final Logger LOGGER =
        LogManager.getLogger("Terra++Time");

    // ── CONSTANTS ─────────────────────────────────────────────
    public static final int   BASE_YEAR     = -3000;
    public static final int   DAYS_PER_YEAR = 365;
    public static final int   MIN_YEAR      = -3000;
    public static final int   MAX_YEAR      = 9999;
    public static final int[] VALID_SCALES  = {1,10,25,50};

    private static final String SAVE_FILE =
        "terra_time.dat";
    private static final int SAVE_INTERVAL_TICKS = 100;

    // ── STATE ─────────────────────────────────────────────────
    private static volatile int     timeScale      = 1;
    private static volatile int     currentYear    = BASE_YEAR;
    private static volatile int     lastSavedYear  = BASE_YEAR;
    private static volatile int     lastSavedScale = 1;
    private static volatile boolean initialized    = false;
    private static volatile boolean timeEnabled    = true;

    private static int tickCounter = 0;
    private static final AtomicInteger yearChangeCount =
        new AtomicInteger(0);

    private TerraTimeManager() {}

    // ── INITIALIZATION ────────────────────────────────────────

    public static void initialize(boolean enabled,
            int scale, int baseYearOverride) {
        if (!TerraWorldConfig.TIMEJUMP_FEATURE_ENABLED) {
            // TEMPORARY: timejump feature removed (owner
            // directive). The world behaves as present day,
            // so structures are OSM + VIDA + Microsoft only.
            timeEnabled = false;
            timeScale   = clampScale(scale);
            currentYear = java.time.Year.now().getValue();
            initialized = true;
            LOGGER.info(
                "TerraTimeManager: timejump disabled "
                + "(temporary); year pinned to {}",
                currentYear);
            return;
        }
        timeEnabled = enabled;
        timeScale   = clampScale(scale);
        currentYear = Math.max(MIN_YEAR,
            Math.min(MAX_YEAR, baseYearOverride));
        // START-YEAR FIX: the clock anchor used to stay at the present
        // day, so a world seeded at BASE_YEAR had its year rewritten to
        // "today" on the very first server tick (calculateYear(0) gave
        // the anchor year, which no longer matched currentYear). The
        // anchor is part of the start state, not a separate default.
        yearAnchorYear = currentYear;
        yearAnchorDay  = 0L;
        initialized = true;
        LOGGER.info(
            "TerraTimeManager init: enabled={} "
            +"scale={}x startYear={}",
            enabled, timeScale, currentYear);
    }

    public static void initialize() {
        // DEFAULT START YEAR = BASE_YEAR (-3000), by owner directive.
        //
        // History of this line, so nobody "fixes" it back by accident:
        // the no-arg path used to pass the present year, because a new
        // world starting in 3000 BCE was empty of buildings and that
        // looked like a broken generator rather than a correct
        // timeline. The owner has now chosen the empty start on
        // purpose: a fresh world begins before any building exists and
        // the player jumps forward through history themselves.
        //
        // Consequence to expect: at -3000 the surface is bare. Nothing
        // is wrong. /terra year 1900 (or any later year) builds the
        // world for that year.
        initialize(true, 1, BASE_YEAR);
    }

    // ── TICK HANDLER ──────────────────────────────────────────

    @SubscribeEvent
    public static void onServerTick(
            TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (!initialized || !timeEnabled) return;

        tickCounter++;

        ServerLevel level = getOverworld();
        if (level != null) {
            long worldDay = level.getDayTime() / 24000L;
            int newYear = calculateYear(worldDay);
            if (newYear != currentYear) {
                int oldYear = currentYear;
                currentYear = newYear;
                yearChangeCount.incrementAndGet();
                onYearChanged(oldYear, newYear, level);
            }
        }

        if (tickCounter % SAVE_INTERVAL_TICKS == 0) {
            if (currentYear != lastSavedYear
                    || timeScale != lastSavedScale) {
                save();
            }
        }
    }

    // ── YEAR CALCULATION ──────────────────────────────────────

    /**
     * The year the world clock is anchored to, and the world day it was anchored on.
     *
     * <p>Until now the year was {@code BASE_YEAR + worldDay*scale/365}, i.e. a new world started in
     * 3000 BCE and stayed there until somebody jumped the clock forward 5,000 years. Every OSM
     * structure without a start_date is assumed to date from {@code GUESSED_OSM_YEAR} (2000), so a
     * fresh world was empty of buildings: that is why the whole time feature had to be switched
     * off. Anchoring the clock to the present day makes day 0 of a new world today (2026), which is
     * what the world looks like without the time feature at all, and a jump then moves the anchor
     * instead of computing a year from an arbitrary epoch.
     */
    private static volatile int  yearAnchorYear = java.time.Year.now().getValue();
    private static volatile long yearAnchorDay  = 0L;

    public static int  getAnchorYear() { return yearAnchorYear; }
    public static long getAnchorDay()  { return yearAnchorDay; }

    public static int calculateYear(long worldDay) {
        long yearsElapsed = ((worldDay - yearAnchorDay) * timeScale) / DAYS_PER_YEAR;
        return clampYear(yearAnchorYear + (int) yearsElapsed);
    }

    /** The world day at which the given year starts, for the jump command. */
    public static long worldDayForYear(int year) {
        long days = ((long) year - yearAnchorYear) * DAYS_PER_YEAR / Math.max(1, timeScale);
        return yearAnchorDay + days;
    }

    /** Set the year directly (a jump): the anchor moves with it, so the clock keeps ticking. */
    public static void setYear(int year, long worldDay) {
        currentYear = clampYear(year);
        yearAnchorYear = currentYear;
        yearAnchorDay = worldDay;
    }

    public static int clampYear(int year) {
        return Math.max(MIN_YEAR, Math.min(MAX_YEAR, year));
    }

    public static int getCurrentYear() {
        return currentYear;
    }
    public static int getTimeScale() {
        return timeScale;
    }
    public static boolean isTimeEnabled() {
        return timeEnabled;
    }

    public static void setTimeScale(int scale) {
        timeScale = clampScale(scale);
        LOGGER.info(
            "Time scale set to {}x (year={})",
            timeScale, currentYear);
        save();
    }

    public static void setTimeEnabled(boolean enabled) {
        timeEnabled = enabled
            && TerraWorldConfig.TIMEJUMP_FEATURE_ENABLED;
        LOGGER.info("Time system {}",
            enabled ? "enabled" : "disabled");
    }

    // ── ERA NAME ──────────────────────────────────────────────

    public static String getEraName(int year) {
        if (year < -2000) return "Prehistoric";
        if (year < -1000) return "Ancient";
        if (year < -500)  return "Classical Antiquity";
        if (year < 0)     return "Late Antiquity";
        if (year < 500)   return "Early Medieval";
        if (year < 1000)  return "Medieval";
        if (year < 1300)  return "High Medieval";
        if (year < 1500)  return "Late Medieval";
        if (year < 1700)  return "Early Modern";
        if (year < 1800)  return "Age of Enlightenment";
        if (year < 1900)  return "Industrial Revolution";
        if (year < 1950)  return "Early Modern Era";
        if (year < 2000)  return "20th Century";
        return "Contemporary";
    }

    public static String formatYear(int year) {
        if (year < 0)
            return Math.abs(year) + " BCE";
        return year + " CE";
    }

    // ── YEAR CHANGE EVENT ─────────────────────────────────────

    private static void onYearChanged(int oldYear,
            int newYear, ServerLevel level) {
        if (Math.abs(newYear - oldYear) >= 10
                || newYear % 100 == 0) {
            LOGGER.info(
                "Year advanced: {} → {} ({})",
                formatYear(oldYear),
                formatYear(newYear),
                getEraName(newYear));
        }
    }

    // ── PERSISTENCE ───────────────────────────────────────────

    public static void save() {
        try {
            ServerLevel level = getOverworld();
            if (level == null) return;

            Path worldDir = level.getServer()
                .getWorldPath(LevelResource.ROOT);
            Path saveFile = worldDir.resolve(SAVE_FILE);

            Files.createDirectories(
                saveFile.getParent() != null
                ? saveFile.getParent()
                : worldDir);

            try (DataOutputStream dos =
                    new DataOutputStream(
                    new BufferedOutputStream(
                    Files.newOutputStream(saveFile)))) {
                dos.writeInt(currentYear);
                dos.writeInt(timeScale);
                dos.writeBoolean(timeEnabled);
                dos.writeLong(
                    System.currentTimeMillis());
                // The clock anchor: without it a reload recomputed the year from the old epoch.
                dos.writeInt(yearAnchorYear);
                dos.writeLong(yearAnchorDay);
            }
            lastSavedYear  = currentYear;
            lastSavedScale = timeScale;
            LOGGER.debug(
                "Saved time state: year={} scale={}x",
                currentYear, timeScale);
        } catch (Exception e) {
            LOGGER.warn(
                "Failed to save time state: {}",
                e.getMessage());
        }
    }

    public static void load(ServerLevel level) {
        try {
            Path worldDir = level.getServer()
                .getWorldPath(LevelResource.ROOT);
            Path saveFile = worldDir.resolve(SAVE_FILE);

            if (!Files.exists(saveFile)) {
                // No saved year. Two very different situations look
                // identical from here, so tell them apart before
                // choosing a year:
                //   * no region files yet      -> brand-new world:
                //     start at BASE_YEAR (-3000), as the owner asked.
                //   * region files already on disk -> an existing world
                //     made before terra_time.dat existed. Rebuilding it
                //     to -3000 would erase every building in it, so it
                //     keeps the present day and is left alone.
                boolean existingWorld = hasRegionFiles(worldDir);
                int startYear = existingWorld
                    ? java.time.Year.now().getValue()
                    : BASE_YEAR;
                currentYear    = startYear;
                yearAnchorYear = startYear;
                yearAnchorDay  = 0L;
                lastSavedYear  = startYear;
                lastSavedScale = timeScale;
                LOGGER.info(
                    "No terra_time.dat found ({} world), starting from year {}",
                    existingWorld ? "existing" : "new", startYear);
                initialized = true;
                return;
            }

            try (DataInputStream dis =
                    new DataInputStream(
                    new BufferedInputStream(
                    Files.newInputStream(saveFile)))) {
                currentYear  = dis.readInt();
                timeScale    = clampScale(dis.readInt());
                timeEnabled  = dis.readBoolean();
                long savedAt = dis.readLong();
                try {
                    yearAnchorYear = dis.readInt();
                    yearAnchorDay  = dis.readLong();
                } catch (java.io.EOFException olderSave) {
                    // saves written before the anchor existed: keep the year they recorded
                    yearAnchorYear = currentYear;
                    yearAnchorDay  = 0L;
                }
                LOGGER.info(
                    "Loaded time state: year={} "
                    +"scale={}x enabled={} "
                    +"(saved {}ms ago)",
                    currentYear, timeScale,
                    timeEnabled,
                    System.currentTimeMillis()
                        - savedAt);
            }
            if (!TerraWorldConfig.TIMEJUMP_FEATURE_ENABLED) {
                // TEMPORARY: an old save file must not
                // resurrect the timejump feature.
                timeEnabled = false;
                currentYear =
                    java.time.Year.now().getValue();
            }
            lastSavedYear  = currentYear;
            lastSavedScale = timeScale;
            initialized    = true;
        } catch (Exception e) {
            LOGGER.warn(
                "Failed to load time state: {} "
                +"— starting from scratch",
                e.getMessage());
            currentYear = BASE_YEAR;
            timeScale   = 1;
            initialized = true;
        }
    }

    /** True when this world already has generated chunks on disk. */
    private static boolean hasRegionFiles(Path worldDir) {
        Path region = worldDir.resolve("region");
        if (!Files.isDirectory(region)) return false;
        try (java.util.stream.Stream<Path> s = Files.list(region)) {
            return s.anyMatch(p -> p.getFileName().toString().endsWith(".mca"));
        } catch (Exception e) {
            return true; // unsure -> behave like an existing world (safer)
        }
    }

    // ── FORCE RECALCULATE ─────────────────────────────────────

    public static void forceRecalculate(
            ServerLevel level) {
        if (level == null) return;
        long worldDay = level.getDayTime() / 24000L;
        int newYear = calculateYear(worldDay);
        int oldYear = currentYear;
        currentYear = newYear;
        if (oldYear != newYear) {
            yearChangeCount.incrementAndGet();
            LOGGER.info(
                "Time jump: {} → {} ({})",
                formatYear(oldYear),
                formatYear(newYear),
                getEraName(newYear));
        }
    }

    // ── HELPERS ───────────────────────────────────────────────

    private static int clampScale(int scale) {
        for (int v : VALID_SCALES)
            if (v == scale) return scale;
        int best = VALID_SCALES[0];
        int bestDiff = Math.abs(scale - best);
        for (int v : VALID_SCALES) {
            int diff = Math.abs(scale - v);
            if (diff < bestDiff) {
                best = v;
                bestDiff = diff;
            }
        }
        return best;
    }

    private static ServerLevel getOverworld() {
        try {
            var server = ServerLifecycleHooks
                .getCurrentServer();
            if (server == null) return null;
            return server.overworld();
        } catch (Exception e) {
            return null;
        }
    }

    public static int getYearChangeCount() {
        return yearChangeCount.get();
    }
}