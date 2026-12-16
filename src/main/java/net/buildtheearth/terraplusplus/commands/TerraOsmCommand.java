package net.buildtheearth.terraplusplus.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import net.buildtheearth.terraplusplus.generator.TerraChunkGenerator;
import net.buildtheearth.terraplusplus.generator.osm.OsmBlockAttributionIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmBlockMappingRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-game OSM Block Inspection, Live Mapping Reload, Sign Labelling, and
 * Targeted Per-Feature Removal command ({@code /terraosm}).
 */
public final class TerraOsmCommand {

    private static final Set<UUID> INSPECT_ENABLED_PLAYERS = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Long> LAST_CLICK_MS = new ConcurrentHashMap<>();

    private TerraOsmCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("terraosm")
            .executes(ctx -> inspectLookTarget(ctx.getSource()))
            .then(Commands.literal("look")
                .executes(ctx -> inspectLookTarget(ctx.getSource())))
            .then(Commands.literal("inspect")
                .executes(ctx -> toggleInspectMode(ctx.getSource())))
            .then(Commands.literal("at")
                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                    .executes(ctx -> inspectAtPos(
                        ctx.getSource(),
                        BlockPosArgument.getLoadedBlockPos(ctx, "pos")))))
            .then(Commands.literal("sign")
                .requires(src -> src.hasPermission(2))
                .executes(ctx -> placeFeatureSign(ctx.getSource())))
            .then(Commands.literal("remove")
                .requires(src -> src.hasPermission(2))
                .then(Commands.argument("osmId", LongArgumentType.longArg(1L))
                    .executes(ctx -> removeFeature(
                        ctx.getSource(),
                        LongArgumentType.getLong(ctx, "osmId"),
                        6))
                    .then(Commands.argument("radiusChunks", IntegerArgumentType.integer(1, 32))
                        .executes(ctx -> removeFeature(
                            ctx.getSource(),
                            LongArgumentType.getLong(ctx, "osmId"),
                            IntegerArgumentType.getInteger(ctx, "radiusChunks"))))))
            .then(Commands.literal("reload")
                .requires(src -> src.hasPermission(2))
                .executes(ctx -> reloadBlockMappings(ctx.getSource())))
        );
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.getLevel().isClientSide()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (!INSPECT_ENABLED_PLAYERS.contains(player.getUUID())) return;
        // Trigger when main hand is empty, compass, or stick so normal building remains easy.
        var held = player.getMainHandItem();
        boolean inspectorTool = held.isEmpty()
            || held.is(net.minecraft.world.item.Items.COMPASS)
            || held.is(net.minecraft.world.item.Items.STICK);
        if (!inspectorTool) return;

        long now = System.currentTimeMillis();
        Long prev = LAST_CLICK_MS.put(player.getUUID(), now);
        if (prev != null && (now - prev) < 150L) return;

        event.setCanceled(true);
        sendAttributionReport(player.createCommandSourceStack(), player.serverLevel(), event.getPos());
    }

    private static int toggleInspectMode(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("Only in-game players can toggle right-click inspect mode."));
            return 0;
        }
        boolean enabled;
        if (INSPECT_ENABLED_PLAYERS.remove(player.getUUID())) {
            enabled = false;
        } else {
            INSPECT_ENABLED_PLAYERS.add(player.getUUID());
            enabled = true;
        }
        source.sendSuccess(() -> Component.literal(
            enabled
                ? "[Terra++ OSM] Right-click inspector ENABLED (right-click any block with an empty hand, stick, or compass)."
                : "[Terra++ OSM] Right-click inspector DISABLED.")
            .withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
        return 1;
    }

    private static BlockPos raycastTargetBlock(ServerPlayer player, double maxDist) {
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F);
        Vec3 end = eye.add(look.scale(maxDist));
        BlockHitResult hit = player.level().clip(new ClipContext(
            eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        if (hit.getType() != HitResult.Type.BLOCK) return null;
        return hit.getBlockPos();
    }

    private static int inspectLookTarget(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("Use /terraosm at <x> <y> <z> from console."));
            return 0;
        }
        BlockPos hit = raycastTargetBlock(player, 24.0);
        if (hit == null) {
            source.sendFailure(Component.literal("[Terra++ OSM] No block in sight within 24 blocks."));
            return 0;
        }
        return sendAttributionReport(source, player.serverLevel(), hit);
    }

    private static int inspectAtPos(CommandSourceStack source, BlockPos pos) {
        return sendAttributionReport(source, source.getLevel(), pos);
    }

    private static int sendAttributionReport(
            CommandSourceStack source, ServerLevel level, BlockPos pos) {
        BlockState currentState = level.getBlockState(pos);
        ResourceLocation blockKey = BuiltInRegistries.BLOCK.getKey(currentState.getBlock());

        double lat = Double.NaN, lon = Double.NaN;
        ChunkGenerator cg = level.getChunkSource().getGenerator();
        TerraChunkGenerator tcg = (cg instanceof TerraChunkGenerator g)
            ? g : TerraChunkGenerator.activeInstance;
        if (tcg != null) {
            try {
                double[] geo = tcg.toGeoPublic(pos.getX(), pos.getZ());
                if (geo != null && Double.isFinite(geo[0]) && Double.isFinite(geo[1])) {
                    lon = geo[0];
                    lat = geo[1];
                }
            } catch (Throwable ignored) {}
        }

        OsmBlockAttributionIndex.ColumnElevation colElev =
            OsmBlockAttributionIndex.lookupElevation(level, pos.getX(), pos.getZ());
        OsmBlockAttributionIndex.LookupResult attr = OsmBlockAttributionIndex.lookup(level, pos);
        String geoText = (Double.isFinite(lat) && Double.isFinite(lon))
            ? String.format(java.util.Locale.ROOT, " (%.6f, %.6f)", lat, lon)
            : "";

        source.sendSuccess(() -> Component.literal(
            "=== Terra++ World & OSM Block Inspector ===").withStyle(ChatFormatting.GOLD), false);
        source.sendSuccess(() -> Component.literal(
            String.format(java.util.Locale.ROOT,
                "Pos: [%d, %d, %d]%s | Block: %s",
                pos.getX(), pos.getY(), pos.getZ(), geoText, blockKey))
            .withStyle(ChatFormatting.GRAY), false);

        if (colElev != null) {
            int dy = colElev.deltaAboveGround(pos.getY());
            String dyDesc = dy == 0 ? "at ground surface"
                : (dy > 0 ? ("+" + dy + " above ground") : (dy + " below ground"));
            String waterDesc = colElev.hasWater() ? (" | Water Y: " + colElev.waterY()) : "";
            String elevLine = String.format(java.util.Locale.ROOT,
                "Elevation: %.2f m | Ground Y: %d%s | Block Y: %d (%s)",
                colElev.elevationMeters(), colElev.groundY(), waterDesc, pos.getY(), dyDesc);
            source.sendSuccess(() -> Component.literal(elevLine).withStyle(ChatFormatting.AQUA), false);
        }

        if (attr == null) {
            source.sendSuccess(() -> Component.literal(
                "Structure Attribution: None (natural terrain/geology or player-built block).")
                .withStyle(ChatFormatting.YELLOW), false);
            return 1;
        }

        OsmBlockAttributionIndex.FeatureRecord f = attr.feature();
        String elemType = (f.osmElementType() == null || f.osmElementType().isBlank()) ? "way" : f.osmElementType();
        String elemPath = elemType + "/" + Math.abs(f.osmId());
        String osmUrl = f.osmUrl();
        MutableComponent idLine;
        if (osmUrl != null) {
            idLine = Component.literal("OSM Feature: ")
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(elemType + "/" + f.osmId())
                    .withStyle(style -> style
                        .withColor(ChatFormatting.GREEN)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, osmUrl))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            Component.literal("Open " + osmUrl)))))
                .append(Component.literal(" "))
                .append(Component.literal("[Copy ID]")
                    .withStyle(style -> style
                        .withColor(ChatFormatting.DARK_AQUA)
                        .withClickEvent(new ClickEvent(
                            ClickEvent.Action.COPY_TO_CLIPBOARD, Long.toString(f.osmId())))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            Component.literal("Copy " + f.osmId())))));
        } else {
            idLine = Component.literal("Gap-Fill Source: ")
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(elemPath)
                    .withStyle(ChatFormatting.GREEN));
        }
        if (attr.vertexNodeId() > 0L && attr.vertexNodeId() != f.osmId()) {
            String nodeUrl = "https://www.openstreetmap.org/node/" + attr.vertexNodeId();
            idLine.append(Component.literal(" | Vertex: ").withStyle(ChatFormatting.AQUA))
                .append(Component.literal("node/" + attr.vertexNodeId())
                    .withStyle(style -> style
                        .withColor(ChatFormatting.LIGHT_PURPLE)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, nodeUrl))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            Component.literal("Open " + nodeUrl)))));
        }
        source.sendSuccess(() -> idLine, false);

        String title = String.format(java.util.Locale.ROOT,
            "Category: %s%s%s",
            f.structureType(),
            f.subType().isEmpty() ? "" : (" / " + f.subType()),
            f.name().isEmpty() ? "" : (" — \"" + f.name() + "\""));
        source.sendSuccess(() -> Component.literal(title).withStyle(ChatFormatting.WHITE), false);

        boolean modified = attr.modifiedByPlayer();
        if (modified) {
            BlockState orig = Block.stateById(attr.placedStateId());
            ResourceLocation origKey = BuiltInRegistries.BLOCK.getKey(orig.getBlock());
            source.sendSuccess(() -> Component.literal(
                "Status: MODIFIED by player (originally generated as " + origKey + ")")
                .withStyle(ChatFormatting.LIGHT_PURPLE), false);
        } else {
            source.sendSuccess(() -> Component.literal(
                "Status: Original generated OSM block")
                .withStyle(ChatFormatting.DARK_GREEN), false);
        }

        if (!f.tags().isEmpty()) {
            StringBuilder sb = new StringBuilder("OSM Tags: ");
            int count = 0;
            for (Map.Entry<String, String> e : f.tags().entrySet()) {
                if (count > 0) sb.append(", ");
                sb.append(e.getKey()).append('=').append(e.getValue());
                if (++count >= 12) {
                    if (f.tags().size() > count) {
                        sb.append(" (+").append(f.tags().size() - count).append(" more)");
                    }
                    break;
                }
            }
            String tagLine = sb.toString();
            source.sendSuccess(() -> Component.literal(tagLine).withStyle(ChatFormatting.GRAY), false);
        }
        return 1;
    }

    private static int placeFeatureSign(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("Only in-game players can place an OSM feature sign."));
            return 0;
        }
        ServerLevel level = player.serverLevel();
        BlockPos hit = raycastTargetBlock(player, 24.0);
        if (hit == null) {
            source.sendFailure(Component.literal("[Terra++ OSM] Look at an OSM-generated block within 24m."));
            return 0;
        }
        OsmBlockAttributionIndex.LookupResult attr = OsmBlockAttributionIndex.lookup(level, hit);
        if (attr == null) {
            source.sendFailure(Component.literal("[Terra++ OSM] Target block has no OSM attribution."));
            return 0;
        }
        BlockPos signPos = hit.above();
        if (!level.getBlockState(signPos).isAir()) {
            source.sendFailure(Component.literal("[Terra++ OSM] Space above target block is not air."));
            return 0;
        }
        int rot = net.minecraft.util.Mth.floor((double) ((180.0F + player.getYRot()) * 16.0F / 360.0F) + 0.5D) & 15;
        BlockState signState = Blocks.OAK_SIGN.defaultBlockState().setValue(StandingSignBlock.ROTATION, rot);
        level.setBlock(signPos, signState, 3);
        BlockEntity be = level.getBlockEntity(signPos);
        OsmBlockAttributionIndex.FeatureRecord f = attr.feature();
        String elemPath = ((f.osmElementType() == null || f.osmElementType().isBlank())
            ? "way" : f.osmElementType()) + "/" + f.osmId();
        if (be instanceof SignBlockEntity sign) {
            String l0 = f.name().isEmpty() ? f.structureType() : truncateSignLine(f.name());
            String l1 = truncateSignLine(f.subType().isEmpty() ? f.structureType() : f.subType());
            String l2 = truncateSignLine(elemPath);
            String l3 = truncateSignLine(f.tags().getOrDefault("addr:housenumber",
                f.tags().getOrDefault("ref", "")));
            SignText text = sign.getFrontText()
                .setMessage(0, Component.literal(l0))
                .setMessage(1, Component.literal(l1))
                .setMessage(2, Component.literal(l2))
                .setMessage(3, Component.literal(l3));
            sign.setText(text, true);
            sign.setChanged();
        }
        source.sendSuccess(() -> Component.literal(
            "[Terra++ OSM] Placed info sign for " + elemPath + " at "
                + signPos.getX() + ", " + signPos.getY() + ", " + signPos.getZ() + ".")
            .withStyle(ChatFormatting.GREEN), true);
        return 1;
    }

    private static String truncateSignLine(String s) {
        if (s == null) return "";
        return s.length() <= 15 ? s : s.substring(0, 15);
    }

    private static int removeFeature(CommandSourceStack source, long osmId, int radiusChunks) {
        ServerLevel level = source.getLevel();
        BlockPos origin = BlockPos.containing(source.getPosition());
        int removed = OsmBlockAttributionIndex.removeFeatureBlocks(
            level, osmId, origin, radiusChunks);
        OsmBlockAttributionIndex.flushAll();
        source.sendSuccess(() -> Component.literal(
            String.format(java.util.Locale.ROOT,
                "[Terra++ OSM] Removed %d unmodified generated block(s) for OSM ID %d within %d chunk radius (player-modified blocks preserved).",
                removed, osmId, radiusChunks))
            .withStyle(removed > 0 ? ChatFormatting.GREEN : ChatFormatting.YELLOW), true);
        return removed;
    }

    private static int reloadBlockMappings(CommandSourceStack source) {
        OsmBlockMappingRegistry.reload();
        int tags = OsmBlockMappingRegistry.getTagRules().size();
        int nodes = OsmBlockMappingRegistry.getNodeRules().size();
        String path = String.valueOf(OsmBlockMappingRegistry.getActiveConfigPath());
        source.sendSuccess(() -> Component.literal(
            String.format(java.util.Locale.ROOT,
                "[Terra++ OSM] Reloaded block mappings (%d tag rules, %d node prefabs) from %s",
                tags, nodes, path))
            .withStyle(ChatFormatting.GREEN), true);
        return 1;
    }
}
