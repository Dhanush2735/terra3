package net.buildtheearth.terraplusplus.generator.osm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Data-driven OSM Tag &amp; Node -&gt; Minecraft {@link BlockState} mapping engine.
 *
 * <p>Loads user-customizable rules from {@code config/terraplusplus-osm-blocks.json}
 * (auto-generating a documented default file when absent) and supports live reload via
 * {@code /terraosm reload} without restarting the game or recompiling Java.
 */
public final class OsmBlockMappingRegistry {
    private static final Logger LOGGER = LogManager.getLogger("Terra++OsmBlocks");
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static final String ROLE_ROAD_SURFACE = "road_surface";
    public static final String ROLE_FOOTWAY_SURFACE = "footway_surface";
    public static final String ROLE_BUILDING_WALL = "building_wall";
    public static final String ROLE_BUILDING_ROOF = "building_roof";
    public static final String ROLE_BUILDING_FLOOR = "building_floor";
    public static final String ROLE_BUILDING_FOUNDATION = "building_foundation";
    public static final String ROLE_TUNNEL_WALL = "tunnel_wall";
    public static final String ROLE_TUNNEL_FLOOR = "tunnel_floor";

    public static final int CURRENT_CONFIG_VERSION = 4;

    public record TagBlockRule(
            String role,
            Map<String, String> matchTags,
            String blockSpec,
            BlockState resolvedState,
            boolean respectBuildingColour) {
        public TagBlockRule(
                String role,
                Map<String, String> matchTags,
                String blockSpec,
                BlockState resolvedState) {
            this(role, matchTags, blockSpec, resolvedState, false);
        }

        public boolean matches(String queryRole, Map<String, String> tags) {
            if (resolvedState == null || tags == null || tags.isEmpty()) return false;
            if (!"*".equals(role) && !role.equalsIgnoreCase(queryRole)) return false;
            if (respectBuildingColour && hasExplicitBuildingColour(tags)) return false;
            return matchesTagMap(matchTags, tags);
        }
    }

    public record NodePrefabRule(
            String subType,
            Map<String, String> matchTags,
            List<String> blockSpecs,
            List<BlockState> verticalStates,
            boolean allowOnRailway,
            boolean avoidRoadCarriageway,
            boolean snapToRoadsideCurb,
            boolean autoOrientToWay,
            BlockState groundPadState) {
        public NodePrefabRule(
                String subType,
                Map<String, String> matchTags,
                List<String> blockSpecs,
                List<BlockState> verticalStates,
                boolean allowOnRailway,
                boolean avoidRoadCarriageway,
                boolean snapToRoadsideCurb,
                boolean autoOrientToWay) {
            this(subType, matchTags, blockSpecs, verticalStates,
                allowOnRailway, avoidRoadCarriageway, snapToRoadsideCurb, autoOrientToWay, null);
        }
        public NodePrefabRule(
                String subType,
                Map<String, String> matchTags,
                List<String> blockSpecs,
                List<BlockState> verticalStates,
                boolean allowOnRailway,
                boolean avoidRoadCarriageway) {
            this(subType, matchTags, blockSpecs, verticalStates,
                allowOnRailway, avoidRoadCarriageway,
                "traffic_signals".equalsIgnoreCase(subType),
                "bench".equalsIgnoreCase(subType),
                null);
        }

        public boolean matches(Map<String, String> tags) {
            if (verticalStates == null || verticalStates.isEmpty() || tags == null || tags.isEmpty()) {
                return false;
            }
            return matchesTagMap(matchTags, tags);
        }
    }

    private static boolean hasExplicitBuildingColour(Map<String, String> tags) {
        String c = tags.get("building:colour");
        if (c == null || c.isBlank()) c = tags.get("building:color");
        if (c == null || c.isBlank()) c = tags.get("colour");
        return c != null && !c.isBlank();
    }

    private static volatile boolean initialized = false;
    private static volatile Path activeConfigPath;
    private static volatile List<TagBlockRule> tagRules = List.of();
    private static volatile List<NodePrefabRule> nodeRules = List.of();

    private OsmBlockMappingRegistry() {}

    public static void ensureLoaded() {
        if (initialized) return;
        synchronized (OsmBlockMappingRegistry.class) {
            if (initialized) return;
            reload();
        }
    }

    public static synchronized int reload() {
        Path cfg = resolveConfigPath();
        activeConfigPath = cfg;
        try {
            if (cfg != null) {
                if (!Files.exists(cfg)) {
                    Files.createDirectories(cfg.getParent());
                    Files.writeString(cfg, defaultConfigJson(), StandardCharsets.UTF_8);
                    LOGGER.info("Created default OSM block mapping config at {}", cfg);
                }
                String json = Files.readString(cfg, StandardCharsets.UTF_8);
                String migrated = upgradeLegacyConfigIfNeeded(json);
                if (migrated != null) {
                    json = migrated;
                    Files.writeString(cfg, json, StandardCharsets.UTF_8);
                    LOGGER.info("Upgraded OSM block mapping config at {} to version {}",
                        cfg, CURRENT_CONFIG_VERSION);
                }
                loadFromJsonString(json);
            } else {
                loadFromJsonString(defaultConfigJson());
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading {}, falling back to built-in OSM block mappings: {}",
                cfg, e.getMessage());
            loadFromJsonString(defaultConfigJson());
        }
        initialized = true;
        return tagRules.size() + nodeRules.size();
    }

    private static String upgradeLegacyConfigIfNeeded(String json) {
        try {
            JsonObject userRoot = JsonParser.parseString(json).getAsJsonObject();
            int ver = userRoot.has("configVersion") ? userRoot.get("configVersion").getAsInt() : 1;
            if (ver >= CURRENT_CONFIG_VERSION) return null;

            JsonObject defRoot = JsonParser.parseString(defaultConfigJson()).getAsJsonObject();
            userRoot.addProperty("configVersion", CURRENT_CONFIG_VERSION);

            JsonArray userTags = userRoot.has("tagBlockOverrides") && userRoot.get("tagBlockOverrides").isJsonArray()
                ? userRoot.getAsJsonArray("tagBlockOverrides")
                : new JsonArray();
            for (JsonElement defEl : defRoot.getAsJsonArray("tagBlockOverrides")) {
                JsonObject defObj = defEl.getAsJsonObject();
                String defRole = defObj.get("role").getAsString();
                String defMatchStr = defObj.get("match").toString();
                boolean exists = false;
                for (JsonElement uEl : userTags) {
                    if (!uEl.isJsonObject()) continue;
                    JsonObject uObj = uEl.getAsJsonObject();
                    if (uObj.has("role") && uObj.has("match")
                            && defRole.equalsIgnoreCase(uObj.get("role").getAsString())
                            && defMatchStr.equals(uObj.get("match").toString())) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) {
                    userTags.add(defObj);
                }
            }
            userRoot.add("tagBlockOverrides", userTags);

            JsonArray userNodes = userRoot.has("nodePrefabs") && userRoot.get("nodePrefabs").isJsonArray()
                ? userRoot.getAsJsonArray("nodePrefabs")
                : new JsonArray();
            for (JsonElement defEl : defRoot.getAsJsonArray("nodePrefabs")) {
                JsonObject defObj = defEl.getAsJsonObject();
                String defId = defObj.get("id").getAsString();
                JsonObject found = null;
                for (JsonElement uEl : userNodes) {
                    if (!uEl.isJsonObject()) continue;
                    JsonObject uObj = uEl.getAsJsonObject();
                    String uid = uObj.has("id") ? uObj.get("id").getAsString()
                        : (uObj.has("subType") ? uObj.get("subType").getAsString() : "");
                    if (defId.equalsIgnoreCase(uid)) {
                        found = uObj;
                        break;
                    }
                }
                if (found == null) {
                    userNodes.add(defObj);
                } else {
                    if (!found.has("snapToRoadsideCurb") && defObj.has("snapToRoadsideCurb")) {
                        found.addProperty("snapToRoadsideCurb", defObj.get("snapToRoadsideCurb").getAsBoolean());
                    }
                    if (!found.has("autoOrientToWay") && defObj.has("autoOrientToWay")) {
                        found.addProperty("autoOrientToWay", defObj.get("autoOrientToWay").getAsBoolean());
                    }
                    if ("drinking_water".equalsIgnoreCase(defId) && found.has("match") && found.get("match").isJsonObject()) {
                        JsonObject m = found.getAsJsonObject("match");
                        if (m.has("amenity") && "drinking_water|fountain".equalsIgnoreCase(m.get("amenity").getAsString())) {
                            m.addProperty("amenity", "drinking_water");
                        }
                    }
                }
            }
            userRoot.add("nodePrefabs", userNodes);
            return PRETTY_GSON.toJson(userRoot);
        } catch (Exception e) {
            return null;
        }
    }

    public static synchronized void loadFromJsonString(String json) {
        List<TagBlockRule> parsedTagRules = new ArrayList<>();
        List<NodePrefabRule> parsedNodeRules = new ArrayList<>();
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            if (root.has("tagBlockOverrides") && root.get("tagBlockOverrides").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("tagBlockOverrides")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    String role = obj.has("role") ? obj.get("role").getAsString().trim() : "*";
                    String blockSpec = obj.has("block") ? obj.get("block").getAsString().trim() : "";
                    boolean respectColour = obj.has("respectBuildingColour")
                        && obj.get("respectBuildingColour").getAsBoolean();
                    Map<String, String> match = readStringMap(obj.getAsJsonObject("match"));
                    if (match.isEmpty() || blockSpec.isEmpty()) continue;
                    BlockState st = parseBlockState(blockSpec);
                    if (st != null) {
                        parsedTagRules.add(new TagBlockRule(role, match, blockSpec, st, respectColour));
                    }
                }
            }
            if (root.has("nodePrefabs") && root.get("nodePrefabs").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("nodePrefabs")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    String subType = obj.has("id") ? obj.get("id").getAsString().trim()
                        : (obj.has("subType") ? obj.get("subType").getAsString().trim() : "feature");
                    Map<String, String> match = readStringMap(obj.getAsJsonObject("match"));
                    if (match.isEmpty() || !obj.has("blocks") || !obj.get("blocks").isJsonArray()) continue;
                    List<String> specs = new ArrayList<>();
                    List<BlockState> states = new ArrayList<>();
                    for (JsonElement bEl : obj.getAsJsonArray("blocks")) {
                        String spec = bEl.getAsString().trim();
                        BlockState st = parseBlockState(spec);
                        if (st != null) {
                            specs.add(spec);
                            states.add(st);
                        }
                    }
                    if (!states.isEmpty()) {
                        boolean allowRail = obj.has("allowOnRailway") && obj.get("allowOnRailway").getAsBoolean();
                        boolean avoidRoad = !obj.has("avoidRoadCarriageway")
                            || obj.get("avoidRoadCarriageway").getAsBoolean();
                        boolean snapCurb = obj.has("snapToRoadsideCurb")
                            ? obj.get("snapToRoadsideCurb").getAsBoolean()
                            : "traffic_signals".equalsIgnoreCase(subType);
                        boolean autoOrient = obj.has("autoOrientToWay")
                            ? obj.get("autoOrientToWay").getAsBoolean()
                            : "bench".equalsIgnoreCase(subType);
                        BlockState groundPad = obj.has("groundBlock")
                            ? parseBlockState(obj.get("groundBlock").getAsString().trim())
                            : ("rail_switch".equalsIgnoreCase(subType)
                                ? Blocks.POLISHED_ANDESITE.defaultBlockState() : null);
                        parsedNodeRules.add(new NodePrefabRule(
                            subType, match, List.copyOf(specs), List.copyOf(states),
                            allowRail, avoidRoad, snapCurb, autoOrient, groundPad));
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Error parsing OSM block mapping JSON: {}", e.getMessage());
        }
        tagRules = Collections.unmodifiableList(parsedTagRules);
        nodeRules = Collections.unmodifiableList(parsedNodeRules);
        initialized = true;
    }

    public static BlockState resolveTagOverride(String role, Map<String, String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) return null;
        ensureLoaded();
        for (TagBlockRule rule : tagRules) {
            if (rule.matches(role, rawTags)) {
                return rule.resolvedState();
            }
        }
        return null;
    }

    public static NodePrefabRule resolveNodePrefab(Map<String, String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) return null;
        ensureLoaded();
        for (NodePrefabRule rule : nodeRules) {
            if (rule.matches(rawTags)) {
                return rule;
            }
        }
        return null;
    }

    public static List<TagBlockRule> getTagRules() {
        ensureLoaded();
        return tagRules;
    }

    public static List<NodePrefabRule> getNodeRules() {
        ensureLoaded();
        return nodeRules;
    }

    public static Path getActiveConfigPath() {
        ensureLoaded();
        return activeConfigPath;
    }

    private static boolean matchesTagMap(Map<String, String> criteria, Map<String, String> actualTags) {
        for (Map.Entry<String, String> e : criteria.entrySet()) {
            String key = e.getKey();
            String expected = e.getValue();
            String actual = actualTags.get(key);
            if (actual == null) return false;
            String normActual = actual.trim().toLowerCase(Locale.ROOT);
            if ("*".equals(expected)) {
                if (normActual.isEmpty() || "no".equals(normActual) || "none".equals(normActual)) {
                    return false;
                }
                continue;
            }
            boolean any = false;
            for (String alt : expected.split("\\|")) {
                if (normActual.equals(alt.trim().toLowerCase(Locale.ROOT))) {
                    any = true;
                    break;
                }
            }
            if (!any) return false;
        }
        return true;
    }

    private static Map<String, String> readStringMap(JsonObject obj) {
        if (obj == null) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                out.put(entry.getKey().trim(), entry.getValue().getAsString().trim());
            }
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * Parses {@code "namespace:block_id"} or {@code "namespace:block_id[prop1=val1,prop2=val2]"}
     * into a live {@link BlockState}, returning {@code null} if the block is not registered.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static BlockState parseBlockState(String spec) {
        if (spec == null || spec.isBlank()) return null;
        String trimmed = spec.trim();
        String idPart = trimmed;
        String propsPart = null;
        int bracket = trimmed.indexOf('[');
        if (bracket >= 0 && trimmed.endsWith("]")) {
            idPart = trimmed.substring(0, bracket).trim();
            propsPart = trimmed.substring(bracket + 1, trimmed.length() - 1).trim();
        }
        if (!idPart.contains(":")) {
            idPart = "minecraft:" + idPart;
        }
        ResourceLocation rl = ResourceLocation.tryParse(idPart.toLowerCase(Locale.ROOT));
        if (rl == null) return null;
        Optional<Block> opt = BuiltInRegistries.BLOCK.getOptional(rl);
        if (opt.isEmpty()) return null;
        Block block = opt.get();
        if (block == Blocks.AIR && !"minecraft:air".equals(rl.toString())) return null;
        BlockState state = block.defaultBlockState();
        if (propsPart != null && !propsPart.isEmpty()) {
            for (String pair : propsPart.split(",")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String pName = pair.substring(0, eq).trim();
                String pVal = pair.substring(eq + 1).trim();
                Property prop = block.getStateDefinition().getProperty(pName);
                if (prop != null) {
                    Optional parsed = prop.getValue(pVal);
                    if (parsed.isPresent()) {
                        state = state.setValue(prop, (Comparable) parsed.get());
                    }
                }
            }
        }
        return state;
    }

    private static Path resolveConfigPath() {
        try {
            Path cfgDir = net.minecraftforge.fml.loading.FMLPaths.CONFIGDIR.get();
            if (cfgDir != null) {
                return cfgDir.resolve("terraplusplus-osm-blocks.json").toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {}
        try {
            Path gameDir = net.minecraftforge.fml.loading.FMLPaths.GAMEDIR.get();
            if (gameDir != null) {
                return gameDir.resolve("config").resolve("terraplusplus-osm-blocks.json").toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {}
        return Paths.get(System.getProperty("user.dir", "."), "config", "terraplusplus-osm-blocks.json")
            .toAbsolutePath().normalize();
    }

    private static String defaultConfigJson() {
        JsonObject root = new JsonObject();
        root.addProperty("_comment",
            "Terra++ OSM Tag & Node -> Minecraft Block rules. Edit freely and run '/terraosm reload' in-game.");
        root.addProperty("configVersion", CURRENT_CONFIG_VERSION);

        JsonArray tagArr = new JsonArray();
        // Road surfaces
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "sett|granite_sett"), "minecraft:deepslate_tiles", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "cobblestone|unhewn_cobblestone"), "minecraft:cobblestone", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "bricks|brick|brick_weave"), "minecraft:bricks", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "paving_stones|slabs"), "minecraft:stone_bricks", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "concrete|concrete:plates|concrete:lanes"), "minecraft:light_gray_concrete", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "compacted|fine_gravel|pebblestone|gravel"), "minecraft:gravel", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "dirt|earth|ground|unpaved|mud"), "minecraft:coarse_dirt", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "wood"), "minecraft:spruce_planks", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "red_asphalt|tartan|clay"), "minecraft:red_terracotta", false);
        addTagRule(tagArr, ROLE_ROAD_SURFACE, Map.of("surface", "sand"), "minecraft:sand", false);

        // Footway & plaza surfaces
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("tactile_paving", "yes"), "minecraft:yellow_concrete", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "sett|granite_sett"), "minecraft:deepslate_tiles", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "cobblestone|unhewn_cobblestone"), "minecraft:cobblestone", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "bricks|brick|brick_weave"), "minecraft:bricks", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "paving_stones|slabs"), "minecraft:stone_bricks", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "concrete"), "minecraft:light_gray_concrete", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "gravel|fine_gravel|compacted|pebblestone"), "minecraft:gravel", false);
        addTagRule(tagArr, ROLE_FOOTWAY_SURFACE, Map.of("surface", "wood"), "minecraft:spruce_planks", false);

        // Building walls
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "sandstone|limestone"), "minecraft:smooth_sandstone", false);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "red_sandstone"), "minecraft:smooth_red_sandstone", false);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "marble"), "minecraft:quartz_block", false);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "granite"), "minecraft:polished_granite", false);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "mud|adobe|rammed_earth"), "minecraft:mud_bricks", false);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "glass|mirror"), "minecraft:light_blue_stained_glass", false);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "brick|bricks"), "minecraft:bricks", true);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "stone"), "minecraft:stone_bricks", true);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "plaster|stucco|render"), "minecraft:calcite", true);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "wood|timber_framing"), "minecraft:oak_planks", true);
        addTagRule(tagArr, ROLE_BUILDING_WALL, Map.of("building:material", "metal|steel"), "minecraft:iron_block", true);

        // Building roofs
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "copper"), "minecraft:oxidized_copper", false);
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "glass"), "minecraft:glass", false);
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "slate"), "minecraft:deepslate_tiles", false);
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "roof_tiles|tiles|terracotta|clay_tiles"), "minecraft:bricks", false);
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "metal|zinc|lead|tin|steel|aluminium"), "minecraft:polished_andesite", false);
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "wood|wood_shingles"), "minecraft:spruce_planks", false);
        addTagRule(tagArr, ROLE_BUILDING_ROOF, Map.of("roof:material", "thatch|grass"), "minecraft:hay_block", false);

        // Tunnel linings
        addTagRule(tagArr, ROLE_TUNNEL_WALL, Map.of("material", "brick|bricks"), "minecraft:bricks", false);
        root.add("tagBlockOverrides", tagArr);

        JsonArray nodeArr = new JsonArray();
        addNodeRule(nodeArr, "traffic_signals", Map.of("highway", "traffic_signals"),
            List.of("minecraft:polished_blackstone_wall", "minecraft:iron_bars", "minecraft:redstone_lamp"),
            false, true, true, false);
        addNodeRule(nodeArr, "bench", Map.of("amenity", "bench"),
            List.of("minecraft:spruce_stairs[facing=north,half=bottom]"),
            false, true, false, true);
        addNodeRule(nodeArr, "waste_basket", Map.of("amenity", "waste_basket|recycling"),
            List.of("minecraft:cauldron"),
            false, true, false, false);
        addNodeRule(nodeArr, "drinking_water", Map.of("amenity", "drinking_water"),
            List.of("minecraft:polished_andesite", "minecraft:water_cauldron[level=3]"),
            false, true, false, false);
        addNodeRule(nodeArr, "bollard", Map.of("barrier", "bollard|cycle_barrier"),
            List.of("minecraft:polished_blackstone_wall"),
            false, true, false, false);
        addNodeRule(nodeArr, "buffer_stop", Map.of("railway", "buffer_stop"),
            List.of("minecraft:chiseled_stone_bricks", "minecraft:red_concrete"),
            true, false, false, false);
        addNodeRule(nodeArr, "rail_switch", Map.of("railway", "switch"),
            List.of("minecraft:lever[face=floor,facing=north]"),
            true, false, false, true);
        addNodeRule(nodeArr, "subway_entrance_marker", Map.of("railway", "subway_entrance"),
            List.of("minecraft:polished_deepslate_wall", "minecraft:sea_lantern"),
            false, true, false, false);
        addNodeRule(nodeArr, "bus_stop", Map.of("highway", "bus_stop"),
            List.of("minecraft:iron_bars", "minecraft:iron_bars", "minecraft:blue_concrete"),
            false, true, true, false);
        addNodeRule(nodeArr, "post_box", Map.of("amenity", "post_box"),
            List.of("minecraft:red_concrete"),
            false, true, false, false);
        addNodeRule(nodeArr, "picnic_table", Map.of("leisure", "picnic_table"),
            List.of("minecraft:oak_fence", "minecraft:oak_pressure_plate"),
            false, true, false, false);
        addNodeRule(nodeArr, "bicycle_parking", Map.of("amenity", "bicycle_parking"),
            List.of("minecraft:iron_bars"),
            false, true, false, false);
        addNodeRule(nodeArr, "charging_station", Map.of("amenity", "charging_station"),
            List.of("minecraft:polished_deepslate", "minecraft:sea_lantern"),
            false, true, true, false);
        addNodeRule(nodeArr, "gate", Map.of("barrier", "gate|lift_gate"),
            List.of("minecraft:oak_fence_gate[facing=north,open=true]"),
            false, false, false, true);
        root.add("nodePrefabs", nodeArr);

        return PRETTY_GSON.toJson(root);
    }

    private static void addTagRule(
            JsonArray arr, String role, Map<String, String> match, String block, boolean respectBuildingColour) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        JsonObject m = new JsonObject();
        match.forEach(m::addProperty);
        o.add("match", m);
        o.addProperty("block", block);
        if (respectBuildingColour) {
            o.addProperty("respectBuildingColour", true);
        }
        arr.add(o);
    }

    private static void addNodeRule(
            JsonArray arr, String id, Map<String, String> match, List<String> blocks,
            boolean allowOnRailway, boolean avoidRoadCarriageway,
            boolean snapToRoadsideCurb, boolean autoOrientToWay) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        JsonObject m = new JsonObject();
        match.forEach(m::addProperty);
        o.add("match", m);
        JsonArray b = new JsonArray();
        blocks.forEach(b::add);
        o.add("blocks", b);
        o.addProperty("allowOnRailway", allowOnRailway);
        o.addProperty("avoidRoadCarriageway", avoidRoadCarriageway);
        if (snapToRoadsideCurb) {
            o.addProperty("snapToRoadsideCurb", true);
        }
        if (autoOrientToWay) {
            o.addProperty("autoOrientToWay", true);
        }
        arr.add(o);
    }
}
