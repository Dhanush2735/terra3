// ============================================================
// FILE: TerraTimeCommand.java
// Commands:
//   /terra year              — show current year
//   /terra timescale 1x      — set speed
//   /terra timescale 10x
//   /terra timescale 25x
//   /terra timescale 50x
//   /terra timejump <year>   — jump to specific year
//   /terra timeinfo          — detailed time info
// FIX: scheduleLoadedChunkRefresh() called after time jump.
// FIX: Roads generate with buildings in pass 2, not instant.
//      Client chunk resync ensures no invisible structures.
// FIX: Water sync uses chunkMap.getChunks() to reach
//      semi-loaded chunks that getChunk(x,z,false) misses.
//      Fallback to snapshot if chunkMap unavailable.
// ADDED: PersistentChunkRefreshIndex generation advance.
// ADDED: postJumpRescanCountdown for semi-loaded chunk fix.
// ADDED: Algorithm logging around time jump.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.TerraChunkGenerator;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.server.ServerLifecycleHooks;

@Mod.EventBusSubscriber(modid = "terraplusplus")
public class TerraTimeCommand {

    private static final
        org.apache.logging.log4j.Logger LOGGER =
        org.apache.logging.log4j.LogManager
        .getLogger("Terra++TimeCmd");

    @SubscribeEvent
    public static void onRegisterCommands(
            RegisterCommandsEvent event) {
        register(event.getDispatcher());
    }

    public static void register(
            CommandDispatcher<CommandSourceStack>
            dispatcher) {
        dispatcher.register(
            Commands.literal("terra")

            // ── /terra year ───────────────────────────
            .then(Commands.literal("year")
                .executes(ctx -> {
                    int year =
                        TerraTimeManager
                        .getCurrentYear();
                    int scale =
                        TerraTimeManager.getTimeScale();
                    String era =
                        TerraTimeManager.getEraName(year);
                    String fmt =
                        TerraTimeManager.formatYear(year);
                    ctx.getSource().sendSuccess(
                        () -> Component.literal(
                            "§6[Terra++]§r Current year:"
                            +" §e"+fmt
                            +"§r | Era: §b"+era
                            +"§r | Speed: §a"+scale+"x"),
                        false);
                    return 1;
                }))

            // ── /terra timescale ──────────────────────
            .then(Commands.literal("timescale")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("1x")
                    .executes(ctx ->
                        setScale(ctx.getSource(), 1)))
                .then(Commands.literal("10x")
                    .executes(ctx ->
                        setScale(ctx.getSource(), 10)))
                .then(Commands.literal("25x")
                    .executes(ctx ->
                        setScale(ctx.getSource(), 25)))
                .then(Commands.literal("50x")
                    .executes(ctx ->
                        setScale(ctx.getSource(), 50))))

            // ── /terra timejump <year> ────────────────
            .then(Commands.literal("timejump")
                .requires(src -> src.hasPermission(2))
                .then(Commands.argument("year",
                        IntegerArgumentType.integer(
                            -3000, 9999))
                    .executes(ctx -> {
                        int targetYear =
                            IntegerArgumentType
                            .getInteger(ctx, "year");
                        return executeTimeJump(
                            ctx.getSource(),
                            targetYear);
                    })))

            // ── /terra timeinfo ───────────────────────
            .then(Commands.literal("timeinfo")
                .executes(ctx -> {
                    int year =
                        TerraTimeManager
                        .getCurrentYear();
                    int scale =
                        TerraTimeManager.getTimeScale();
                    boolean en =
                        TerraTimeManager.isTimeEnabled();
                    ServerLevel level = getOverworld();
                    long worldTick = level != null
                        ? level.getDayTime() : 0;
                    long worldDay =
                        worldTick / 24000L;
                    int refreshPending =
                        TerraChunkGenerator
                        .getRefreshQueueSize();
                    ctx.getSource().sendSuccess(
                        () -> Component.literal(
                            "§6[Terra++] Time System§r\n"
                            +"  Year: §e"
                            +TerraTimeManager
                                .formatYear(year)
                            +"§r\n"
                            +"  Era: §b"
                            +TerraTimeManager
                                .getEraName(year)
                            +"§r\n"
                            +"  Scale: §a"+scale
                            +"x§r\n"
                            +"  Enabled: §a"+en
                            +"§r\n"
                            +"  World day: §7"+worldDay
                            +"§r\n"
                            +"  World tick: §7"+worldTick
                            +"§r\n"
                            +"  365 MC days = §e"+scale
                            +" year(s)§r\n"
                            +"  Days per year: §7"
                            +TerraTimeManager.DAYS_PER_YEAR
                            +"§r\n"
                            +"  Dates: §7"
                            +DateProvenance.caseMixLine()
                            +"§r\n"
                            +"  Evidence layers: §7"
                            +SettlementCaps.report()+" · "+StockWeights.report()
                            +"§r\n"
                            +"  Refresh pending: §7"
                            +refreshPending
                            +" chunks§r\n"
                            +"  Refresh gen: §7"
                            +PersistentChunkRefreshIndex
                                .getGeneration()
                            +"§r\n"
                            +"  Loaded now: §7"
                            +PersistentChunkRefreshIndex
                                .getLoadedChunkCount()
                            +" chunks§r\n"
                            +"  Rescan countdown: §7"
                            +TerraChunkGenerator
                                .postJumpRescanCountdown
                            +" ticks§r"),
                        false);
                    return 1;
                }))

            // ── /terra refresh audit (read-only) ──────
            // ── /terra markers ────────────────────────
            // Wool block per chunk showing what happened to it.
            .then(Commands.literal("markers")
                .executes(ctx -> reply(ctx.getSource(),
                    ChunkStatusMarkers.legend() + "\n  " + ChunkStatusMarkers.summary()))
                .then(Commands.literal("on")
                    .executes(ctx -> {
                        ChunkStatusMarkers.setEnabled(true);
                        return reply(ctx.getSource(),
                            "§6[Terra++]§r chunk status markers §aON§r at y="
                            + ChunkStatusMarkers.markerY()
                            + " - one wool block per chunk, chunk centre."
                            + "\n" + ChunkStatusMarkers.legend());
                    }))
                .then(Commands.literal("off")
                    .executes(ctx -> {
                        ChunkStatusMarkers.setEnabled(false);
                        return reply(ctx.getSource(),
                            "§6[Terra++]§r chunk status markers §cOFF§r (existing blocks stay).");
                    }))
                .then(Commands.literal("summary")
                    .executes(ctx -> reply(ctx.getSource(),
                        "§6[Terra++]§r " + ChunkStatusMarkers.summary())))
                // read one chunk's whole column back out of the world
                .then(Commands.literal("here")
                    .executes(ctx -> {
                        ServerLevel level = getOverworld();
                        if (level == null) return reply(ctx.getSource(), "§cNo server");
                        net.minecraft.core.BlockPos bp;
                        try {
                            bp = ctx.getSource().getPlayerOrException()
                                .blockPosition();
                        } catch (Exception e) {
                            return reply(ctx.getSource(),
                                "§cRun this in game (it reads your chunk)");
                        }
                        return reply(ctx.getSource(), "§6[Terra++]§r "
                            + ChunkStatusMarkers.historyAt(level,
                                bp.getX() >> 4, bp.getZ() >> 4));
                    }))
                .then(Commands.literal("at")
                    .then(Commands.argument("cx", IntegerArgumentType.integer())
                        .then(Commands.argument("cz", IntegerArgumentType.integer())
                            .executes(ctx -> {
                                ServerLevel level = getOverworld();
                                if (level == null)
                                    return reply(ctx.getSource(), "§cNo server");
                                int cx = IntegerArgumentType.getInteger(ctx, "cx");
                                int cz = IntegerArgumentType.getInteger(ctx, "cz");
                                return reply(ctx.getSource(), "§6[Terra++]§r "
                                    + ChunkStatusMarkers.historyAt(level, cx, cz));
                            }))))
                .then(Commands.literal("clear")
                    .executes(ctx -> markersClear(ctx.getSource(), 64))
                    .then(Commands.argument("radius", IntegerArgumentType.integer(1, 512))
                        .executes(ctx -> markersClear(ctx.getSource(),
                            IntegerArgumentType.getInteger(ctx, "radius"))))))

            // ── /terra jumpstep ───────────────────────
            // One chunk, one stage, one command. Nothing runs
            // automatically while it is on.
            .then(Commands.literal("jumpstep")
                .executes(ctx -> jumpstepStatus(ctx.getSource()))
                .then(Commands.literal("on")
                    .executes(ctx -> {
                        ManualJumpStep.setSuspended(true);
                        return reply(ctx.getSource(),
                            "§6[Terra++]§r Manual stepping §cON§r - automatic "
                            + "refresh and placement are suspended. "
                            + "Nothing will move except what you command.");
                    }))
                .then(Commands.literal("off")
                    .executes(ctx -> {
                        ManualJumpStep.setSuspended(false);
                        ManualJumpStep.setTarget(null);
                        return reply(ctx.getSource(),
                            "§6[Terra++]§r Manual stepping §aOFF§r - normal "
                            + "behaviour resumed.");
                    }))
                .then(Commands.literal("status")
                    .executes(ctx -> jumpstepStatus(ctx.getSource())))
                .then(Commands.literal("inspect")
                    .executes(ctx -> {
                        ServerLevel level = getOverworld();
                        ChunkPos pos = ManualJumpStep.getTarget();
                        if (level == null || pos == null)
                            return reply(ctx.getSource(), "§cNo chunk selected. Use /terra jumpstep pick");
                        return reply(ctx.getSource(),
                            TerraChunkGenerator.manualInspect(level, pos));
                    }))
                .then(Commands.literal("clear")
                    .executes(ctx -> manualStage(ctx.getSource(), 1)))
                .then(Commands.literal("place")
                    .executes(ctx -> manualStage(ctx.getSource(), 2)))
                .then(Commands.literal("done")
                    .executes(ctx -> manualStage(ctx.getSource(), 3)))
                .then(Commands.literal("pick")
                    .executes(ctx -> manualPick(ctx.getSource(), 48))
                    .then(Commands.argument("radius", IntegerArgumentType.integer(1, 512))
                        .executes(ctx -> manualPick(ctx.getSource(),
                            IntegerArgumentType.getInteger(ctx, "radius")))))
                .then(Commands.literal("year")
                    .then(Commands.argument("year", IntegerArgumentType.integer(-4000, 3000))
                        .executes(ctx -> manualYear(ctx.getSource(),
                            IntegerArgumentType.getInteger(ctx, "year"))))))

            .then(Commands.literal("refresh")
                .then(Commands.literal("audit")
                    .executes(ctx -> {
                        ServerLevel level = getOverworld();
                        if (level == null) {
                            ctx.getSource().sendFailure(
                                Component.literal(
                                    "§c[Terra++] Cannot find overworld."));
                            return 0;
                        }
                        ctx.getSource().sendSuccess(
                            () -> Component.literal(
                                RefreshAudit.report(level)),
                            false);
                        return 1;
                    }))
                .then(Commands.literal("repair")
                    .executes(ctx -> repair(ctx, 24))
                    .then(Commands.argument("radius",
                        IntegerArgumentType.integer(1, 512))
                        .executes(ctx -> repair(ctx,
                            IntegerArgumentType.getInteger(ctx, "radius"))))))
        );
    }

    // ── REPAIR DAMAGED CHUNKS ─────────────────────────────────
    /**
     * Re-queue every chunk the stripped-chunk ledger remembers as BROKEN for a
     * full clear + rebuild. Loaded chunks only; never force-loads, never touches
     * gray (ORPHANED) chunks - those still hold blocks and need an adopt repair,
     * not a second copy on top.
     */
    private static int repair(com.mojang.brigadier.context.CommandContext<
            CommandSourceStack> ctx, int radius) {
        ServerLevel level = getOverworld();
        if (level == null) {
            ctx.getSource().sendFailure(
                Component.literal("§c[Terra++] Cannot find overworld."));
            return 0;
        }
        String msg = net.buildtheearth.terraplusplus.generator
            .TerraChunkGenerator.forceRepairStripped(level, radius);
        ctx.getSource().sendSuccess(
            () -> Component.literal("§6[Terra++]§r " + msg), false);
        return 1;
    }

    // ── SET SCALE ─────────────────────────────────────────────
    private static int setScale(
            CommandSourceStack src, int scale) {
        if (!TerraWorldConfig.TIMEJUMP_FEATURE_ENABLED) {
            src.sendFailure(Component.literal(
                "§c[Terra++] Time system is temporarily "
                + "disabled."));
            return 0;
        }
        TerraTimeManager.setTimeScale(scale);
        src.sendSuccess(
            () -> Component.literal(
                "§6[Terra++]§r Time scale set to §a"
                +scale+"x§r. 365 MC days = §e"
                +scale+" year(s)§r."),
            true);
        return 1;
    }

    // ── TIME JUMP ─────────────────────────────────────────────
    private static int executeTimeJump(
            CommandSourceStack src, int targetYear) {
        if (!TerraWorldConfig.TIMEJUMP_FEATURE_ENABLED) {
            src.sendFailure(Component.literal(
                "§c[Terra++] Time jump is temporarily "
                + "disabled."));
            return 0;
        }
        ServerLevel level = getOverworld();
        if (level == null) {
            src.sendFailure(Component.literal(
                "§c[Terra++] Cannot find overworld."));
            return 0;
        }

        int scale = TerraTimeManager.getTimeScale();
        if (scale <= 0) scale = 1;

        if (targetYear < TerraTimeManager.MIN_YEAR
                || targetYear > TerraTimeManager.MAX_YEAR) {
            src.sendFailure(Component.literal(
                "§c[Terra++] Target year " + targetYear
                + " is outside " + TerraTimeManager.MIN_YEAR
                + ".." + TerraTimeManager.MAX_YEAR));
            return 0;
        }

        LOGGER.info(
            "TIMEJUMP_START targetYear={} "
            + "currentGen={} loadedSetSize={} "
            + "refreshQueueSize={}",
            targetYear,
            PersistentChunkRefreshIndex.getGeneration(),
            PersistentChunkRefreshIndex
                .getLoadedChunkCount(),
            TerraChunkGenerator.getRefreshQueueSize());

        // The clock is anchored to the year the world is in, so the world day for a target year
        // comes from the anchor. Computing it from a fixed -3000 epoch (the old code) meant a jump
        // to 1900 set the world clock to day 1,788,500 - a clock that then ran on from 1900 at the
        // configured scale, which is right, but whose "base" was an epoch the world was never in.
        long worldDay = TerraTimeManager.worldDayForYear(targetYear);
        long worldTick = worldDay * 24000L;
        long currentTimeOfDay =
            level.getDayTime() % 24000L;
        long newWorldTime =
            worldTick + currentTimeOfDay;

        level.setDayTime(newWorldTime);
        TerraTimeManager.setYear(targetYear, worldDay);
        TerraTimeManager.forceRecalculate(level);

        int actualYear =
            TerraTimeManager.getCurrentYear();

        PersistentChunkRefreshIndex
            .advanceRefreshGeneration(level, actualYear);
        PersistentChunkRefreshIndex.beginTimeJumpAudit(
            PersistentChunkRefreshIndex.getGeneration(), actualYear);
        // Discard queued work for the old year before selecting nearest chunks
        // for this new year.
        TerraChunkGenerator.resetRefreshQueuesForTimeJump();
        TerraChunkGenerator.captureTimeJumpBoundaryRing(level);

        // ── QUEUE WATER/VEGETATION/STRUCTURE REFRESH ─────
        // Do not enqueue the unsorted snapshot here. scheduleLoadedChunkRefresh
        // below sorts by player distance and its pass-1 transaction handles
        // water, vegetation, and structures together.
        // ── QUEUE VEGETATION + STRUCTURE REFRESH ─────
        // Pass 1: vegetation (10-64/tick)
        // Pass 2: roads + buildings via
        //         OsmStructureGenerator (2/tick)
        // Client chunk resync after pass 2 placement
        TerraChunkGenerator
            .scheduleLoadedChunkRefresh(level);

        TerraChunkGenerator
            .postJumpRescanCountdown = 200;

        LOGGER.info(
            "TIMEJUMP_DONE actualYear={} newGen={} "
            + "pass1Queued={} rescanIn=200ticks",
            actualYear,
            PersistentChunkRefreshIndex.getGeneration(),
            TerraChunkGenerator.getRefreshQueueSize());

        String fmt =
            TerraTimeManager.formatYear(actualYear);
        String era =
            TerraTimeManager.getEraName(actualYear);
        int chunksQueued =
            TerraChunkGenerator.getRefreshQueueSize();

        src.sendSuccess(
            () -> Component.literal(
                "§6[Terra++]§r Time jumped to §e"
                + fmt + "§r (§b" + era + "§r)\n"
                + "  World day: §7" + worldDay + "§r\n"
                + "  World tick: §7" + newWorldTime
                + "§r\n"
                + "  Refresh generation: §7"
                + PersistentChunkRefreshIndex
                    .getGeneration()
                + "§r\n"
                + "  Refreshing §a" + chunksQueued
                + "§r loaded chunks now...\n"
                + "  Roads + buildings via pass 2\n"
                + "  Client resync after placement\n"
                + "  Semi-loaded rescan in §710s§r\n"
                + "§7Previously visited unloaded chunks"
                + " will refresh when loaded.\n"
                + "§7Structure blocks are preserved."),
            true);

        TerraTimeManager.save();
        return 1;
    }

    private static int markersClear(CommandSourceStack src, int radius) {
        ServerLevel level = getOverworld();
        if (level == null) return reply(src, "§cNo server");
        ChunkPos c = null;
        if (!level.players().isEmpty())
            c = level.players().get(0).chunkPosition();
        int n = ChunkStatusMarkers.clear(level, c, radius);
        return reply(src, "§6[Terra++]§r removed " + n
            + " marker block(s) within " + radius + " chunks.");
    }

    // ── MANUAL STEPPING ───────────────────────────────────────
    private static int reply(CommandSourceStack src, String msg) {
        src.sendSuccess(() -> Component.literal(msg), true);
        LOGGER.info("[jumpstep] {}", msg);
        return 1;
    }

    private static int jumpstepStatus(CommandSourceStack src) {
        ChunkPos t = ManualJumpStep.getTarget();
        String msg = "§6[Terra++]§r jumpstep: "
            + ManualJumpStep.describe()
            + "\n  §7last:§r " + ManualJumpStep.getLastResult()
            + "\n  §7enabled?§r /terra jumpstep on   §8(then: year <y>, pick, "
            + "inspect, clear, place, done)§r";
        return reply(src, msg);
    }

    private static int manualPick(CommandSourceStack src, int radius) {
        ServerLevel level = getOverworld();
        if (level == null) return reply(src, "§cNo server");
        ChunkPos pos = TerraChunkGenerator.manualPick(level, radius);
        if (pos == null)
            return reply(src, "§eNo stale loaded chunk within " + radius
                + " chunks. Move the year first: /terra jumpstep year <y>");
        return reply(src, "§6[Terra++]§r picked " + pos.x + "," + pos.z
            + "\n  " + TerraChunkGenerator.manualInspect(level, pos));
    }

    private static int manualStage(CommandSourceStack src, int stage) {
        ServerLevel level = getOverworld();
        ChunkPos pos = ManualJumpStep.getTarget();
        if (level == null) return reply(src, "§cNo server");
        if (pos == null) return reply(src, "§cNo chunk selected. /terra jumpstep pick");
        if (!ManualJumpStep.isSuspended())
            return reply(src, "§cTurn stepping on first: /terra jumpstep on"
                + "  (otherwise the engine works on the same chunk)");
        String msg = stage == 1
            ? TerraChunkGenerator.manualClear(level, pos)
            : stage == 2
                ? TerraChunkGenerator.manualPlace(level, pos)
                : TerraChunkGenerator.manualDone(level, pos);
        return reply(src, msg);
    }

    /**
     * Move the clock only. Unlike /terra timejump this queues nothing, resets
     * nothing and schedules nothing - the world stays exactly as it is until a
     * stage is asked for by hand.
     */
    private static int manualYear(CommandSourceStack src, int targetYear) {
        ServerLevel level = getOverworld();
        if (level == null) return reply(src, "§cNo server");
        long worldDay = TerraTimeManager.worldDayForYear(targetYear);
        long currentTimeOfDay = level.getDayTime() % 24000L;
        level.setDayTime(worldDay * 24000L + currentTimeOfDay);
        TerraTimeManager.setYear(targetYear, worldDay);
        TerraTimeManager.forceRecalculate(level);
        TerraTimeManager.save();
        int actual = TerraTimeManager.getCurrentYear();
        return reply(src, "§6[Terra++]§r year set to §e" + actual
            + "§r with §7no§r refresh queued. Chunks are now stale on paper only."
            + "\n  next: /terra jumpstep pick   then inspect / clear / place / done");
    }

    // ── UTILITY ───────────────────────────────────────────────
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
}