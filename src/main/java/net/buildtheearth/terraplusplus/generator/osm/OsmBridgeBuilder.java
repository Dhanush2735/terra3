package net.buildtheearth.terraplusplus.generator.osm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.TerraDensityFunctions;
import net.buildtheearth.terraplusplus.generator.historical.TerraTimeManager;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.BridgeStructure;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmNode;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChainBlock;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.RailBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.block.state.properties.WallSide;

/**
 * Builds the bridges of a chunk from the map.
 *
 * <ul>
 *   <li>One deck line per bridge: a string laid over the ground from end to end, raised until there are
 *       {@value #STEP} blocks per {@code layer} (then {@code level}) above whatever passes below.</li>
 *   <li>Ramps climb inside the bridge as far as nothing passes below, the rest climbs on the streets and
 *       tracks that lead up to it. Where stairs lead up, the bridge keeps its full height.</li>
 *   <li>Ways side by side share one deck and one row of piers. Railings stand only on the outer edge.</li>
 *   <li>Piers stand where the map has a {@code bridge:support}, else at even distances, and keep clear of
 *       streets, tracks and lower bridges.</li>
 *   <li>The structure comes from {@code bridge:structure}, {@code bridge} and {@code bridge:movable}, on
 *       the way or on the {@code man_made=bridge} outline around it, in the look of the owner's sample
 *       bridges ({@link BridgeGeometryTest}).</li>
 * </ul>
 *
 * Every height and position depends on the map and the ground alone, never on the chunk that asks, so
 * chunks fit together in whatever order they are built.
 */
final class OsmBridgeBuilder {

    /** Blocks per layer. */
    static final int STEP = 8;
    /** A deck this close to the ground stands on solid fill, and nothing passes below it. */
    static final int LOW = 5;
    /** Subtype of a mapped {@code bridge:support}. */
    static final String SUPPORT = "bridge_support";

    private static final double EDGE = 0.9, GAP = 5.0, OUTER = 2.7, REACH = 6.5, EPS = 2e-6;
    /** Ramps in blocks per metre: gentlest on a bridge, on a street, on a track. */
    private static final double RAMP = 1 / 8.0, STREET = 1 / 4.0, TRACK = 1 / 8.0;
    /** How far a ramp may reach on a bridge and on the ground. */
    private static final double RAMP_ROOM = 120.0, GROUND_ROOM = 64.0;
    private static final double SAMPLE = 4.0, PIN = 480.0, WINDOW = 400.0, MARKS = 150.0, LEVEL = 12.0;

    /** What the street generator knows about ways: widths and surfaces must match those on the ground. */
    interface Ways {
        double halfWidth(OsmStructure s);
        BlockState surface(OsmStructure s);
        boolean pavement(OsmStructure s);
        /** Paint at this distance from the middle of the road, or null. */
        BlockState marking(OsmStructure s, double dist, double halfWidth);
        /** One step of a flight of stairs that rises in this direction, or its flat block for null. */
        BlockState step(OsmStructure s, Direction up);
        /** The block for the way's colour tag, or null. */
        BlockState paint(OsmStructure s);
    }

    /** One column of blocks. */
    interface Column {
        void set(int y, BlockState state, OsmStructure owner);
        BlockState get(int y);
        int minY();
        int maxY();
    }

    private final OsmStructureIndex index;
    private final TerraDensityFunctions tdf;
    private final TerraWorldConfig config;
    private final Ways ways;
    /** Plans, joints and links, each worked out once for the whole world. */
    private final Map<Object, Object> plans = new ConcurrentHashMap<>(), jointBase = new ConcurrentHashMap<>(), jointRaise = new ConcurrentHashMap<>(), links = new ConcurrentHashMap<>();
    private final Map<String, Long> cold = new ConcurrentHashMap<>();
    /** Set while something is worked out without a map tile that is not there yet: then it is kept for this chunk only. */
    private final ThreadLocal<Boolean> missing = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<Map<Object, Map<Object, Object>>> rough = ThreadLocal.withInitial(IdentityHashMap::new);
    private final ThreadLocal<int[]> depth = ThreadLocal.withInitial(() -> new int[1]);

    OsmBridgeBuilder(OsmStructureIndex index, TerraDensityFunctions tdf, TerraWorldConfig config, Ways ways) {
        this.index = index;
        this.tdf = tdf;
        this.config = config;
        this.ways = ways;
    }

    /**
     * Looks a result up or works it out. A complete one is kept in its store for every chunk. One that lacks a map tile
     * is good for the chunk at hand and made again for the next, and so is everything that builds on it.
     */
    @SuppressWarnings("unchecked")
    private <T> T memo(Map<Object, Object> store, Object key, Supplier<T> make) {
        Object v = store.get(key);
        if (v != null) return (T) v;
        Map<Object, Object> here = rough.get().computeIfAbsent(store, q -> new HashMap<>());
        v = here.get(key);
        if (v != null) {
            missing.set(true);
            return (T) v;
        }
        boolean before = missing.get();
        missing.set(false);
        boolean whole;
        T got;
        try {
            got = make.get();
            whole = !missing.get();
        } finally {
            missing.set(before || missing.get());
        }
        (whole ? store : here).put(key, got);
        return got;
    }

    // ================================================================
    // GEOMETRY
    // ================================================================

    /** A way in metres, measured from its own first node, so every chunk gets the same stations. */
    private static final class Line {
        final OsmNode[] nodes;
        final double lat0, lon0, mLon, len;
        final double[] x, z, cum;

        Line(OsmNode[] nodes) {
            this.nodes = nodes;
            lat0 = nodes[0].lat;
            lon0 = nodes[0].lon;
            mLon = 111320.0 * Math.cos(Math.toRadians(lat0));
            x = new double[nodes.length];
            z = new double[nodes.length];
            cum = new double[nodes.length];
            for (int i = 0; i < nodes.length; i++) {
                x[i] = (nodes[i].lon - lon0) * mLon;
                z[i] = (nodes[i].lat - lat0) * 111320.0;
                if (i > 0) cum[i] = cum[i - 1] + Math.hypot(x[i] - x[i - 1], z[i] - z[i - 1]);
            }
            len = cum[nodes.length - 1];
        }

        /** 0 distance, 1 station, 2 signed offset (left positive), 3 metres behind an end (negative: before the start), 4 segment, 5 part of it. */
        double[] project(double lat, double lon) {
            double px = (lon - lon0) * mLon, pz = (lat - lat0) * 111320.0;
            double best = Double.MAX_VALUE, s = 0, off = 0, behind = 0, part = 0;
            int seg = 0;
            for (int i = 0; i < nodes.length - 1; i++) {
                double vx = x[i + 1] - x[i], vz = z[i + 1] - z[i], l2 = vx * vx + vz * vz;
                if (l2 < 1e-9) continue;
                double raw = ((px - x[i]) * vx + (pz - z[i]) * vz) / l2, t = Math.max(0, Math.min(1, raw));
                double dx = px - x[i] - t * vx, dz = pz - z[i] - t * vz, d2 = dx * dx + dz * dz;
                if (d2 >= best) continue;
                double l = Math.sqrt(l2);
                best = d2;
                s = cum[i] + t * l;
                off = vx * (pz - z[i]) - vz * (px - x[i]);
                behind = i == 0 && raw < 0 ? raw * l : i == nodes.length - 2 && raw > 1 ? (raw - 1) * l : 0;
                seg = i;
                part = t;
            }
            double d = Math.sqrt(best);
            return new double[] {d, s, off < 0 ? -d : d, behind, seg, part};
        }

        private int segment(double s) {
            int i = 0;
            while (i < nodes.length - 2 && cum[i + 1] < s) i++;
            return i;
        }

        /** Unit vector along the way, east and north. */
        double[] dir(double s) {
            int i = segment(s);
            double l = Math.max(1e-6, cum[i + 1] - cum[i]);
            return new double[] {(x[i + 1] - x[i]) / l, (z[i + 1] - z[i]) / l};
        }

        /** Latitude and longitude at a station, {@code side} metres to the left of the way. */
        double[] at(double s, double side) {
            int i = segment(s);
            double l = Math.max(1e-6, cum[i + 1] - cum[i]), t = Math.max(0, Math.min(1, (s - cum[i]) / l));
            double vx = (x[i + 1] - x[i]) / l, vz = (z[i + 1] - z[i]) / l;
            double px = x[i] + (x[i + 1] - x[i]) * t - vz * side, pz = z[i] + (z[i + 1] - z[i]) * t + vx * side;
            return new double[] {lat0 + pz / 111320.0, lon0 + px / mLon};
        }

        /** Unit vector pointing out of the way at one of its ends. */
        double[] outward(int end) {
            int a = end == 0 ? 0 : nodes.length - 1, step = end == 0 ? 1 : -1, b = a + step;
            while (b > 0 && b < nodes.length - 1 && Math.abs(cum[b] - cum[a]) < 6) b += step;
            double dx = x[a] - x[b], dz = z[a] - z[b], l = Math.max(1e-6, Math.hypot(dx, dz));
            return new double[] {dx / l, dz / l};
        }

        /** Index of the node of this way that is the given map node, or -1. */
        int nodeAt(OsmNode n) {
            for (int i = 0; i < nodes.length; i++) if (same(nodes[i], n)) return i;
            return -1;
        }
    }

    private static boolean same(OsmNode a, OsmNode b) {
        if (a.nodeId != 0L && b.nodeId != 0L) return a.nodeId == b.nodeId;
        return Math.abs(a.lat - b.lat) < EPS && Math.abs(a.lon - b.lon) < EPS;
    }

    private static long nodeKey(OsmNode n) {
        return Math.round((n.lat + 90) * 1e7) * 3_600_000_007L + Math.round((n.lon + 180) * 1e7);
    }

    private static boolean contains(OsmStructure s, OsmNode n) {
        if (s.outlineRing == null && (n.lat < s.minLat - EPS || n.lat > s.maxLat + EPS || n.lon < s.minLon - EPS || n.lon > s.maxLon + EPS)) return false;
        for (OsmNode o : s.outlineRing == null ? s.nodes : s.outlineRing) if (same(o, n)) return true;
        return false;
    }

    private static boolean inRing(OsmNode[] ring, double lat, double lon) {
        boolean in = false;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++)
            if (ring[i].lat > lat != ring[j].lat > lat
                    && lon < (ring[j].lon - ring[i].lon) * (lat - ring[i].lat) / (ring[j].lat - ring[i].lat) + ring[i].lon)
                in = !in;
        return in;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ================================================================
    // TAGS
    // ================================================================

    private static String tag(OsmStructure s, String key) {
        String v = s.rawTags == null ? null : s.rawTags.get(key);
        return v == null || v.isBlank() ? null : v.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isSteps(OsmStructure s) {
        return "steps".equals(s.subType);
    }

    private static boolean isFoot(OsmStructure s) {
        return s.type == StructureType.FOOTWAY || s.type == StructureType.CYCLEWAY || s.subType != null && switch (s.subType) {
            case "footway", "path", "pedestrian", "steps", "corridor", "bridleway", "cycleway" -> true;
            default -> false;
        };
    }

    private static boolean isDeck(OsmStructure s) {
        return s.type == StructureType.BRIDGE && s.nodes != null && s.nodes.length > 1;
    }

    /** A way that people walk or drive on, not an outline and not stairs. */
    private static boolean isRoadway(OsmStructure s) {
        return isDeck(s) && s.outlineRing == null && !isSteps(s);
    }

    /** A square or platform that lies at the height of a bridge: a deck in the shape of its outline. */
    private static boolean isTerrace(OsmStructure s) {
        return isDeck(s) && s.outlineRing != null && !"bridge".equals(s.subType);
    }

    /** A street, path or track on the ground. */
    private static boolean isSurface(OsmStructure s) {
        return isGround(s) && !s.isArea;
    }

    private static boolean isGround(OsmStructure s) {
        return (s.type == StructureType.ROAD || s.type == StructureType.FOOTWAY || s.type == StructureType.CYCLEWAY
                || s.type == StructureType.RAILWAY || s.type == StructureType.PLATFORM) && !s.tunnel && !s.underground
            && !s.indoorUpperLevel && s.nodes != null && s.nodes.length > 1 && (s.type != StructureType.PLATFORM || s.isArea);
    }

    private static boolean isTrack(OsmStructure s) {
        return s.type == StructureType.RAILWAY || s.isRailBridge;
    }

    /** {@code layer} first, then {@code level}; a bridge without either is one step up. */
    static int storeys(OsmStructure s) {
        if (s.layer > 0) return Math.min(5, s.layer);
        if (s.layer == 0) {
            double[] lv = OsmLayerRules.parseLevelBounds(s.levelTag);
            if (lv != null && lv[1] > 0) return (int) clamp(Math.ceil(lv[1]), 1, 5);
        }
        return 1;
    }

    private static final Pattern MOVING = Pattern.compile("\\b(bascule|drawbridge|swing bridge|lift(ing)? bridge)\\b"),
        ARCHED = Pattern.compile("\\b(arch|arched) bridge\\b");

    /** The structure that the way's own tags name, or null. */
    private static BridgeStructure tagged(OsmStructure s) {
        String moves = tag(s, "bridge:movable"), bridge = tag(s, "bridge"), built = tag(s, "bridge:structure");
        if (moves != null && !"no".equals(moves)) return BridgeStructure.MOVABLE;
        BridgeStructure a = BridgeStructure.fromStructureTag(built), b = BridgeStructure.fromBridgeTag(bridge);
        return a != null && (b == null || b == BridgeStructure.VIADUCT) ? a : b;
    }

    /** No structure tag at all: the name, the material and the age still say something. Length does not. */
    private static BridgeStructure guessed(OsmStructure s, double len) {
        String nm = s.name == null ? "" : s.name.toLowerCase(Locale.ROOT);
        if (nm.contains("suspension bridge")) return BridgeStructure.SUSPENSION;
        if (nm.contains("cable-stayed") || nm.contains("cable stayed")) return BridgeStructure.CABLE_STAYED;
        if (nm.contains("aqueduct")) return BridgeStructure.AQUEDUCT;
        if (nm.contains("trestle")) return BridgeStructure.TRESTLE;
        if (nm.contains("covered bridge")) return BridgeStructure.COVERED;
        if (MOVING.matcher(nm).find()) return BridgeStructure.MOVABLE;
        if (ARCHED.matcher(nm).find()) return BridgeStructure.ARCH;
        if (nm.contains("viaduct") && !modern(s)) return BridgeStructure.VIADUCT;
        String mat = s.material == null ? "" : s.material.toLowerCase(Locale.ROOT);
        boolean masonry = switch (mat) {
            case "stone", "brick", "masonry", "sandstone", "granite", "limestone" -> true;
            default -> false;
        };
        if ((masonry || s.startYear > 0 && s.startYear < 1900) && len >= 12) return len >= 90 ? BridgeStructure.VIADUCT : BridgeStructure.ARCH;
        return isFoot(s) ? BridgeStructure.PEDESTRIAN : BridgeStructure.BEAM;
    }

    /** A viaduct of today stands on concrete piers, an old one on arches. */
    private static boolean modern(OsmStructure s) {
        String mat = s.material == null ? "" : s.material.toLowerCase(Locale.ROOT), sub = s.subType == null ? "" : s.subType;
        return s.startYear >= 1935 || mat.contains("concrete") || mat.contains("steel") || mat.contains("metal")
            || sub.equals("subway") || sub.equals("light_rail") || sub.equals("monorail") || sub.equals("tram")
            || sub.startsWith("motorway") || sub.startsWith("trunk");
    }

    // ================================================================
    // THE MAP AROUND A BRIDGE
    // ================================================================

    private boolean stands(OsmStructure s) {
        return !config.timeEnabled || s.isVisibleAt(TerraTimeManager.getCurrentYear());
    }

    /** The server thread must never wait for the network; the plans are made before it needs them. */
    private static boolean mayWait() {
        try {
            var server = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
            return server == null || !server.isSameThread();
        } catch (Throwable e) {
            return true;
        }
    }

    /** Ways of the chunk at hand that come from another source than the index: a historical map, or a test. */
    private final ThreadLocal<List<OsmStructure>> others = ThreadLocal.withInitial(List::of);

    /** Everything on the map in an area. */
    private List<OsmStructure> map(double minLat, double maxLat, double minLon, double maxLon) {
        List<OsmStructure> got = index == null ? List.of() : indexed(minLat, maxLat, minLon, maxLon), more = others.get();
        if (more.isEmpty()) return got;
        List<OsmStructure> all = new ArrayList<>(got);
        for (OsmStructure s : more) if (s.maxLat >= minLat && s.minLat <= maxLat && s.maxLon >= minLon && s.minLon <= maxLon) all.add(s);
        return all;
    }

    /** The same from the index, waiting shortly for a tile that is not loaded yet. */
    private List<OsmStructure> indexed(double minLat, double maxLat, double minLon, double maxLon) {
        List<OsmStructure> got = null;
        if (!index.areTilesLoaded(minLat, maxLat, minLon, maxLon)) {
            String key = Math.round(minLat * 100) + "," + Math.round(minLon * 100);
            Long until = cold.get(key);
            if (mayWait() && (until == null || until < System.currentTimeMillis())) {
                got = index.getStructuresForChunkBlocking(minLat, maxLat, minLon, maxLon, config, 2500);
                if (got == null) cold.put(key, System.currentTimeMillis() + 20_000);
            }
            if (got == null) missing.set(true);
        }
        return got != null ? got : index.getStructuresForChunk(minLat, maxLat, minLon, maxLon, config);
    }

    /** Bridges, streets, paths and tracks of an area. */
    private List<OsmStructure> ways(double minLat, double maxLat, double minLon, double maxLon, List<OsmStructure> known) {
        List<OsmStructure> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (List<OsmStructure> l : List.of(known, map(minLat, maxLat, minLon, maxLon)))
            for (OsmStructure s : l)
                if ((isDeck(s) || isGround(s)) && s.maxLat >= minLat && s.minLat <= maxLat && s.maxLon >= minLon && s.minLon <= maxLon
                        && stands(s) && seen.add(s.osmId)) out.add(linked(s));
        return out;
    }

    /**
     * What belongs to a bridge without being tagged as one, given as a bridge; every other way as it is.
     *
     * <ul>
     *   <li>A piece of street between two bridges, through a gate tower or over a pier: it has a {@code layer} of its
     *       own, or it is too short to come down to the ground and climb again.</li>
     *   <li>A street or track with a positive {@code layer}, or on an embankment, that leads on from a bridge: it is the
     *       ramp, and falls over its whole length.</li>
     *   <li>A platform or square with a positive {@code layer} (then {@code level}) beside or on a bridge.</li>
     * </ul>
     */
    private OsmStructure linked(OsmStructure s) {
        boolean area = !s.underground && (s.type == StructureType.PLATFORM && s.nodes.length > 1 || s.type == StructureType.FOOTWAY && s.isArea && s.nodes.length > 3);
        if (area ? storey(s) <= 0 : !isSurface(s) || isSteps(s) || s.type == StructureType.PLATFORM) return s;
        String key = s.osmId + ":" + s.layer + ":" + s.nodes.length + (config.timeEnabled ? ":" + TerraTimeManager.getCurrentYear() : "");
        OsmStructure got = memo(links, key, () -> area ? terrace(s) : lead(s));
        return got == PLAIN ? s : got;
    }

    private OsmStructure terrace(OsmStructure s) {
        double[] size = new double[2];
        OsmNode[] ring = s.isArea ? s.nodes : strip(s.nodes, s.explicitWidth > 0 ? Math.min(s.explicitWidth / 2, 6) : 2), axis = OsmStructureIndex.centerlineFromRing(ring, size);
        if (axis == null || !besideBridge(s)) return PLAIN;
        OsmStructure b = asBridge(s, axis, storey(s));
        b.outlineRing = ring;
        b.explicitWidth = size[1];
        return b;
    }

    private OsmStructure lead(OsmStructure s) {
        double len = new Line(s.nodes).len, most = s.layer > 0 ? 150 : 2 * STEP / (isTrack(s) ? TRACK : isFoot(s) ? 1 / 3.0 : STREET);
        double a = len > most ? 1e9 : toBridge(s, s.nodes[0], most - len, 2), b = len + a > most ? 1e9 : toBridge(s, s.nodes[s.nodes.length - 1], most - len - a, 2);
        OsmStructure got = len + a + b <= most ? asBridge(s, s.nodes, 0)
            : rises(s) && (risesTo(s, s.nodes[0], new HashSet<>(), 6) || risesTo(s, s.nodes[s.nodes.length - 1], new HashSet<>(), 6)) ? asBridge(s, s.nodes, Math.max(1, s.layer)) : PLAIN;
        if (got != PLAIN) got.explicitWidth = s.explicitWidth;
        return got;
    }

    private static OsmStructure asBridge(OsmStructure s, OsmNode[] nodes, int layer) {
        OsmStructure b = new OsmStructure(StructureType.BRIDGE, s.type == StructureType.PLATFORM ? "platform" : s.subType, s.name, nodes, false, s.osmId, s.material, 0, 0, null, null,
            s.surface, s.lanes, s.isOneWay, 0, 0, 0, s.colour, null, false, 0, layer, false, isTrack(s), BridgeStructure.BEAM, s.startYear, s.endYear);
        b.rawTags = s.rawTags;
        b.osmElementType = s.osmElementType;
        return b;
    }

    /** A platform that is mapped as a line gets an outline. */
    private static OsmNode[] strip(OsmNode[] nodes, double hw) {
        Line l = new Line(nodes);
        int n = nodes.length;
        OsmNode[] ring = new OsmNode[2 * n + 1];
        for (int i = 0; i < n; i++) {
            double[] a = l.at(l.cum[i], hw), b = l.at(l.cum[i], -hw);
            ring[i] = new OsmNode(a[0], a[1]);
            ring[2 * n - 1 - i] = new OsmNode(b[0], b[1]);
        }
        ring[2 * n] = ring[0];
        return ring;
    }

    /** {@code layer} first, then the highest {@code level}; 0 on the ground. */
    private static int storey(OsmStructure s) {
        if (s.layer != 0) return Math.min(5, s.layer);
        double[] lv = OsmLayerRules.parseLevelBounds(s.levelTag);
        return lv != null && lv[0] > 0 ? (int) clamp(Math.ceil(lv[1]), 1, 5) : 0;
    }

    private static boolean rises(OsmStructure s) {
        return s.layer > 0 || s.layer == 0 && "yes".equals(tag(s, "embankment"));
    }

    /** True when ways that rise as well lead from here to a bridge. */
    private boolean risesTo(OsmStructure s, OsmNode n, Set<Long> seen, int hops) {
        seen.add(s.osmId);
        List<OsmStructure> here = map(n.lat - 1e-5, n.lat + 1e-5, n.lon - 1e-5, n.lon + 1e-5);
        for (OsmStructure o : here) if (isRoadway(o) && isTrack(o) == isTrack(s) && stands(o) && contains(o, n)) return true;
        if (hops > 0)
            for (OsmStructure o : here)
                if (!seen.contains(o.osmId) && isSurface(o) && !isSteps(o) && o.type != StructureType.PLATFORM && isTrack(o) == isTrack(s) && rises(o) && stands(o))
                    for (int e = 0; e < 2; e++)
                        if (same(o.nodes[e == 0 ? 0 : o.nodes.length - 1], n) && risesTo(o, o.nodes[e == 0 ? o.nodes.length - 1 : 0], seen, hops - 1)) return true;
        return false;
    }

    /** True when a bridge, or a track or path that rises, lies at a platform or square. */
    private boolean besideBridge(OsmStructure s) {
        double m = 6 / 111320.0, n = m / Math.max(0.1, Math.cos(Math.toRadians(s.minLat)));
        for (OsmStructure o : map(s.minLat - m, s.maxLat + m, s.minLon - n, s.maxLon + n)) {
            if (o.osmId == s.osmId || !stands(o) || o.nodes == null || o.nodes.length < 2) continue;
            if (!isRoadway(o) && (!isSurface(o) || isSteps(o) || o.type == StructureType.PLATFORM || linked(o) == o)) continue;
            Line l = new Line(o.nodes);
            for (int i = 0; i < s.nodes.length - 1; i++)
                for (double part = 0; part < 1; part += 0.25) {
                    double la = s.nodes[i].lat + (s.nodes[i + 1].lat - s.nodes[i].lat) * part, lo = s.nodes[i].lon + (s.nodes[i + 1].lon - s.nodes[i].lon) * part;
                    if (l.project(la, lo)[0] <= ways.halfWidth(o) + 3) return true;
                }
            double[] g = l.at(l.len / 2, 0);
            if (s.containsPoint(g[0], g[1])) return true;
        }
        return false;
    }

    private static final OsmStructure PLAIN = new OsmStructure(StructureType.ROAD, "", null, new OsmNode[0], false, 0, null, 0, 0, null, null, null, 0, false);

    /** Metres along streets of the same kind from the end of a way to the next bridge. */
    private double toBridge(OsmStructure s, OsmNode n, double most, int hops) {
        List<OsmStructure> here = map(n.lat - 1e-5, n.lat + 1e-5, n.lon - 1e-5, n.lon + 1e-5);
        for (OsmStructure o : here) if (o.osmId != s.osmId && isRoadway(o) && isTrack(o) == isTrack(s) && isFoot(o) == isFoot(s) && stands(o) && contains(o, n)) return 0;
        double best = 1e9;
        if (hops > 0)
            for (OsmStructure o : here) {
                if (o.osmId == s.osmId || !isSurface(o) || isSteps(o) || isTrack(o) != isTrack(s) || isFoot(o) != isFoot(s) || !stands(o)) continue;
                int e = same(o.nodes[0], n) ? 0 : same(o.nodes[o.nodes.length - 1], n) ? 1 : -1;
                if (e < 0) continue;
                double len = new Line(o.nodes).len;
                if (len < most) best = Math.min(best, len + toBridge(o, o.nodes[e == 0 ? o.nodes.length - 1 : 0], most - len, hops - 1));
            }
        return best;
    }

    private List<OsmStructure> at(OsmNode n) {
        List<OsmStructure> l = ways(n.lat - 1e-5, n.lat + 1e-5, n.lon - 1e-5, n.lon + 1e-5, List.of());
        l.removeIf(o -> !contains(o, n));
        return l;
    }

    private double groundAt(double lat, double lon) {
        if (tdf.getElevationInterpolated(lat, lon) <= -49.5) return Double.NaN;
        double[] b = tdf.fromGeo(lat, lon);
        if (b == null || Double.isNaN(b[0]) || Double.isNaN(b[1])) return Double.NaN;
        var c = tdf.classify((int) Math.floor(b[0]), (int) Math.floor(b[1]));
        return c.type == TerraDensityFunctions.TerrainType.LAND ? c.surfaceY : Math.max(c.surfaceY, TerraDensityFunctions.SEA_LEVEL);
    }

    /** Ground without its single steps: the mean over some metres, the same for every way that passes here. */
    private double smoothGround(double lat, double lon) {
        double sum = 0, m = 1 / 111320.0, n = m / Math.max(0.1, Math.cos(Math.toRadians(lat)));
        int c = 0;
        for (int[] o : AROUND) {
            double g = groundAt(lat + o[0] * m, lon + o[1] * n);
            if (Double.isNaN(g)) continue;
            sum += g;
            c++;
        }
        return c == 0 ? Double.NaN : sum / c;
    }

    private static final int[][] AROUND = {{0, 0}, {4, 0}, {-4, 0}, {0, 4}, {0, -4}, {8, 0}, {-8, 0}, {0, 8}, {0, -8}, {5, 5}, {5, -5}, {-5, 5}, {-5, -5}};

    private Plan plan(OsmStructure s, List<OsmStructure> known) {
        String key = s.osmId + ":" + s.layer + ":" + s.nodes.length + ":" + nodeKey(s.nodes[0]) + ":" + s.explicitWidth
            + ":" + (s.rawTags == null ? 0 : s.rawTags.hashCode()) + (config.timeEnabled ? ":" + TerraTimeManager.getCurrentYear() : "");
        if (plans.size() > 6000) {
            plans.clear();
            links.clear();
            jointBase.clear();
            jointRaise.clear();
        }
        return memo(plans, key, () -> new Plan(s, known));
    }

    // ================================================================
    // ONE BRIDGE
    // ================================================================

    /** Stairs that are too short on the map for their height start further out, up to 12 m. */
    private OsmNode[] longEnough(OsmStructure s) {
        OsmNode[] n = s.nodes.clone();
        Line l = new Line(n);
        for (int e = 0; e < 2; e++) {
            OsmNode top = n[e == 0 ? 0 : n.length - 1], foot = n[e == 0 ? n.length - 1 : 0];
            Plan deck = null;
            boolean low = true;
            for (OsmStructure o : at(top)) if (isRoadway(o)) deck = plan(o, List.of());
            for (OsmStructure o : at(foot)) if (o.osmId != s.osmId && (isDeck(o) && (o.outlineRing == null || isTerrace(o)) || isSteps(o))) low = false;
            if (deck == null || !low) continue;
            double from = groundAt(foot.lat, foot.lon), to = groundAt(top.lat, top.lon);
            if (Double.isNaN(from) || Double.isNaN(to)) return n;
            double need = joint(top, to) + raiseAt(top, 0) - from + deck.deckHw + 1.5, by = Math.min(12, need - l.len);
            if (by <= 0.5) return n;
            double[] out = l.outward(1 - e);
            n[e == 0 ? n.length - 1 : 0] = new OsmNode(foot.lat + out[1] * by / 111320.0, foot.lon + out[0] * by / l.mLon);
            return n;
        }
        return n;
    }

    private static final class End {
        /** What the end meets: another bridge, stairs, a street or track of its own kind, a square, a building. */
        boolean joined, stairs, approach, square, house;
    }

    /** Everything about one mapped bridge that does not depend on the chunk that asks. */
    private final class Plan {
        final OsmStructure s;
        final Line line;
        final double hw, deckHw;
        final boolean rail, foot, steps, area, canal, bare, roofed;
        /** Not tagged as a bridge itself: a piece between two bridges, a ramp, a platform. On an embankment it is solid below. */
        final boolean link, fill;
        /** A platform or square. A walkway inside a box that hangs in the air: no piers. */
        final boolean terrace, boxed;
        /** Clear height the tags ask for, in blocks above whatever passes below. */
        final int up;
        final BridgeStructure tagged, look;
        final End[] ends = {new End(), new End()};
        /** Metres from each end to the first thing that passes below. */
        final double[] free = new double[2];
        /** Streets, paths and stairs that start on this bridge. */
        final List<OsmStructure> openings = new ArrayList<>();
        /** Everything about this bridge that is worked out only when it is needed. */
        final Map<Object, Object> kept = new ConcurrentHashMap<>();
        private final float[] ground;
        private final int[] pins;
        private final int lifts;

        Plan(OsmStructure s, List<OsmStructure> known) {
            this.s = s;
            steps = isSteps(s);
            line = new Line(steps ? longEnough(s) : s.nodes);
            area = s.outlineRing != null;
            rail = s.isRailBridge;
            foot = !rail && isFoot(s);
            String roof = tag(s, "covered");
            roofed = foot && !steps && roof != null && !"no".equals(roof);
            canal = tag(s, "waterway") != null;
            hw = area ? s.explicitWidth / 2 : canal && s.explicitWidth <= 0 ? 2 : ways.halfWidth(s);
            deckHw = hw + (!rail && !foot && !area && !canal && ways.pavement(s) ? 1.5 : 0);
            tagged = canal ? BridgeStructure.AQUEDUCT : tagged(s);
            terrace = isTerrace(s);
            link = (terrace || !area && !steps && !canal) && (tag(s, "bridge") == null || "no".equals(tag(s, "bridge")));
            fill = link && !terrace && (s.layer == 0 || "yes".equals(tag(s, "embankment")));
            int box = foot && !steps && !area ? boxFloor() : -1;
            boxed = box > 0;
            look = boxed ? BridgeStructure.PEDESTRIAN : link ? BridgeStructure.BEAM
                : tagged == null ? guessed(s, line.len) : tagged == BridgeStructure.VIADUCT && modern(s) ? BridgeStructure.BEAM
                : tagged == BridgeStructure.BEAM && foot ? BridgeStructure.PEDESTRIAN : tagged;
            int n = Math.max(1, (int) Math.ceil(line.len / SAMPLE)), m = Math.max(1, (int) Math.ceil(line.len / PIN));
            ground = new float[n + 1];
            Arrays.fill(ground, Float.NaN);
            pins = new int[m + 1];
            for (int i = 0; i <= m; i++) pins[i] = (int) Math.round((double) i * n / m);
            up = low() ? 1 : look == BridgeStructure.LOW_WATER_CROSSING ? 0 : boxed ? box : storeys(s) * STEP;
            lifts = (int) Math.ceil(line.len / LEVEL) + 1;

            double room = Math.min(RAMP_ROOM, line.len);
            List<List<OsmStructure>> near = List.of(around(0, room, known), around(line.len - room, line.len, known));
            Set<Long> seen = new HashSet<>();
            for (int e = 0; e < 2; e++) {
                OsmNode node = s.nodes[e == 0 ? 0 : s.nodes.length - 1];
                for (OsmStructure o : near.get(e)) {
                    if (o.osmId == s.osmId || o.outlineRing != null || !contains(o, node)) continue;
                    if (isSteps(o)) ends[e].stairs = true;
                    else if (isDeck(o)) ends[e].joined = true;
                    else if (o.isArea) ends[e].square = true;
                    else if (isTrack(o) == rail) ends[e].approach = true;
                }
                for (OsmStructure o : near.get(e))
                    if (!isDeck(o) && isSurface(o) && isTrack(o) == rail && seen.add(o.osmId))
                        for (OsmNode q : s.nodes) if (contains(o, q)) { openings.add(o); break; }
                if (!area && !ends[e].joined && !ends[e].stairs && !ends[e].approach && !ends[e].square)
                    for (OsmStructure o : map(node.lat - 1e-5, node.lat + 1e-5, node.lon - 1e-5, node.lon + 1e-5))
                        if ((o.type == StructureType.BUILDING || o.type == StructureType.BUILDING_PART) && !o.underground && (contains(o, node) || o.containsPoint(node.lat, node.lon))) ends[e].house = true;
            }
            free[0] = free[1] = room;
            boolean over = false;
            if (!low() && !area && !steps)
                for (double[] c : crossings(near)) {
                    over = true;
                    free[0] = Math.min(free[0], Math.max(0, c[0] - c[1]));
                    free[1] = Math.min(free[1], Math.max(0, line.len - c[0] - c[1]));
                }
            // a few metres over a ditch: the road just goes on, unless something really passes below
            bare = !over && !steps && !area && line.len <= 10 && !ends[0].joined && !ends[1].joined;
        }

        /** Floor of the building part that hangs around this whole walkway, above the ground, or -1. */
        private int boxFloor() {
            double[] mid = line.at(line.len / 2, 0);
            for (OsmStructure o : map(mid[0] - 1e-5, mid[0] + 1e-5, mid[1] - 1e-5, mid[1] + 1e-5)) {
                if (o.type != StructureType.BUILDING && o.type != StructureType.BUILDING_PART || o.minHeight < 3 || o.height > 0 && o.height - o.minHeight < 3 || !stands(o)) continue;
                boolean in = true;
                for (double part : new double[] {0.2, 0.35, 0.5, 0.65, 0.8}) {
                    double[] g = line.at(line.len * part, 0);
                    in &= o.containsPoint(g[0], g[1]);
                }
                if (in) return o.minHeightBlocks();
            }
            return -1;
        }

        boolean low() {
            return look == BridgeStructure.BOARDWALK || look == BridgeStructure.CLAPPER || look == BridgeStructure.FLOATING;
        }

        /** No height of its own on the map and bridges at both ends: it leads from one to the other. */
        boolean follows() {
            return s.layer == 0 && s.levelTag == null && ends[0].joined && ends[1].joined && !low();
        }

        /** A street or track that leads up to a bridge: it lies on the ground, and the span ends where it begins. */
        boolean ramp() {
            return link && !terrace && !follows();
        }

        /** Bridges that may lie beside this one around a place. */
        List<Plan> mates(double at) {
            int w = (int) Math.floor(clamp(at, 0, line.len) / MARKS);
            return memo(kept, MATES + w, () -> {
                double[] box = box(Math.max(0, w * MARKS - 5), Math.min(line.len, (w + 1) * MARKS + 5), 50);
                List<Plan> got = new ArrayList<>();
                for (OsmStructure o : ways(box[0], box[1], box[2], box[3], List.of())) if (o.osmId != s.osmId && isRoadway(o)) got.add(plan(o, List.of()));
                return got;
            });
        }

        /** Area around a stretch of this way: least and greatest latitude, then longitude. */
        private double[] box(double from, double to, double margin) {
            double[] box = {90, -90, 180, -180};
            for (double q = from; ; q = Math.min(to, q + 10)) {
                double[] g = line.at(q, 0);
                box[0] = Math.min(box[0], g[0]);
                box[1] = Math.max(box[1], g[0]);
                box[2] = Math.min(box[2], g[1]);
                box[3] = Math.max(box[3], g[1]);
                if (q >= to) break;
            }
            double m = margin / 111320.0, n = margin / line.mLon;
            return new double[] {box[0] - m, box[1] + m, box[2] - n, box[3] + n};
        }

        /** Greatest height of the deck above ground or water, which decides the size of arches. */
        double high() {
            return memo(kept, "high", () -> {
                double v = 2;
                int n = ground.length - 1, step = Math.max(1, n / 80);
                for (int i = 0; i <= n; i += step) {
                    double g = sample(i);
                    if (!Double.isNaN(g)) v = Math.max(v, top((double) i / n * line.len) - g);
                }
                return v;
            });
        }

        /** True when a tall building on the map already stands where a tower would. */
        boolean housed(double at) {
            return memo(kept, "housed " + Math.round(at * 4), () -> {
                for (double side : new double[] {-hw, 0, hw}) {
                    double[] g = line.at(at, side);
                    for (OsmStructure o : map(g[0] - 1e-5, g[0] + 1e-5, g[1] - 1e-5, g[1] + 1e-5))
                        if ((o.type == StructureType.BUILDING || o.type == StructureType.BUILDING_PART) && Math.max(o.height, o.levels * 4) >= 15
                                && stands(o) && o.containsPoint(g[0], g[1])) return true;
                }
                return false;
            });
        }

        /** True when the map shows where the supports of this bridge stand. */
        boolean supported() {
            for (double q = 0; q <= line.len; q += MARKS) if (marks(q)[0].length > 0) return true;
            return false;
        }

        /** Ways near a stretch of this bridge. */
        private List<OsmStructure> around(double from, double to, List<OsmStructure> known) {
            double[] box = box(from, to, 5);
            return ways(box[0], box[1], box[2], box[3], known);
        }

        /** Where streets, tracks and lower bridges pass below: station and half length, near the ends only. */
        private List<double[]> crossings(List<List<OsmStructure>> near) {
            List<double[]> out = new ArrayList<>();
            Set<Long> seen = new HashSet<>();
            for (List<OsmStructure> l : near)
                for (OsmStructure o : l) {
                    if (o.osmId == s.osmId || o.outlineRing != null || isSteps(o) || !seen.add(o.osmId)) continue;
                    if (isDeck(o) ? storeys(o) * STEP >= up : !isSurface(o)) continue;
                    double w = ways.halfWidth(o) + 1.5;
                    double[] ox = new double[o.nodes.length], oz = new double[o.nodes.length];
                    for (int i = 0; i < ox.length; i++) {
                        ox[i] = (o.nodes[i].lon - line.lon0) * line.mLon;
                        oz[i] = (o.nodes[i].lat - line.lat0) * 111320.0;
                    }
                    for (int i = 0; i < line.x.length - 1; i++) {
                        double ax = line.x[i], az = line.z[i], vx = line.x[i + 1] - ax, vz = line.z[i + 1] - az, l1 = Math.hypot(vx, vz);
                        if (l1 < 1e-6) continue;
                        for (int j = 0; j < ox.length - 1; j++) {
                            double ux = ox[j + 1] - ox[j], uz = oz[j + 1] - oz[j], l2 = Math.hypot(ux, uz), den = vx * uz - vz * ux;
                            if (l2 < 1e-6 || Math.abs(den) < 1e-9) continue;
                            double t = ((ox[j] - ax) * uz - (oz[j] - az) * ux) / den, q = ((ox[j] - ax) * vz - (oz[j] - az) * vx) / den;
                            if (t < 0 || t > 1 || q < 0 || q > 1) continue;
                            boolean meet = false;
                            for (int k = i; k <= i + 1; k++)
                                if (Math.abs(line.cum[k] - line.cum[i] - t * l1) < 1 && contains(o, s.nodes[k])) meet = true;
                            if (!meet) out.add(new double[] {line.cum[i] + t * l1, Math.min(25, w / Math.max(0.35, Math.abs(den) / (l1 * l2)))});
                        }
                    }
                }
            return out;
        }

        // ── heights ───────────────────────────────────────────────────

        double sample(int i) {
            float v = ground[i];
            if (!Float.isNaN(v)) return v;
            double[] g = line.at((double) i / (ground.length - 1) * line.len, 0);
            double y = groundAt(g[0], g[1]);
            if (Double.isNaN(y)) missing.set(true); else ground[i] = (float) y;
            return y;
        }

        /** The ground line of the deck: the street at both ends, a string over everything lower in between. */
        double base(double at) {
            int n = ground.length - 1;
            double f = clamp(at / Math.max(0.1, line.len) * n, 0, n);
            int i = (int) Math.min(n - 1, Math.floor(f)), k = 0;
            while (k < pins.length - 2 && pins[k + 1] <= i) k++;
            int part = k, q = i - pins[k];
            double[] v = memo(kept, SPANS + part, () -> span(part));
            return v[q] + (v[q + 1] - v[q]) * (f - i);
        }

        private double[] span(int k) {
            int a = pins[k], b = pins[k + 1];
            double[] v = new double[b - a + 1];
            for (int i = a; i <= b; i++) v[i - a] = sample(i);
            v[0] = pin(k, v[0]);
            v[b - a] = pin(k + 1, v[b - a]);
            double last = 64;
            for (double q : v) if (!Double.isNaN(q)) { last = q; break; }
            for (int i = 0; i < v.length; i++) if (Double.isNaN(v[i])) v[i] = last; else last = v[i];
            // upper hull: a string laid over the ground from pin to pin
            int[] h = new int[v.length];
            int c = 0;
            for (int i = 0; i < v.length; i++) {
                while (c > 1 && (v[h[c - 1]] - v[h[c - 2]]) * (i - h[c - 2]) <= (v[i] - v[h[c - 2]]) * (h[c - 1] - h[c - 2])) c--;
                h[c++] = i;
            }
            double[] out = new double[v.length];
            for (int q = 0; q < c - 1; q++)
                for (int i = h[q]; i <= h[q + 1]; i++) out[i] = v[h[q]] + (v[h[q + 1]] - v[h[q]]) * (i - h[q]) / (h[q + 1] - h[q]);
            return out;
        }

        private double pin(int k, double here) {
            if (k == 0) return ends[0].joined ? joint(s.nodes[0], here) : here;
            if (k == pins.length - 1) return ends[1].joined ? joint(s.nodes[s.nodes.length - 1], here) : here;
            List<Double> left = new ArrayList<>(), right = new ArrayList<>();
            int w = (int) (WINDOW / SAMPLE), i = pins[k];
            for (int q = 1; q <= w && i - q >= 0; q++) left.add(sample(i - q));
            for (int q = 1; q <= w && i + q < ground.length; q++) right.add(sample(i + q));
            return chord(here, left, right);
        }

        /** Ground from one end inwards, going on through the bridges that follow. */
        void walk(int end, List<Double> out, int most, int hops) {
            int n = ground.length - 1;
            for (int q = 1; q <= n && out.size() < most; q++) out.add(sample(end == 0 ? q : n - q));
            if (out.size() >= most || hops <= 0) return;
            int[] in = new int[1];
            Plan next = onward(1 - end, in);
            if (next != null) next.walk(in[0], out, most, hops - 1);
        }

        /** The bridge that goes straight on behind an end of this one, and the end where it begins. */
        private Plan onward(int end, int[] in) {
            if (!ends[end].joined) return null;
            OsmNode n = s.nodes[end == 0 ? 0 : s.nodes.length - 1];
            Plan next = null;
            double best = 0.5;
            double[] dir = line.outward(end);
            for (OsmStructure o : OsmBridgeBuilder.this.at(n)) {
                if (o.osmId == s.osmId || !isRoadway(o)) continue;
                Plan p = plan(o, List.of());
                if (p.ramp()) continue;
                for (int e = 0; e < 2; e++) {
                    if (!same(o.nodes[e == 0 ? 0 : o.nodes.length - 1], n)) continue;
                    double[] d = p.line.outward(e);
                    double straight = -(d[0] * dir[0] + d[1] * dir[1]);
                    if (straight > best + 1e-9 || next != null && straight > best - 1e-9 && o.osmId < next.s.osmId) {
                        best = Math.max(best, straight);
                        next = p;
                        in[0] = e;
                    }
                }
            }
            return next;
        }

        /** A moving part can be mapped in pieces: metres of it before this way, length of all pieces, and 1 where a fixed bridge follows. */
        double[] moving() {
            return memo(kept, "moving", () -> {
                double[] v = {0, line.len, 0, 0};
                for (int e = 0; e < 2; e++) {
                    Plan p = this;
                    int end = e;
                    for (int hops = 0; hops < 5; hops++) {
                        int[] in = new int[1];
                        Plan next = p.onward(end, in);
                        if (next == null) break;
                        if (next.look != BridgeStructure.MOVABLE || next == this) {
                            v[2 + e] = 1;
                            break;
                        }
                        if (e == 0) v[0] += next.line.len;
                        v[1] += next.line.len;
                        p = next;
                        end = 1 - in[0];
                    }
                }
                return v;
            });
        }

        /** How far the deck has to rise above its ground line: over a valley that is little or nothing. */
        double own() {
            if (up <= 1) return up;
            if (bare) return 0;
            return memo(kept, "own", () -> {
                double a = Math.min(free[0], line.len * 0.3), b = line.len - Math.min(free[1], line.len * 0.3), most = Double.NaN;
                int n = ground.length - 1, step = Math.max(1, n / 60);
                for (int i = 0; i <= n; i += step) {
                    double at = (double) i / n * line.len;
                    if (at < a - SAMPLE || at > b + SAMPLE) continue;
                    double g = sample(i);
                    if (!Double.isNaN(g)) most = Double.isNaN(most) ? g + up - base(at) : Math.max(most, g + up - base(at));
                }
                return Double.isNaN(most) ? up : clamp(most, 0, up);
            });
        }

        /** The same for the whole bridge: a piece that lies over the river alone does not sag between its neighbours. */
        double level() {
            if (up <= 1 || bare || area || steps || follows()) return own();
            return memo(kept, "level", () -> {
                double v = own();
                for (int e = 0; e < 2; e++) {
                    Plan p = this;
                    int end = e;
                    double far = 0;
                    for (int hops = 0; hops < 12 && far < 300; hops++) {
                        int[] in = new int[1];
                        Plan next = p.onward(end, in);
                        if (next == null || next == this || !next.follows() && next.up != up) break;
                        if (!next.follows() && !next.bare) v = Math.max(v, next.own());
                        far += next.line.len;
                        p = next;
                        end = 1 - in[0];
                    }
                }
                return v;
            });
        }

        /** How much of the bridge is there for a ramp at one of its ends. */
        private double room(int e) {
            return Math.min(free[e], line.len * (ends[1 - e].joined ? 0.9 : 0.5));
        }

        /** The same for a place beside this bridge: nothing if it goes on there, or ends at its full height. */
        private double roomNear(OsmNode n) {
            for (int e = 0; e < 2; e++) {
                double[] g = line.at(e == 0 ? 0 : line.len, 0);
                if (Math.hypot((g[0] - n.lat) * 111320.0, (g[1] - n.lon) * line.mLon) < 14)
                    return ends[e].joined || ends[e].stairs || !ends[e].approach && !ends[e].square ? 0 : room(e);
            }
            return 0;
        }

        /** Bridges of the same height that lie side by side with this one, with small gaps only. */
        private List<Plan> beside(double at) {
            double[] here = line.at(at, 0), dir = line.dir(at);
            List<Plan> near = new ArrayList<>(), out = new ArrayList<>();
            List<double[]> part = new ArrayList<>();
            for (Plan q : mates(at)) {
                if (q.up != up || q.ramp()) continue;
                double[] h = q.line.project(here[0], here[1]);
                if (Math.abs(h[3]) > 4 || h[0] > 60) continue;
                double[] g = q.line.at(h[1], 0), d = q.line.dir(h[1]);
                if (Math.abs(d[0] * dir[0] + d[1] * dir[1]) < 0.85) continue;
                double off = (g[0] - here[0]) * 111320.0 * dir[0] - (g[1] - here[1]) * line.mLon * dir[1];
                near.add(q);
                part.add(new double[] {off - q.deckHw, off + q.deckHw});
            }
            double lo = -deckHw, hi = deckHw;
            for (boolean more = true; more; ) {
                more = false;
                for (int i = 0; i < near.size(); i++) {
                    if (out.contains(near.get(i)) || part.get(i)[0] > hi + GAP || part.get(i)[1] < lo - GAP) continue;
                    out.add(near.get(i));
                    lo = Math.min(lo, part.get(i)[0]);
                    hi = Math.max(hi, part.get(i)[1]);
                    more = true;
                }
            }
            return out;
        }

        /** Height of the deck between its ramps, above its ground line. Ways side by side lie at one level, wherever the map cuts them. */
        double body(double at) {
            double n = level();
            if (up <= 1 || bare || area || steps || follows()) return n;
            double f = clamp(at / LEVEL, 0, lifts - 1);
            int i = (int) Math.min(lifts - 2, Math.floor(f));
            if (i < 0) return n + lift(0);
            double a = lift(i), b = lift(i + 1);
            return n + a + (b - a) * (f - i);
        }

        /** How much higher the deck beside this one lies. A gap of more than a few metres, or a way that ends, lets go slowly. */
        private double lift(int i) {
            return memo(kept, LIFTS + i, () -> liftAt(i));
        }

        private double liftAt(int i) {
            double at = Math.min(line.len, i * LEVEL), mine = base(at) + level();
            double[] here = line.at(at, 0), dir = line.dir(at);
            List<double[]> all = new ArrayList<>();
            all.add(new double[] {-deckHw, deckHw, mine, 1, 1});
            for (Plan q : mates(at)) {
                if (q.up != up || q.bare || q.follows()) continue;
                double[] h = q.line.project(here[0], here[1]);
                if (Math.abs(h[3]) > 0.3 || h[0] > 60) continue;
                double[] g = q.line.at(h[1], 0), d = q.line.dir(h[1]);
                if (Math.abs(d[0] * dir[0] + d[1] * dir[1]) < 0.85) continue;
                double y = q.base(h[1]) + q.level();
                if (Math.abs(y - mine) > STEP + 0.5) continue;
                double off = (g[0] - here[0]) * 111320.0 * dir[0] - (g[1] - here[1]) * line.mLon * dir[1];
                double end = Math.min(q.ends[0].joined ? 1 : h[1] / 15, q.ends[1].joined ? 1 : (q.line.len - h[1]) / 15);
                all.add(new double[] {off - q.deckHw, off + q.deckHw, y, clamp(end, 0, 1), 0});
            }
            for (boolean more = true; more; ) {
                more = false;
                for (double[] a : all)
                    for (double[] b : all) {
                        double gap = Math.max(0, Math.max(b[0] - a[1], a[0] - b[1])), w = Math.min(a[4], Math.min(b[3], clamp((GAP - gap) / 2, 0, 1)));
                        if (w > b[4] + 1e-6) {
                            b[4] = w;
                            more = true;
                        }
                    }
            }
            double most = 0;
            for (double[] a : all) most = Math.max(most, (a[2] - mine) * a[4]);
            return most;
        }

        /** For each end: height of the deck above its ground line, how fast that may change from there on, and metres of a stair on the deck it joins. */
        double[] heights() {
            int[] d = depth.get();
            if (d[0] > 6) {
                // too many bridges that wait for each other: good enough for now
                missing.set(true);
                return new double[] {up, 1, 0, up, 1, 0};
            }
            d[0]++;
            try {
                return memo(kept, "heights", this::ends);
            } finally {
                d[0]--;
            }
        }

        private double[] ends() {
            double[] out = {0, 1, 0, 0, 1, 0};
            {
                if (steps) {
                    double[] a = flight(0, 6), b = flight(1, 6);
                    double all = Math.max(0.1, a[1] + line.len + b[1]);
                    out[0] = a[0] + (b[0] - a[0]) * a[1] / all;
                    out[3] = a[0] + (b[0] - a[0]) * (a[1] + line.len) / all;
                } else {
                    for (int e = 0; e < 2; e++) {
                        End end = ends[e];
                        double n = body(e == 0 ? 0 : line.len);
                        double at = 0, slope = 1;
                        if (end.joined) {
                            at = raiseAt(s.nodes[e == 0 ? 0 : s.nodes.length - 1], n);
                            slope = Math.max(1 / 6.0, Math.abs(at - n) / Math.max(1, line.len * 0.45));
                        } else if (n <= 1) {
                            at = end.stairs || !end.approach && !end.square ? n : 0;
                            slope = 0.34;
                        } else if (end.stairs || !end.approach && !end.square) {
                            at = n;
                        } else if (Math.min(free[e], line.len * 0.9) < 16 && n <= GROUND_ROOM * STREET) {
                            // too short to begin the descent on the bridge
                            at = n;
                        } else {
                            // ways side by side come down together, or not at all
                            double room = room(e);
                            for (Plan q : beside(e == 0 ? 0 : line.len)) room = Math.min(room, q.roomNear(s.nodes[e == 0 ? 0 : s.nodes.length - 1]));
                            // a short path that leads up gets steps instead of a ramp
                            double most = !end.approach || foot && link ? 1 : rail ? 1 / 6.0 : foot ? 1 / 3.0 : STREET;
                            slope = clamp(room > 0 ? n / room : most, link ? 0.01 : RAMP, most);
                            // no more than what a street can still climb on the ground
                            if (n - slope * room > GROUND_ROOM * STREET && room > 1) slope = Math.min(1, (n - GROUND_ROOM * STREET) / room);
                            at = Math.max(0, n - slope * room);
                        }
                        out[3 * e] = at;
                        out[3 * e + 1] = slope;
                    }
                }
                if (steps)
                    for (int e = 0; e < 2; e++) {
                        double in = 0;
                        for (OsmStructure o : OsmBridgeBuilder.this.at(s.nodes[e == 0 ? 0 : s.nodes.length - 1])) {
                            if (o.osmId == s.osmId || !isRoadway(o)) continue;
                            Plan p = plan(o, List.of());
                            for (double q = 0; q < line.len * 0.5; q += 0.5) {
                                double[] g = line.at(e == 0 ? q : line.len - q, 0), h = p.line.project(g[0], g[1]);
                                if (h[0] > p.deckHw + 0.4 || Math.abs(h[3]) > 0.3) break;
                                in = Math.max(in, q);
                            }
                        }
                        out[3 * e + 2] = in;
                    }
            }
            return out;
        }

        /** Height where a flight of stairs ends in this direction, and how far away that is. */
        private double[] flight(int end, int hops) {
            OsmNode n = s.nodes[end == 0 ? 0 : s.nodes.length - 1];
            Plan next = null;
            boolean street = false;
            for (OsmStructure o : OsmBridgeBuilder.this.at(n)) {
                if (o.osmId == s.osmId) continue;
                if (isRoadway(o)) return new double[] {raiseAt(n, 0), 0};
                if (isTerrace(o)) {
                    Plan p = plan(o, List.of());
                    double g = groundAt(n.lat, n.lon);
                    return new double[] {Double.isNaN(g) ? p.up : p.top(p.line.project(n.lat, n.lon)[1]) - g, 0};
                }
                if (!isSteps(o)) street |= isSurface(o);
                else if (next == null && (isDeck(o) || isSurface(o)) && !o.buildingPassage) next = plan(o, List.of());
            }
            if (next == null || street || hops <= 0) return new double[] {0, 0};
            int in = same(next.s.nodes[0], n) ? 0 : 1;
            double[] r = next.flight(1 - in, hops - 1);
            return new double[] {r[0], r[1] + next.line.len};
        }

        /** Height of the deck above its ground line. */
        double raise(double at) {
            double[] h = heights();
            double a = h[0], b = h[3], len = Math.max(0.1, line.len);
            if (steps) {
                double from = h[2], to = len - h[5];
                return a + (b - a) * clamp((at - from) / Math.max(0.5, to - from), 0, 1);
            }
            if (follows()) return a + (b - a) * at / len;
            double t = 2 * at / len - 1, r = body(at);
            if (look == BridgeStructure.HUMPBACK && !ends[0].joined && !ends[1].joined) return Math.min(r, len / 5) * (1 - t * t);
            r = a < r ? Math.min(r, a + h[1] * at) : Math.max(r, a - h[1] * at);
            r = b < r ? Math.min(r, b + h[4] * (len - at)) : Math.max(r, b - h[4] * (len - at));
            if (look == BridgeStructure.ROPE || look == BridgeStructure.SIMPLE_SUSPENSION) r = Math.max(Math.min(r, 2), r - Math.min(8, len / 10) * (1 - t * t));
            return r;
        }

        double top(double at) {
            return terrace ? floor(at) : base(at) + raise(at);
        }

        /** A platform lies one step above the track beside it, a square at the height of the bridge it belongs to. */
        private double floor(double at) {
            double f = clamp(at / LEVEL, 0, lifts - 1);
            int i = (int) Math.min(lifts - 2, Math.floor(f));
            if (i < 0) return floorAt(0);
            double a = floorAt(i), b = floorAt(i + 1);
            return a + (b - a) * (f - i);
        }

        private double floorAt(int i) {
            return memo(kept, LIFTS + i, () -> floorBeside(i));
        }

        private double floorBeside(int i) {
            double at = Math.min(line.len, i * LEVEL), best = 1e9, y = base(at) + up;
            double[] here = line.at(at, 0);
            for (Plan q : mates(at)) {
                if (q.up != up && !q.follows()) continue;
                double[] h = q.line.project(here[0], here[1]);
                double gap = h[0] + Math.max(0, Math.abs(h[3]) - 0.3) - hw - q.deckHw + (q.rail || !"platform".equals(s.subType) ? 0 : 20);
                if (gap < best && gap < 30) {
                    best = gap;
                    y = q.top(h[1]);
                }
            }
            return y + ("platform".equals(s.subType) ? 1 : 0);
        }

        /** Stairs, and paths that are too steep for a ramp. */
        boolean stepped(double at) {
            return steps || foot && !low() && slope(at) > 0.5;
        }

        /** Upper or lower end of the step in a column of stairs. */
        int tread(double at, boolean upper) {
            double a = top(Math.max(0, at - 0.5)), b = top(Math.min(line.len, at + 0.5));
            return OsmBridgeBuilder.floor(upper ? Math.max(a, b) : Math.min(a, b));
        }

        double slope(double at) {
            double a = Math.max(0, at - 1), b = Math.min(line.len, at + 1);
            return b - a < 0.2 ? 0 : Math.abs(top(b) - top(a)) / (b - a);
        }

        // ── mapped supports ───────────────────────────────────────────

        /** Stations of the {@code bridge:support} objects around a place: 0 all but abutments, 1 pylons only. */
        double[][] marks(double at) {
            int w = (int) Math.floor(clamp(at, 0, line.len) / MARKS);
            return memo(kept, SUPPORTS + w, () -> marksAt(w));
        }

        private double[][] marksAt(int w) {
            double from = Math.max(0, (w - 1) * MARKS - 20), to = Math.min(line.len, (w + 2) * MARKS + 20);
            double[] box = box(from, to, deckHw + 10);
            List<Double> all = new ArrayList<>(), tall = new ArrayList<>();
            for (OsmStructure o : map(box[0], box[1], box[2], box[3])) {
                // a support can be mapped as a building as well, like the piers of Tower Bridge
                String kind = tag(o, "bridge:support");
                if (kind == null || "abutment".equals(kind) || "no".equals(kind) || !stands(o)) continue;
                double[] h = line.project((o.minLat + o.maxLat) / 2, (o.minLon + o.maxLon) / 2);
                if (h[0] > deckHw + (area ? 1 : 7) || h[1] < 3 || h[1] > line.len - 3) continue;
                all.add(h[1]);
                if ("pylon".equals(kind) || "tower".equals(kind)) tall.add(h[1]);
            }
            return new double[][] {rows(all), rows(tall)};
        }

        /** Supports side by side are one row. */
        private double[] rows(List<Double> in) {
            in.sort(null);
            List<Double> out = new ArrayList<>();
            for (int i = 0, j; i < in.size(); i = j) {
                double sum = 0;
                for (j = i; j < in.size() && in.get(j) - in.get(i) < 6; j++) sum += in.get(j);
                out.add(sum / (j - i));
            }
            return out.stream().mapToDouble(Double::doubleValue).toArray();
        }

        /** Towers of a cable bridge: the mapped ones, else at the given parts of its length. */
        double[] towers(double... parts) {
            return memo(kept, "towers", () -> findTowers(parts));
        }

        private double[] findTowers(double... parts) {
            Set<Double> tall = new java.util.TreeSet<>(), all = new java.util.TreeSet<>();
            for (double q = 0; q <= line.len; q += MARKS) {
                double[][] m = marks(q);
                for (double v : m[1]) tall.add(v);
                for (double v : m[0]) all.add(v);
            }
            Set<Double> use = !tall.isEmpty() ? tall : all.size() <= 2 ? all : Set.of();
            if (use.isEmpty()) return Arrays.stream(parts).map(v -> clear(v * line.len)).toArray();
            return use.stream().mapToDouble(Double::doubleValue).toArray();
        }

        /** The place next to a station where both legs of a tower stand beside the streets below. */
        private double clear(double at) {
            double[] box = box(Math.max(0, at - 30), Math.min(line.len, at + 30), deckHw + 12);
            List<OsmStructure> near = ways(box[0], box[1], box[2], box[3], List.of());
            double best = at;
            int bad = 99;
            for (int q = 0; q <= 24 && bad > 0; q += 3)
                for (int sign = -1; sign <= 1; sign += 2) {
                    double s = at + sign * q;
                    if (s < 4 || s > line.len - 4) continue;
                    int t = 0;
                    for (double side : new double[] {-deckHw - 2, -deckHw - 1, deckHw + 1, deckHw + 2})
                        for (double along : new double[] {-1.5, 0, 1.5}) if (taken(this, s + along, side, near)) t++;
                    if (t < bad) {
                        bad = t;
                        best = s;
                    }
                }
            return best;
        }

        /** The supports before and behind a place. */
        double[] cuts(double at, double span) {
            double[] m = marks(at)[0];
            double lo = 0, hi = line.len;
            if (m.length > 0) {
                for (double v : m) if (v <= at) lo = Math.max(lo, v); else hi = Math.min(hi, v);
                return new double[] {lo, hi};
            }
            int n = Math.max(1, (int) Math.round(line.len / span)), k = (int) clamp(Math.floor(at / line.len * n), 0, n - 1);
            return new double[] {k * line.len / n, (k + 1) * line.len / n};
        }

    }

    /** Highest straight line from one side to the other over the middle. */
    private static double chord(double here, List<Double> left, List<Double> right) {
        double best = here;
        for (int a = 0; a < left.size(); a++) {
            double l = left.get(a);
            if (Double.isNaN(l)) continue;
            for (int b = 0; b < right.size(); b++) {
                double r = right.get(b);
                if (!Double.isNaN(r)) best = Math.max(best, l + (r - l) * (a + 1) / (a + b + 2));
            }
        }
        return best;
    }

    /** Ground line where bridges meet: the same for all of them. */
    private double joint(OsmNode n, double here) {
        int[] d = depth.get();
        if (d[0] > 6) {
            missing.set(true);
            return here;
        }
        d[0]++;
        try {
            return memo(jointBase, nodeKey(n), () -> jointAt(n, here));
        } finally {
            d[0]--;
        }
    }

    private double jointAt(OsmNode n, double here) {
        List<Plan> ends = new ArrayList<>();
        List<Integer> which = new ArrayList<>();
        Plan through = null;
        for (OsmStructure o : at(n)) {
            if (!isRoadway(o)) continue;
            Plan p = plan(o, List.of());
            if (p.ramp()) continue;
            int i = p.line.nodeAt(n);
            if (i > 0 && i < o.nodes.length - 1) {
                if (through == null || o.osmId < through.s.osmId) through = p;
            } else {
                ends.add(p);
                which.add(i == 0 ? 0 : 1);
            }
        }
        double v = here;
        if (through != null) v = through.base(through.line.cum[through.line.nodeAt(n)]);
        else if (ends.size() > 1) {
            int a = 0, b = 1;
            double best = -2;
            for (int i = 0; i < ends.size(); i++)
                for (int j = i + 1; j < ends.size(); j++) {
                    double[] p = ends.get(i).line.outward(which.get(i)), q = ends.get(j).line.outward(which.get(j));
                    double straight = -(p[0] * q[0] + p[1] * q[1]);
                    if (straight > best + 1e-9) { best = straight; a = i; b = j; }
                }
            int most = (int) (WINDOW / SAMPLE);
            List<Double> l = new ArrayList<>(), r = new ArrayList<>();
            ends.get(a).walk(which.get(a), l, most, 12);
            ends.get(b).walk(which.get(b), r, most, 12);
            v = chord(Double.isNaN(here) ? 0 : here, l, r);
        }
        return v;
    }

    /** Height of the decks above their ground line where they meet: that of the highest. */
    private double raiseAt(OsmNode n, double fallback) {
        return memo(jointRaise, nodeKey(n), () -> raiseWhere(n, fallback));
    }

    private double raiseWhere(OsmNode n, double fallback) {
        Plan through = null;
        double top = -1, follow = -1;
        for (OsmStructure o : at(n)) {
            if (!isRoadway(o)) continue;
            Plan p = plan(o, List.of());
            int i = p.line.nodeAt(n);
            if (i > 0 && i < o.nodes.length - 1) {
                if (through == null || o.osmId < through.s.osmId) through = p;
            } else if (p.follows()) follow = Math.max(follow, p.level());
            else top = Math.max(top, p.body(p.line.cum[i]));
        }
        double v = top >= 0 ? top : follow >= 0 ? follow : fallback;
        return through != null ? through.raise(through.line.cum[through.line.nodeAt(n)]) : v;
    }

    /** A row of piers: where it stands, how wide the deck is there, and where its legs are. */
    private static final class Row {
        double at, lo, hi;
        double[] legs = {};
    }

    /** Keys of what a plan keeps per stretch of its line. */
    private static final int SPANS = 0, LIFTS = 1 << 20, SUPPORTS = 2 << 20, MATES = 3 << 20;
    private static final double[] MOVES = {0, 2, -2, 4, -4, 6, -6, 8, -8};

    /** The decks side by side at one place: the way whose piers count, and the extent seen from the way that asks. */
    private static final class Section {
        Plan lead;
        double lo, hi;
    }

    /** Which decks lie beside a way at a station, at the same height and with small gaps only. */
    private Section section(Plan p, double at) {
        double[] here = p.line.at(at, 0), dir = p.line.dir(at);
        double y = p.top(at);
        List<double[]> part = new ArrayList<>();
        List<Plan> who = new ArrayList<>();
        who.add(p);
        part.add(new double[] {-p.deckHw, p.deckHw});
        for (Plan q : p.mates(at)) {
            double[] h = q.line.project(here[0], here[1]);
            if (Math.abs(h[3]) > 0.3 || h[0] > 60) continue;
            double[] g = q.line.at(h[1], 0), d = q.line.dir(h[1]);
            if (Math.abs(d[0] * dir[0] + d[1] * dir[1]) < 0.85 || Math.abs(q.top(h[1]) - y) > 1.6) continue;
            double off = (g[0] - here[0]) * 111320.0 * dir[0] - (g[1] - here[1]) * p.line.mLon * dir[1];
            who.add(q);
            part.add(new double[] {off - q.deckHw, off + q.deckHw});
        }
        Section s = new Section();
        s.lead = p;
        s.lo = -p.deckHw;
        s.hi = p.deckHw;
        boolean[] in = new boolean[who.size()];
        in[0] = true;
        for (boolean more = true; more; ) {
            more = false;
            for (int i = 1; i < in.length; i++) {
                double[] v = part.get(i);
                if (in[i] || v[0] > s.hi + GAP || v[1] < s.lo - GAP) continue;
                in[i] = more = true;
                s.lo = Math.min(s.lo, v[0]);
                s.hi = Math.max(s.hi, v[1]);
                Plan q = who.get(i);
                if (q.hw > s.lead.hw + 0.05 || Math.abs(q.hw - s.lead.hw) <= 0.05 && q.s.osmId < s.lead.s.osmId) s.lead = q;
            }
        }
        return s;
    }

    /** The row of piers next to a station, or null near an end that stands on the ground. */
    private Row row(Plan p, double at, double span) {
        double[] m = p.marks(at)[0];
        double s = Double.NaN, each = 0;
        long key;
        if (m.length > 0) {
            for (double v : m) if (Double.isNaN(s) || Math.abs(v - at) < Math.abs(s - at)) s = v;
            key = -1 - Math.round(s * 4);
        } else {
            int n = Math.max(1, (int) Math.round(p.line.len / span));
            each = p.line.len / n;
            double first = p.ends[0].joined ? 0.5 : 1;
            int k = (int) Math.round(at / each - first);
            s = (k + first) * each;
            if (k < 0 || s > p.line.len - (p.ends[1].joined ? 0.4 : 0.6) * each) return null;
            key = k * 64L + (int) Math.min(63, span);
        }
        double where = s, apart = each;
        return memo(p.kept, "row " + key, () -> row(p, where, apart, key < 0));
    }

    private Row row(Plan p, double s, double each, boolean mapped) {
        double[] g = p.line.at(s, 0);
        double m = (p.deckHw + 40) / 111320.0, n = m * 111320.0 / p.line.mLon;
        List<OsmStructure> near = ways(g[0] - m, g[0] + m, g[1] - n, g[1] + n, List.of());
        Row best = null;
        int bad = 99;
        for (double move : MOVES) {
            if (Math.abs(move) > each * 0.35) break;
            Row r = new Row();
            r.at = s + move;
            Section c = p.area ? null : section(p, r.at);
            r.lo = c == null ? -p.hw : c.lo;
            r.hi = c == null ? p.hw : c.hi;
            double w = r.hi - r.lo, mid = (r.lo + r.hi) / 2;
            int legs = w <= 13 ? 1 : 1 + (int) Math.ceil((w - 4) / 10);
            r.legs = new double[legs];
            for (int i = 0; i < legs; i++) r.legs[i] = legs == 1 ? mid : r.lo + 2 + (w - 4) * i / (legs - 1);
            int t = 0;
            for (double l : r.legs) if (taken(p, r.at, l, near)) t++;
            if (t < bad) {
                bad = t;
                best = r;
            }
            // where the map shows the support, it stands
            if (t == 0 || mapped) break;
        }
        if (bad == 0 || mapped) return best;
        // something passes below wherever the row stands: the legs step aside, at worst beside the bridge
        List<Double> legs = new ArrayList<>();
        for (double l : best.legs) {
            if (!taken(p, best.at, l, near)) {
                legs.add(l);
                continue;
            }
            double up = Double.NaN, down = Double.NaN;
            for (double q = 1; q <= best.hi + REACH - l && Double.isNaN(up); q++) if (!taken(p, best.at, l + q, near)) up = l + q;
            for (double q = 1; q <= l - best.lo + REACH && Double.isNaN(down); q++) if (!taken(p, best.at, l - q, near)) down = l - q;
            boolean inside = !Double.isNaN(up) && up <= best.hi - 1 || !Double.isNaN(down) && down >= best.lo + 1;
            if (best.legs.length == 1 && !inside) {
                // astride the street
                if (!Double.isNaN(up)) legs.add(up);
                if (!Double.isNaN(down)) legs.add(down);
            } else if (Double.isNaN(down) || !Double.isNaN(up) && up - l <= l - down) {
                if (!Double.isNaN(up)) legs.add(up);
            } else legs.add(down);
        }
        legs.sort(null);
        for (int i = legs.size() - 1; i > 0; i--) if (legs.get(i) - legs.get(i - 1) < 3) legs.remove(i);
        best.legs = legs.stream().mapToDouble(Double::doubleValue).toArray();
        return best;
    }

    /** True when a street, a track or a lower bridge runs where a pier would stand. */
    private boolean taken(Plan p, double at, double off, List<OsmStructure> near) {
        double[] g = p.line.at(at, off);
        double top = p.top(at);
        for (OsmStructure o : near) {
            if (o.osmId == p.s.osmId || o.outlineRing != null || g[0] < o.minLat - 4e-4 || g[0] > o.maxLat + 4e-4) continue;
            double hw = ways.halfWidth(o);
            if (isDeck(o)) {
                if (o.distanceToLine(g[0], g[1]) > hw + 3.5) continue;
                Plan q = plan(o, List.of());
                double[] h = q.line.project(g[0], g[1]);
                if (h[0] <= q.deckHw + 1.6 && q.top(h[1]) < top - 3) return true;
            } else if (isSurface(o) && !isSteps(o) && o.distanceToLine(g[0], g[1]) <= hw + 0.9) return true;
        }
        return false;
    }

    // ================================================================
    // ONE CHUNK
    // ================================================================

    private static final int LANE = 0, MEDIAN = 1, RIM = 2, BESIDE = 3;

    /** One deck in one column. */
    private static final class Deck {
        Plan p;
        /** Distance from the middle, station, signed offset, exact height, metres beyond the edge of the deck. */
        double d, at, off, y, over;
        int top, role;
        boolean lip, open;
        /** Structure that stands here, and the station on the way or outline that carries it. */
        BridgeStructure look;
        double t, len;
        Plan span, lead;
        double leadAt, leadOff;
        OsmStructure owner;
        /**
         * The way whose surface this deck's top course shows, when the deck comes
         * from a bridge outline and a carriageway lies inside it. Null otherwise.
         */
        OsmStructure pave;
        /** Neighbours in Direction order (N, E, S, W) with a railing at the same height. */
        final boolean[] link = new boolean[4];
        /** True when the way runs along x here. */
        boolean alongX;
    }

    private static final Deck[] EMPTY = new Deck[0];
    private static final int[] DX = {0, 1, 0, -1}, DZ = {-1, 0, 1, 0};
    private static final int M = 2, SIZE = 16 + 2 * M;
    private static final int NONE = 0, STREET_RAMP = 1, SHOULDER = 2, FILL = 3;

    /** A street or track on the ground that climbs to a bridge. */
    private final class Climb {
        final OsmStructure s;
        final Line l;
        final boolean rail;
        final double hw;
        /** Height above the ground and fall per metre at each of its nodes, or null. */
        final double[][] v;
        final Map<Integer, Double> level = new HashMap<>();

        Climb(OsmStructure s, Line l, boolean rail) {
            this.s = s;
            this.l = l;
            this.rail = rail;
            hw = ways.halfWidth(s) + (ways.pavement(s) ? 1.5 : 0);
            v = new double[l.nodes.length][];
        }

        /** Height above the ground at a projected place. */
        double rise(double[] h) {
            int k = (int) h[4];
            double seg = l.cum[k + 1] - l.cum[k], r = 0;
            if (v[k] != null) r = v[k][0] - v[k][1] * h[5] * seg;
            if (v[k + 1] != null) r = Math.max(r, v[k + 1][0] - v[k + 1][1] * (1 - h[5]) * seg);
            return Math.max(0, r);
        }
    }

    /** The bridges and ramps of one chunk. */
    final class Chunk {
        private final int cx, cz;
        private final Deck[][][] decks = new Deck[SIZE][SIZE][];
        private final double[][] lat = new double[SIZE][SIZE], lon = new double[SIZE][SIZE];
        /** Ramps on the ground: exact height, and what the column is. */
        private final double[][] ramp = new double[SIZE][SIZE];
        private final int[][] kind = new int[SIZE][SIZE];
        private final boolean[][] lips = new boolean[SIZE][SIZE], tracks = new boolean[SIZE][SIZE];
        private final List<Plan> plans = new ArrayList<>(), areas = new ArrayList<>();
        private final List<OsmStructure> surface = new ArrayList<>();
        private final Map<OsmStructure, Line> lines = new HashMap<>();
        private final Map<Plan, Map<Integer, Section>> sections = new HashMap<>();
        private final Set<Long> flights = new HashSet<>(), lifted = new HashSet<>();
        private boolean any, ramps;
        private List<OsmStructure> more = List.of();

        private Chunk(int cx, int cz, List<OsmStructure> all) {
            this.cx = cx;
            this.cz = cz;
            boolean some = false;
            double[] box = {90, -90, 180, -180};
            for (OsmStructure s : all) {
                some |= isDeck(s);
                if (!isDeck(s) && !isGround(s)) continue;
                box = new double[] {Math.min(box[0], s.minLat), Math.max(box[1], s.maxLat), Math.min(box[2], s.minLon), Math.max(box[3], s.maxLon)};
            }
            if (!some) return;
            rough.get().clear();
            missing.set(false);
            Set<Long> known = new HashSet<>();
            if (index != null) {
                double[] g = tdf.toGeo(cx + 8, cz + 8);
                if (g == null) return;
                double m = 0.0015, n = m / Math.max(0.1, Math.cos(Math.toRadians(g[1])));
                for (OsmStructure s : index.getStructuresForChunk(Math.max(box[0], g[1] - m), Math.min(box[1], g[1] + m), Math.max(box[2], g[0] - n), Math.min(box[3], g[0] + n), config)) known.add(s.osmId);
            }
            more = new ArrayList<>();
            for (OsmStructure s : all) if ((isDeck(s) || isGround(s)) && !known.contains(s.osmId)) more.add(s);
            others.set(more);
            List<OsmStructure> list = new ArrayList<>(all.size());
            for (OsmStructure s : all) {
                OsmStructure b = linked(s);
                list.add(b);
                if (b != s) lifted.add(s.osmId);
            }
            for (OsmStructure s : list) if (isSurface(s) && stands(s)) surface.add(s);
            for (int i = 0; i < SIZE; i++)
                for (int j = 0; j < SIZE; j++) {
                    double[] g = tdf.toGeo(cx + i - M, cz + j - M);
                    if (g == null || Double.isNaN(g[0]) || Double.isNaN(g[1])) return;
                    lon[i][j] = g[0];
                    lat[i][j] = g[1];
                }
            double a = 90, b = -90, c = 180, d = -180;
            for (int i = 0; i < SIZE; i += SIZE - 1)
                for (int j = 0; j < SIZE; j += SIZE - 1) {
                    a = Math.min(a, lat[i][j]);
                    b = Math.max(b, lat[i][j]);
                    c = Math.min(c, lon[i][j]);
                    d = Math.max(d, lon[i][j]);
                }
            // ramps on the ground reach this far from the end of a bridge
            double m = (GROUND_ROOM + 16) / 111320.0, n = m / Math.max(0.1, Math.cos(Math.toRadians(a)));
            for (OsmStructure s : list)
                if (isDeck(s) && stands(s) && s.maxLat >= a - m && s.minLat <= b + m && s.maxLon >= c - n && s.minLon <= d + n) {
                    Plan p = plan(s, list);
                    if (p.area && !p.terrace) areas.add(p); else plans.add(p);
                }
            areas.removeIf(this::alone);
            stairs(list, a - m / 3, b + m / 3, c - n / 3, d + n / 3);
            if (plans.isEmpty()) return;
            any = true;
            for (int i = 0; i < SIZE; i++) for (int j = 0; j < SIZE; j++) decks[i][j] = column(i, j);
            debugPlans();
            for (int i = 1; i < SIZE - 1; i++) for (int j = 1; j < SIZE - 1; j++) for (Deck k : decks[i][j]) if (k.role != BESIDE) rim(i, j, k);
            for (int i = M; i < SIZE - M; i++) for (int j = M; j < SIZE - M; j++) for (Deck k : decks[i][j]) if (k.role == RIM) links(i, j, k);
            climbs();
            // half a step in front of every whole one, so that slopes can be walked without jumping
            for (int i = M; i < SIZE - M; i++)
                for (int j = M; j < SIZE - M; j++) {
                    for (Deck k : decks[i][j]) k.lip = (k.role == LANE || k.role == MEDIAN) && !k.p.steps && !(k.p.rail && k.role == LANE) && stepUp(i, j, k.top) && !k.p.stepped(k.at);
                    lips[i][j] = (kind[i][j] == STREET_RAMP || kind[i][j] == FILL) && !tracks[i][j] && stepUp(i, j, floor(ramp[i][j]));
                }
        }

        /** True when the way goes on one block higher next to a column. */
        private boolean stepUp(int i, int j, int top) {
            for (int q = 0; q < 4; q++) {
                int x = i + DX[q], z = j + DZ[q];
                if ((kind[x][z] == STREET_RAMP || kind[x][z] == FILL) && floor(ramp[x][z]) == top + 1) return true;
                for (Deck o : decks[x][z]) if ((o.role == LANE || o.role == MEDIAN || o.open) && !o.p.steps && o.top == top + 1) return true;
            }
            return false;
        }

        /** An outline without a single way on it is all there is of that bridge: then it is the deck. */
        private boolean alone(Plan area) {
            double[] box = {area.s.minLat, area.s.maxLat, area.s.minLon, area.s.maxLon};
            for (OsmNode n : area.s.outlineRing) {
                box[0] = Math.min(box[0], n.lat);
                box[1] = Math.max(box[1], n.lat);
                box[2] = Math.min(box[2], n.lon);
                box[3] = Math.max(box[3], n.lon);
            }
            for (OsmStructure o : ways(box[0], box[1], box[2], box[3], List.of())) if (isRoadway(o) && carries(area, new Line(o.nodes))) return false;
            plans.add(area);
            return true;
        }

        /** Stairs that lead up to a bridge belong to it, tagged as a bridge or not. */
        private void stairs(List<OsmStructure> list, double a, double b, double c, double d) {
            List<OsmStructure> all = new ArrayList<>();
            for (OsmStructure s : surface) if (isSteps(s) && !s.buildingPassage) all.add(s);
            if (all.isEmpty()) return;
            Set<Long> up = new HashSet<>(), ground = new HashSet<>();
            for (OsmStructure s : list) if ((isRoadway(s) || isTerrace(s)) && stands(s)) for (OsmNode q : s.outlineRing == null ? s.nodes : s.outlineRing) up.add(nodeKey(q));
            for (OsmStructure s : surface) if (!isSteps(s)) for (OsmNode q : s.nodes) ground.add(nodeKey(q));
            for (boolean more = true; more; ) {
                more = false;
                for (OsmStructure s : all) {
                    long p = nodeKey(s.nodes[0]), q = nodeKey(s.nodes[s.nodes.length - 1]);
                    if (flights.contains(s.osmId) || !up.contains(p) && !up.contains(q)) continue;
                    more = true;
                    flights.add(s.osmId);
                    if (!ground.contains(p)) up.add(p);
                    if (!ground.contains(q)) up.add(q);
                    if (s.maxLat >= a && s.minLat <= b && s.maxLon >= c && s.minLon <= d) plans.add(plan(s, list));
                }
            }
        }

        // ── which decks lie over a column ─────────────────────────────

        private Deck[] column(int i, int j) {
            List<Deck> hits = new ArrayList<>();
            double la = lat[i][j], lo = lon[i][j];
            for (Plan p : plans) {
                double w = p.deckHw + EDGE + REACH, m = (w + 13) / 111320.0, n = m / Math.max(0.1, Math.cos(Math.toRadians(la)));
                if (la < p.s.minLat - m || la > p.s.maxLat + m || lo < p.s.minLon - n || lo > p.s.maxLon + n) continue;
                double[] q = p.line.project(la, lo);
                if (p.area) {
                    // in the shape of its outline
                    if (!inRing(p.s.outlineRing, la, lo)) continue;
                    q[0] = Math.min(q[0], p.deckHw - 0.1);
                    q[3] = 0;
                }
                if (q[0] > w) continue;
                End end = q[3] < 0 ? p.ends[0] : q[3] > 0 ? p.ends[1] : null;
                // a footbridge that ends at a wall leads through it
                if (end != null && end.house && Math.abs(q[3]) <= 2 && Math.hypot(q[0], 0) <= Math.hypot(p.deckHw * 0.8, 2)) q[0] = Math.sqrt(Math.max(0, q[0] * q[0] - q[3] * q[3]));
                else if (end != null && Math.abs(q[3]) > 0.3 && (!end.joined || q[0] > p.deckHw)) continue;
                Deck k = new Deck();
                k.p = p;
                k.d = q[0];
                k.at = q[1];
                k.off = q[2];
                k.over = q[0] - p.deckHw;
                k.y = p.top(q[1]);
                hits.add(k);
            }
            if (hits.isEmpty()) return EMPTY;
            hits.sort(Comparator.comparingDouble((Deck k) -> k.y).thenComparingLong(k -> k.p.s.osmId));
            List<Deck> out = new ArrayList<>();
            for (int from = 0, to; from < hits.size(); from = to) {
                for (to = from + 1; to < hits.size() && hits.get(to).y - hits.get(to - 1).y <= 2.5; ) to++;
                Deck k = merge(la, lo, hits.subList(from, to));
                if (k != null) out.add(k);
            }
            return out.toArray(EMPTY);
        }

        /** Ways at one height make one deck: the way that reaches furthest over the column gives the surface. */
        private Deck merge(double la, double lo, List<Deck> group) {
            Deck k = null;
            for (Deck h : group) if (k == null || h.over < k.over - 1e-6) k = h;
            if (k.over <= 0) k.role = LANE;
            else if (k.over <= EDGE) k.role = MEDIAN;
            else {
                k.role = BESIDE;
                for (Deck h : group)
                    if (h != k && k.over + h.over <= GAP && !k.p.steps && !h.p.steps && Math.abs(h.y - k.y) <= 1.6 && opposite(la, lo, k, h)) k.role = MEDIAN;
            }
            // a path beside a road is part of the bridge that carries the road
            Plan own = k.p, lead = own.steps || own.area ? own : sections.computeIfAbsent(own, q -> new HashMap<>())
                .computeIfAbsent((int) Math.floor(k.at), q -> section(own, Math.min(own.line.len, q + 0.5))).lead;
            double[] on = lead == own ? new double[] {0, k.at, k.off} : lead.line.project(la, lo);
            k.owner = own.s;
            k.look = lead.look;
            k.span = k.lead = lead;
            k.t = k.leadAt = on[1];
            k.leadOff = on[2];
            k.len = lead.line.len;
            for (Plan a : areas) {
                // a walkway on another level is not part of the deck that the outline shows
                if (own.steps || own.area || a.s.layer != 0 && own.up != a.up && !own.link || !carries(a, own.line)) continue;
                double[] q = a.line.project(la, lo);
                if (k.role == BESIDE && k.over < 12 && inRing(a.s.outlineRing, la, lo)) k.role = MEDIAN;
                if (a.tagged == null && !a.supported() || q[0] > a.hw + 8 || Math.abs(q[3]) > 0.5) continue;
                // the way's own tag comes before that of the outline around it
                boolean plain = lead.tagged == null || lead.tagged == BridgeStructure.VIADUCT || lead.tagged == BridgeStructure.BEAM || lead.tagged == a.tagged;
                if (!plain) continue;
                if (a.tagged != null) k.look = a.look;
                k.span = k.lead = a;
                k.t = k.leadAt = q[1];
                k.leadOff = q[2];
                k.len = a.line.len;
            }
            if (k.role == BESIDE && k.over > REACH) return null;
            // Ways at one height are ONE deck, and the widest of them owns it. On a
            // bridge outline (man_made=bridge, area=yes) that is the outline itself,
            // which has no street material of its own - so remember the carriageway
            // among the group and let it supply the top course. See deck().
            k.pave = null;
            double paveRank = -1;
            for (Deck h : group) {
                if (h.p.area || h.p.foot || h.p.rail || h.p.steps) continue;
                if (!isRoadway(h.p.s)) continue;
                double rank = OsmLayerRules.surfaceRoadRank(h.p.s.type, h.p.s.subType,
                        h.p.s.layer, h.p.s.hasValidLayerContext);
                if (k.pave == null || rank > paveRank) { paveRank = rank; k.pave = h.p.s; }
            }
            k.top = k.p.rail ? (int) Math.floor(k.y + 0.51) : k.p.stepped(k.at) ? k.p.tread(k.at, true) : floor(k.y);
            return k;
        }

        /** True when a way runs over the bridge that an outline shows. */
        private boolean carries(Plan area, Line way) {
            double[] mid = way.at(way.len / 2, 0);
            if (inRing(area.s.outlineRing, mid[0], mid[1])) return true;
            // a long way over a short outline: only a part of it belongs to that bridge
            for (double part : new double[] {0.5, 0.25, 0.75}) {
                double[] c = area.line.at(area.line.len * part, 0), h = way.project(c[0], c[1]);
                double[] g = way.at(h[1], 0);
                if (h[0] <= area.hw && Math.abs(h[3]) < 0.1 && inRing(area.s.outlineRing, g[0], g[1])) return true;
            }
            return false;
        }

        private boolean opposite(double la, double lo, Deck a, Deck b) {
            double[] p = a.p.line.at(a.at, 0), q = b.p.line.at(b.at, 0);
            double c = Math.cos(Math.toRadians(la));
            return (p[0] - la) * (q[0] - la) + (p[1] - lo) * c * (q[1] - lo) * c < 0;
        }

        private Deck like(int i, int j, double top) {
            for (Deck k : decks[i][j]) if (k.role != BESIDE && Math.abs(k.top - top) <= 2) return k;
            return null;
        }

        /** The outermost columns of a deck carry the railing, unless the way goes on there. */
        private void rim(int i, int j, Deck k) {
            double gx = station(i + 1, j, k) - station(i - 1, j, k), gz = station(i, j + 1, k) - station(i, j - 1, k);
            k.alongX = Math.abs(gx) >= Math.abs(gz);
            boolean edge = false;
            for (int q = 0; q < 4 && !edge; q++) {
                int x = i + DX[q], z = j + DZ[q];
                if (like(x, z, k.top) != null) continue;
                double[] h = k.p.line.project(lat[x][z], lon[x][z]);
                End end = h[3] < -0.3 ? k.p.ends[0] : h[3] > 0.3 ? k.p.ends[1] : null;
                edge = end == null || k.over > 0 || !end.approach && !end.stairs && !end.square && !end.house;
            }
            if (!edge) return;
            k.role = RIM;
            for (OsmStructure o : k.p.openings) {
                double[] h = line(o).project(lat[i][j], lon[i][j]);
                if (h[0] <= Math.max(1.2, ways.halfWidth(o))) k.open = true;
            }
        }

        private double station(int i, int j, Deck k) {
            return k.p.line.project(lat[i][j], lon[i][j])[1];
        }

        private void links(int i, int j, Deck k) {
            for (int q = 0; q < 4; q++)
                for (Deck o : decks[i + DX[q]][j + DZ[q]]) if (o.role == RIM && !o.open && o.top == k.top) k.link[q] = true;
        }

        private Line line(OsmStructure s) {
            return lines.computeIfAbsent(s, o -> new Line(o.nodes));
        }

        // ── ramps on the streets that lead up ─────────────────────────

        /** Streets and tracks climb to the height of the bridge they run into; side streets climb with them. */
        private void climbs() {
            Map<Long, List<Object[]>> net = new HashMap<>();
            for (OsmStructure s : surface) {
                if (isSteps(s) || s.buildingPassage) continue;
                Line l = line(s);
                for (int i = 0; i < s.nodes.length; i++) net.computeIfAbsent(nodeKey(s.nodes[i]), q -> new ArrayList<>()).add(new Object[] {l, i, isTrack(s), isFoot(s)});
            }
            // node -> height and how fast it falls, for streets and for tracks
            Map<Long, double[]> high = new HashMap<>(), rails = new HashMap<>();
            PriorityQueue<Object[]> todo = new PriorityQueue<>((p, q) -> Double.compare(((double[]) q[1])[0], ((double[]) p[1])[0]));
            for (Plan p : plans) {
                if (p.steps || p.area) continue;
                for (int i = 0; i < p.s.nodes.length; i++) {
                    OsmNode n = p.s.nodes[i];
                    List<Object[]> on = net.get(nodeKey(n));
                    if (on == null || on.stream().noneMatch(o -> (boolean) o[2] == p.rail)) continue;
                    double at = p.line.cum[i], ground = smoothGround(n.lat, n.lon), v = p.top(at) - (Double.isNaN(ground) ? p.base(at) : ground);
                    // a path that meets a footbridge in its middle, on a platform say, climbs as steeply as one can walk
                    boolean steep = p.foot && i > 0 && i < p.s.nodes.length - 1 && on.stream().allMatch(o -> (boolean) o[3]);
                    if (v > 0.4) todo.add(new Object[] {nodeKey(n), new double[] {v, Math.max(v / GROUND_ROOM, steep ? 0.5 : p.rail && v <= TRACK * GROUND_ROOM ? TRACK : STREET)}, p.rail});
                }
            }
            while (!todo.isEmpty()) {
                Object[] e = todo.poll();
                boolean rail = (boolean) e[2];
                Map<Long, double[]> seen = rail ? rails : high;
                double[] v = (double[]) e[1], had = seen.get((long) e[0]);
                if (had != null && had[0] >= v[0] - 1e-6) continue;
                seen.put((long) e[0], v);
                for (Object[] o : net.getOrDefault((long) e[0], List.of())) {
                    if ((boolean) o[2] != rail) continue;
                    Line l = (Line) o[0];
                    int i = (int) o[1];
                    for (int q = i - 1; q <= i + 1; q += 2) {
                        if (q < 0 || q >= l.nodes.length) continue;
                        double w = v[0] - Math.abs(l.cum[q] - l.cum[i]) * v[1];
                        if (w > 0.05) todo.add(new Object[] {nodeKey(l.nodes[q]), new double[] {w, v[1]}, rail});
                    }
                }
            }
            if (high.isEmpty() && rails.isEmpty()) return;
            // per column the ramps that come near it: height, metres beyond the edge, direction to the middle, rank, track
            List<List<double[]>> near = new ArrayList<>();
            for (int i = 0; i < SIZE * SIZE; i++) near.add(null);
            List<Climb> climbs = new ArrayList<>();
            for (OsmStructure s : surface) {
                if (isSteps(s) || s.buildingPassage) continue;
                Climb c = new Climb(s, line(s), isTrack(s));
                boolean up = false;
                for (int i = 0; i < c.v.length; i++) up |= (c.v[i] = (c.rail ? rails : high).get(nodeKey(c.l.nodes[i]))) != null;
                if (up) climbs.add(c);
            }
            for (Climb c : climbs) {
                OsmStructure s = c.s;
                Line l = c.l;
                boolean rail = c.rail;
                double hw = c.hw, wide = (hw + GAP) / 111320.0;
                // the way that gives the surface gives the height as well
                int rank = rail ? 1_000_000 : OsmLayerRules.surfaceRoadRank(s.type, s.subType, s.layer, s.hasValidLayerContext);
                Map<Integer, Double> smooth = new HashMap<>();
                for (int i = 0; i < SIZE; i++)
                    for (int j = 0; j < SIZE; j++) {
                        double la = lat[i][j], lo = lon[i][j];
                        if (la < s.minLat - wide || la > s.maxLat + wide) continue;
                        double[] h = l.project(la, lo);
                        if (h[0] > hw + GAP || Math.abs(h[3]) > 0.3 && h[0] > hw) continue;
                        if (c.rise(h) <= 0.05) continue;
                        int part = (int) Math.floor(h[1] / 4);
                        double t = h[1] / 4 - part, r = level(c, part, climbs) * (1 - t) + level(c, part + 1, climbs) * t;
                        // behind the end of the way, where the next one goes on, the ramp keeps falling
                        if (Math.abs(h[3]) > 0.3) r -= Math.abs(h[3]) * 0.5;
                        if (r <= 0.05) continue;
                        double[] g = l.at(h[1], 0);
                        int from = (int) Math.floor(h[1]);
                        double a = smooth.computeIfAbsent(from, q -> smoothAt(l, q)), b = smooth.computeIfAbsent(from + 1, q -> smoothAt(l, q));
                        double own = tdf.classify(cx + i - M, cz + j - M).surfaceY, mid = a + (b - a) * (h[1] - from);
                        // level from side to side where the ramp is high, like the street itself where it is low
                        double y = own + (Double.isNaN(mid) ? 0 : (mid - own) * Math.min(1, r / 2)) + r;
                        if (y <= own + 0.05) continue;
                        if (near.get(i * SIZE + j) == null) near.set(i * SIZE + j, new ArrayList<>());
                        near.get(i * SIZE + j).add(new double[] {y, h[0] - hw, (g[1] - lo) * l.mLon, (g[0] - la) * 111320.0, rank, rail ? 1 : 0});
                    }
            }
            for (int i = 0; i < SIZE; i++)
                for (int j = 0; j < SIZE; j++) {
                    List<double[]> all = near.get(i * SIZE + j);
                    if (all == null) continue;
                    double[] best = null;
                    for (double[] q : all)
                        if (best == null || q[1] <= 0 && (best[1] > 0 || q[4] > best[4] || q[4] == best[4] && q[1] < best[1]) || q[1] > 0 && best[1] > 0 && q[1] < best[1]) best = q;
                    int what = best[1] <= 0 ? STREET_RAMP : best[1] <= 1.1 ? SHOULDER : NONE;
                    if (best[1] > 0)
                        for (double[] q : all)
                            if (q != best && q[1] + best[1] <= GAP && q[2] * best[2] + q[3] * best[3] < 0 && Math.abs(q[0] - best[0]) <= 2) what = FILL;
                    if (what == NONE) continue;
                    // a deck in the same column has the last word
                    boolean free = true;
                    for (Deck k : decks[i][j]) if (k.role != BESIDE && k.top - floor(best[0]) <= LOW) free = false;
                    if (!free) continue;
                    ramps = true;
                    kind[i][j] = what;
                    ramp[i][j] = best[0];
                    tracks[i][j] = best[5] > 0;
                }
        }

        /** Height of a ramp, no lower than the ramps and bridges beside it as long as it has some height of its own: tracks side by side come down together. */
        private double level(Climb c, int part, List<Climb> all) {
            Double had = c.level.get(part);
            if (had != null) return had;
            double at = Math.min(c.l.len, part * 4);
            double[] here = c.l.at(at, 0), dir = c.l.dir(at);
            double own = c.rise(c.l.project(here[0], here[1])), ground = Double.NaN;
            List<double[]> row = new ArrayList<>();
            row.add(new double[] {-c.hw, c.hw, own, 1});
            for (Climb o : all) {
                // a path follows the road beside it, a road never follows a path
                if (o == c || o.rail != c.rail || !isFoot(c.s) && isFoot(o.s)) continue;
                double[] h = beside(o.l, here, dir);
                if (h != null) row.add(new double[] {h[0] - o.hw, h[0] + o.hw, o.rise(o.l.project(here[0], here[1])), 0});
            }
            for (Plan p : plans) {
                if (p.steps || p.area || p.rail != c.rail || !isFoot(c.s) && p.foot) continue;
                double[] h = beside(p.line, here, dir);
                if (h == null) continue;
                if (Double.isNaN(ground)) ground = smoothGround(here[0], here[1]);
                row.add(new double[] {h[0] - p.deckHw, h[0] + p.deckHw, p.top(h[1]) - ground, 0});
            }
            for (boolean more = row.size() > 1; more; ) {
                more = false;
                for (double[] a : row)
                    for (double[] b : row) {
                        double w = Math.min(a[3], clamp((GAP - Math.max(0, Math.max(b[0] - a[1], a[0] - b[1]))) / 2, 0, 1));
                        if (w > b[3] + 1e-6) {
                            b[3] = w;
                            more = true;
                        }
                    }
            }
            double r = own;
            for (double[] a : row) if (a[2] > own) r = Math.max(r, own + Math.min(a[2] - own, own) * a[3]);
            c.level.put(part, r);
            return r;
        }

        /** Offset and station of a way that runs side by side with a place on another one, or null. */
        private double[] beside(Line o, double[] here, double[] dir) {
            double[] h = o.project(here[0], here[1]);
            if (Math.abs(h[3]) > 0.3 || h[0] > 60) return null;
            double[] g = o.at(h[1], 0), d = o.dir(h[1]);
            if (Math.abs(d[0] * dir[0] + d[1] * dir[1]) < 0.85) return null;
            return new double[] {(g[0] - here[0]) * 111320.0 * dir[0] - (g[1] - here[1]) * o.mLon * dir[1], h[1]};
        }

        private double smoothAt(Line l, int station) {
            double[] g = l.at(Math.min(l.len, station), 0);
            return smoothGround(g[0], g[1]);
        }

        // ── answers for the other generators ──────────────────────────

        boolean any() {
            return any;
        }

        /** Ground of a column with the ramp that lies on it. */
        int ground(int lx, int lz, int ground) {
            return onRamp(lx, lz) ? Math.max(ground, floor(ramp[lx + M][lz + M])) : ground;
        }

        /** Height of a track in a column next to one at the height {@code here}: on a bridge, on a ramp or on the ground. */
        int track(int lx, int lz, int ground, int here) {
            if (any) for (Deck k : decks[lx + M][lz + M]) if (k.role != BESIDE && k.p.rail && Math.abs(k.top - here) <= 1) return k.top;
            return ground(lx, lz, ground);
        }

        boolean onRamp(int lx, int lz) {
            return ramps && kind[lx + M][lz + M] != NONE;
        }

        /** True where a ramp needs a half step on top of the street. */
        boolean halfStep(int lx, int lz) {
            return ramps && lips[lx + M][lz + M];
        }

        /** True where the deck lies so low that no street, track or garden can pass below it. */
        boolean blocks(int lx, int lz, int ground) {
            if (!any) return false;
            for (Deck k : decks[lx + M][lz + M]) if (k.role != BESIDE && (k.p.fill || k.top - ground <= LOW)) return true;
            return false;
        }

        /** Stairs, ramps, platforms and pieces of street that are built with the bridge they belong to. */
        boolean owns(OsmStructure s) {
            return any && s.type != StructureType.BRIDGE && (flights.contains(s.osmId) || lifted.contains(s.osmId));
        }

        /** True where any part of a bridge, also a tower beside it, may stand in the column. */
        boolean touches(int lx, int lz) {
            return any && decks[lx + M][lz + M].length > 0;
        }

        /** True when the map shows the deck a second time, as a flat building part between these heights. */
        boolean showsDeck(double la, double lo, int from, int to) {
            if (any && to - from <= 4)
                for (Plan p : plans) {
                    if (p.steps) continue;
                    double[] h = p.line.project(la, lo);
                    if (h[0] > p.deckHw + 10 || Math.abs(h[3]) > 10) continue;
                    double y = p.top(h[1]);
                    // its height may count from the water, that of the deck from the bank
                    if (from <= y + 2 && to >= y - STEP) return true;
                }
            return false;
        }

        /** Lowest block that belongs to a deck in this column, or {@code Integer.MAX_VALUE}. */
        int underside(int lx, int lz) {
            int y = Integer.MAX_VALUE;
            if (any) for (Deck k : decks[lx + M][lz + M]) if (k.role != BESIDE) y = Math.min(y, k.top - 2);
            return y;
        }

        // ── blocks ────────────────────────────────────────────────────

        /**
         * Builds all bridges and ramps of one column.
         *
         * @param sy ground, or the surface of the water
         * @param foot ground below the water
         * @param room blocks to keep free above a deck
         */
        void place(int lx, int lz, int sy, int foot, boolean water, int room, Column w) {
            if (!any) return;
            others.set(more);
            int i = lx + M, j = lz + M;
            Deck[] here = decks[i][j];
            if (kind[i][j] != NONE && !water) ramp(i, j, sy, w);
            for (int q = 0; q < here.length; q++) {
                int roof = Integer.MAX_VALUE;
                for (int r = q + 1; r < here.length && roof == Integer.MAX_VALUE; r++) if (here[r].role != BESIDE) roof = here[r].top - 3;
                new Builder(i, j, here[q], sy, foot, water, roof, w).build(room);
            }
        }

        /** Temporary: prints what one mapped way works out to, chunk by chunk (-Dterra.debugBridge=<osm id>). */
        private void debugPlans() {
            long id = Long.getLong("terra.debugBridge", -1L);
            if (id <= 0) return;
            for (Plan p : plans) {
                if (p.s.osmId != id) continue;
                int nan = 0;
                for (int q = 0; q < p.ground.length; q++) if (Float.isNaN(p.ground[q])) nan++;
                StringBuilder sb = new StringBuilder("BRIDGEDBG chunk ").append(cx).append(',').append(cz)
                    .append(" id=").append(p.s.osmId)
                    .append(" len=").append(String.format(java.util.Locale.ROOT, "%.0f", p.line.len))
                    .append(" look=").append(p.look).append(" area=").append(p.area).append(" up=").append(p.up)
                    .append(" ends=").append(p.ends[0].joined).append(p.ends[0].stairs).append(p.ends[0].approach)
                    .append(p.ends[0].square).append(p.ends[0].house)
                    .append('/').append(p.ends[1].joined).append(p.ends[1].stairs).append(p.ends[1].approach)
                    .append(p.ends[1].square).append(p.ends[1].house)
                    .append(" heights=").append(String.format(java.util.Locale.ROOT, "%.1f,%.1f", p.heights()[0], p.heights()[3]))
                    .append(" nanGround=").append(nan).append('/').append(p.ground.length);
                for (double f : new double[] {0, 0.25, 0.5, 0.75, 1}) {
                    double at = p.line.len * f;
                    sb.append(" | ").append((int) at).append("m base=")
                      .append(String.format(java.util.Locale.ROOT, "%.1f", p.base(at)))
                      .append(" raise=").append(String.format(java.util.Locale.ROOT, "%.1f", p.raise(at)))
                      .append(" top=").append(String.format(java.util.Locale.ROOT, "%.1f", p.top(at)));
                }
                int cols = 0, lo = 9999, hi = -9999;
                for (int i = M; i < SIZE - M; i++)
                    for (int j = M; j < SIZE - M; j++)
                        if (decks[i][j] != null) for (Deck k : decks[i][j]) if (k.p == p) { cols++; lo = Math.min(lo, k.top); hi = Math.max(hi, k.top); }
                sb.append(" | columns=").append(cols).append(" topRange=").append(lo).append("..").append(hi);
                System.out.println(sb);
            }
        }

        private void ramp(int i, int j, int sy, Column w) {
            int top = floor(ramp[i][j]);
            if (top <= sy) return;
            boolean wall = false;
            boolean[] link = new boolean[4];
            for (int q = 0; q < 4; q++) {
                int x = i + DX[q], z = j + DZ[q];
                if (kind[i][j] == SHOULDER && like(x, z, top) == null && (kind[x][z] == NONE || ramp[x][z] < ramp[i][j] - 1.5)) wall = true;
                link[q] = kind[x][z] == SHOULDER && floor(ramp[x][z]) == top;
            }
            OsmStructure owner = nearestSurface(i, j);
            // structure blocks only: natural ones would later be taken for the ground itself
            for (int y = sy + 1; y < top; y++) w.set(y, BRICKS, owner);
            w.set(top, kind[i][j] == STREET_RAMP ? BRICKS : SMOOTH, owner);
            for (int y = top + 1; y <= Math.min(w.maxY(), top + 4); y++) if (!w.get(y).isAir()) w.set(y, AIR, owner);
            if (wall && top - sy >= 2) w.set(top + 1, joined(WALL, link, true), owner);
        }

        private OsmStructure nearestSurface(int i, int j) {
            OsmStructure best = null;
            double d = Double.MAX_VALUE;
            for (OsmStructure s : surface) {
                if (isSteps(s)) continue;
                double q = s.distanceToLine(lat[i][j], lon[i][j]);
                if (q < d) {
                    d = q;
                    best = s;
                }
            }
            return best;
        }

        /** True where the middle of a track passes through the column, so that its rails form an unbroken line. */
        private boolean onLine(Plan p, int i, int j) {
            double[] h = p.line.project(lat[i][j], lon[i][j]);
            if (OsmBridgeBuilder.onLine(p.line, h)) return true;
            if (h[0] > 1.5) return false;
            // at a bend two columns can touch at a corner only: then the nearer one of the other two joins them
            for (int q = 0; q < 4; q++) {
                int e = (q + 1) % 4, x = i + DX[q], z = j + DZ[q], a = i + DX[e], b = j + DZ[e], c = x + DX[e], d = z + DZ[e];
                if (Math.min(Math.min(x, z), Math.min(Math.min(a, b), Math.min(c, d))) < 0 || Math.max(Math.max(x, z), Math.max(Math.max(a, b), Math.max(c, d))) >= SIZE) continue;
                if (!OsmBridgeBuilder.onLine(p.line, p.line.project(lat[x][z], lon[x][z])) || !OsmBridgeBuilder.onLine(p.line, p.line.project(lat[a][b], lon[a][b]))) continue;
                double[] o = p.line.project(lat[c][d], lon[c][d]);
                if (!OsmBridgeBuilder.onLine(p.line, o) && (h[0] < o[0] - 1e-9 || h[0] < o[0] + 1e-9 && q < 2)) return true;
            }
            return false;
        }

        // ================================================================
        // THE LOOK OF A BRIDGE
        // ================================================================

        /** One deck of one column: what it is made of, and what stands on and under it. */
        private final class Builder {
            final int i, j, sy, foot, top, roof;
            final Deck k;
            final boolean water;
            final Column w;
            final Plan p;
            final BlockState slab, girder, rim, rail, post, steel;
            final int lamps, under;

            Builder(int i, int j, Deck k, int sy, int foot, boolean water, int roof, Column w) {
                this.i = i;
                this.j = j;
                this.k = k;
                this.sy = sy;
                this.foot = foot;
                this.water = water;
                this.roof = Math.min(roof, w.maxY());
                this.w = w;
                this.p = k.p;
                this.top = k.top;
                String mat = k.span.s.material != null ? k.span.s.material.toLowerCase(Locale.ROOT) : p.s.material != null ? p.s.material.toLowerCase(Locale.ROOT) : "";
                boolean wood = mat.equals("wood") || mat.equals("timber") || "wood".equals(p.s.surface), brick = mat.equals("brick");
                BlockState stone = brick ? Blocks.BRICKS.defaultBlockState() : mat.equals("sandstone") ? Blocks.SANDSTONE.defaultBlockState() : BRICKS;
                BlockState parapet = brick ? Blocks.BRICK_WALL.defaultBlockState() : mat.equals("sandstone") ? Blocks.SANDSTONE_WALL.defaultBlockState() : STONE_WALL;
                BlockState paint = ways.paint(k.span.s) != null ? ways.paint(k.span.s) : ways.paint(p.s);
                steel = paint != null ? paint : k.look == BridgeStructure.CABLE_STAYED ? WHITE : IRON;
                switch (k.look) {
                    case ARCH, HUMPBACK, AQUEDUCT -> { slab = stone; girder = null; rim = brick ? stone : ANDESITE; rail = parapet; post = stone; lamps = 8; }
                    case VIADUCT -> { slab = stone; girder = null; rim = stone; rail = brick ? parapet : WALL; post = stone; lamps = 12; }
                    case SUSPENSION -> { slab = GRAY; girder = steel; rim = GRAY; rail = BARS; post = BRICKS; lamps = 0; }
                    case CABLE_STAYED -> { slab = LIGHT; girder = GRAY; rim = LIGHT; rail = BARS; post = GRAY; lamps = 12; }
                    case TRUSS -> { slab = IRON; girder = null; rim = steel; rail = BARS; post = BRICKS; lamps = 0; }
                    case CANTILEVER, MOVABLE -> { slab = GRAY; girder = null; rim = SMOOTH; rail = BARS; post = BRICKS; lamps = 0; }
                    case TRESTLE -> { slab = STRIPPED; girder = null; rim = PLANKS; rail = FENCE; post = LOG; lamps = 0; }
                    case COVERED -> { slab = Blocks.SPRUCE_LOG.defaultBlockState(); girder = null; rim = Blocks.SPRUCE_PLANKS.defaultBlockState(); rail = null; post = BRICKS; lamps = 0; }
                    case BOARDWALK, FLOATING -> { slab = STRIPPED; girder = null; rim = PLANKS; rail = FENCE; post = LOG; lamps = 0; }
                    case ROPE, SIMPLE_SUSPENSION -> { slab = null; girder = null; rim = PLANKS; rail = CHAIN; post = LOG; lamps = 0; }
                    case CLAPPER, LOW_WATER_CROSSING -> { slab = COBBLE; girder = null; rim = COBBLE; rail = null; post = COBBLE; lamps = 0; }
                    default -> {
                        boolean light = p.foot || p.steps;
                        if (wood) { slab = STRIPPED; girder = light ? null : STRIPPED; rim = PLANKS; rail = FENCE; post = LOG; lamps = 12; }
                        else if (light || mat.contains("steel") || mat.contains("metal")) { slab = LIGHT; girder = light ? null : steel; rim = LIGHT; rail = BARS; post = LIGHT; lamps = 12; }
                        else { slab = BRICKS; girder = GRAY; rim = SMOOTH; rail = WALL; post = BRICKS; lamps = 10; }
                    }
                }
                under = top - (girder != null ? 2 : slab != null ? 1 : 0);
            }

            void put(int y, BlockState s) {
                if (s != null && y > w.minY() && y <= w.maxY() && y < roof) w.set(y, s, k.owner);
            }

            /** Writes only where nothing but air or water is: supports never cut into what they stand on. */
            void prop(int y, BlockState s) {
                if (y <= w.minY() || y > w.maxY() || y >= roof) return;
                BlockState b = w.get(y);
                if (b.isAir() || b.is(Blocks.WATER) || b.is(Blocks.GRASS) || b.is(Blocks.TALL_GRASS) || b.is(Blocks.SEAGRASS) || b.is(Blocks.TALL_SEAGRASS)
                    || b.is(Blocks.KELP) || b.is(Blocks.KELP_PLANT)) w.set(y, s, k.owner);
            }

            void column(int from, int to, BlockState s) {
                for (int y = from; y <= to; y++) prop(y, s);
            }

            /** True in exactly one row of blocks per {@code each} metres of the structure. */
            boolean every(double each) {
                double low = k.t;
                for (int q = 0; q < 4; q++)
                    if ((q % 2 == 1) == k.alongX) low = Math.min(low, k.span.line.project(lat[i + DX[q]][j + DZ[q]], lon[i + DX[q]][j + DZ[q]])[1]);
                return Math.floor(k.t / each) > Math.floor(low / each);
            }

            /** Bars and fences that run along the way, or across it. */
            BlockState flat(BlockState s, boolean across) {
                boolean x = k.alongX != across;
                return joined(s, new boolean[] {!x, x, !x, x}, false);
            }

            void build(int room) {
                if (k.role == BESIDE) {
                    if (top - sy > 1) beside();
                    return;
                }
                boolean solid = !water && !p.low() && (p.fill || top - sy <= LOW);
                // head room first, so that everything built below stays
                for (int y = top + 1; y <= Math.min(roof - 1, top + (p.foot ? Math.min(3, room) : room)); y++) if (!w.get(y).isAir()) w.set(y, AIR, k.owner);
                deck();
                if (top <= sy) return;
                if (p.steps) {
                    if (k.role == RIM && !k.open) put(top + 1, joined(rail == null ? BARS : rail, k.link, true));
                    if (solid && top - sy <= 3) column(sy + 1, top - 2, BRICKS); else supports(6);
                    return;
                }
                boolean first = !p.terrace && !p.ends[0].joined && !p.ends[0].stairs && !p.ends[0].house && k.at < 1.6 && p.heights()[0] > 1;
                boolean last = !p.terrace && !p.ends[1].joined && !p.ends[1].stairs && !p.ends[1].house && p.line.len - k.at < 1.6 && p.heights()[3] > 1;
                // low parts stand on solid fill, and the ends on an abutment
                if (solid || (first || last) && !water && !crossed()) column(sy + 1, under, k.role == RIM || first || last ? masonry() : BRICKS);
                switch (k.look) {
                    case ARCH, VIADUCT, AQUEDUCT, HUMPBACK -> { if (!solid) arches(); }
                    case TRUSS -> truss();
                    case SUSPENSION -> suspension();
                    case CABLE_STAYED -> stays();
                    case CANTILEVER -> cantilever();
                    case MOVABLE -> movable();
                    case COVERED -> covered();
                    case TRESTLE -> { if (!solid) trestle(); }
                    case FLOATING -> { if (water && every(5)) prop(sy, Blocks.BARREL.defaultBlockState()); }
                    case BOARDWALK -> { if ((k.role == RIM || k.d < 0.7) && every(4)) column(foot + 1, top - 1, LOG); }
                    case CLAPPER -> { if (every(5)) column(foot + 1, top - 1, COBBLE); }
                    case ROPE, SIMPLE_SUSPENSION -> rope();
                    default -> supports(p.foot ? 16 : 22);
                }
                if (k.role == RIM && !k.open && rail != null && k.look != BridgeStructure.TRUSS) railing();
                if (p.roofed) canopy();
            }

            BlockState masonry() {
                return slab == STRIPPED || slab == IRON || slab == LIGHT || slab == GRAY || slab == null ? BRICKS : slab;
            }

            // ── deck ──────────────────────────────────────────────────

            void deck() {
                if (p.stepped(k.at)) {
                    stair();
                    return;
                }
                BlockState s;
                boolean planks = p.foot && p.s.surface == null && rim == PLANKS || k.look == BridgeStructure.ROPE || k.look == BridgeStructure.SIMPLE_SUSPENSION;
                // A bridge outline (man_made=bridge, area=yes) is the deck, not the street.
                // When the carriageway of the same bridge shares this column, the street
                // must show its own material on top instead of deck stone.
                OsmStructure paved = p.area ? k.pave : null;
                if (k.look == BridgeStructure.CLAPPER) s = k.role == RIM ? COBBLE : SMOOTH;
                else if (k.role == RIM) s = rim;
                else if (planks) s = PLANKS;
                else if (p.canal) s = k.d <= p.hw && k.at > 1 && k.at < p.line.len - 1 ? Blocks.WATER.defaultBlockState() : slab;
                else if (p.rail) s = Blocks.GRAVEL.defaultBlockState();
                else if (p.area) s = paved == null ? SMOOTH : ways.surface(paved);
                else if (p.foot || k.role == LANE && k.d <= p.hw) s = ways.surface(p.s);
                else s = SMOOTH;
                if (k.role == LANE && !p.rail && !p.foot && !p.canal
                        && (!p.area || paved != null)) {
                    BlockState paint = paved != null
                        ? ways.marking(paved,
                            paved.distanceToLine(lat[i][j], lon[i][j]),
                            ways.halfWidth(paved))
                        : ways.marking(p.s, k.d, p.hw);
                    if (paint != null) s = paint;
                }
                w.set(top, s, k.owner);
                if (top - 1 > sy) put(top - 1, k.role == RIM && k.look == BridgeStructure.BEAM ? GRAY : slab);
                if (girder != null && top - 2 > sy) put(top - 2, girder);
                if (k.lip && k.role != RIM) put(top + 1, slabOf(s));
                if (p.rail && onLine(p, i, j)) put(top + 1, track());
            }

            /** Rails follow the curves and slopes of the track. */
            BlockState track() {
                boolean[] on = new boolean[4], up = new boolean[4];
                for (int q = 0; q < 4; q++)
                    for (Deck o : decks[i + DX[q]][j + DZ[q]])
                        if (o.role != BESIDE && o.p.rail && Math.abs(o.top - top) <= 1 && onLine(o.p, i + DX[q], j + DZ[q])) {
                            on[q] = true;
                            up[q] |= o.top > top;
                        }
                return rails(on, up, k.alongX);
            }

            /** A flight of stairs, tagged as a bridge or leading up to one. */
            void stair() {
                Direction to = null;
                if (top > p.tread(k.at, false)) {
                    double gx = station(i + 1, j, k) - station(i - 1, j, k), gz = station(i, j + 1, k) - station(i, j - 1, k);
                    if (p.top(Math.min(p.line.len, k.at + 0.5)) < p.top(Math.max(0, k.at - 0.5))) {
                        gx = -gx;
                        gz = -gz;
                    }
                    to = Math.abs(gx) >= Math.abs(gz) ? gx > 0 ? Direction.EAST : Direction.WEST : gz > 0 ? Direction.SOUTH : Direction.NORTH;
                }
                w.set(top, k.role == RIM ? rim : ways.step(p.s, to), k.owner);
                if (top - 1 > sy) put(top - 1, k.role == RIM ? rim : BRICKS);
            }

            void railing() {
                boolean lit = !p.rail && lamps > 0 && !"no".equals(tag(p.s, "lit")) && every(lamps);
                if (k.look != BridgeStructure.ROPE && k.look != BridgeStructure.SIMPLE_SUSPENSION) put(top + 1, joined(rail, k.link, lit));
                if (lit) put(top + 2, Blocks.LANTERN.defaultBlockState());
            }

            /** covered=yes on a footbridge: a roof on posts. */
            void canopy() {
                if (k.role == RIM && every(4)) for (int y = top + 1; y < top + 4; y++) put(y, post == LOG ? LOG : IRON);
                put(top + 4, k.role == RIM ? SMOOTH : every(8) && k.d < 0.7 ? Blocks.SEA_LANTERN.defaultBlockState() : LIGHT);
            }

            // ── piers ─────────────────────────────────────────────────

            /** A street, track or path runs through this column at ground level. */
            boolean crossed() {
                for (OsmStructure s : surface) if (!isSteps(s) && s.distanceToLine(lat[i][j], lon[i][j]) <= ways.halfWidth(s) + 0.6) return true;
                return false;
            }

            /** A row of piers with a cross beam under the whole deck. */
            void supports(double span) {
                if (top - sy <= LOW || p.fill || p.boxed) return;
                Row r = row(k.lead, k.leadAt, span);
                if (r == null || r.legs.length == 0) return;
                boolean big = r.hi - r.lo > 6.5;
                double a = Math.abs(k.leadAt - r.at), o = k.leadOff, thick = big ? 1.05 : 0.75;
                double lo = Math.min(r.lo - EDGE, r.legs[0] - 1), hi = Math.max(r.hi + EDGE, r.legs[r.legs.length - 1] + 1);
                if (a > thick + (water ? 1 : 0) || o < lo - 0.3 || o > hi + 0.3) return;
                int cap = under - 1;
                BlockState beam = post == LOG ? STRIPPED : post == LIGHT ? LIGHT : ANDESITE;
                if (a <= thick) {
                    put(cap, beam);
                    // hammerhead: the beam is deeper around a single leg
                    if (big && r.legs.length == 1 && cap - 1 > sy + 3 && Math.abs(o - r.legs[0]) <= (hi - lo) / 4) prop(cap - 1, beam);
                }
                for (double l : r.legs) {
                    if (a <= thick && Math.abs(o - l) <= thick) column(foot + 1, cap - 1, post);
                    // footing at the water line
                    else if (water && Math.abs(o - l) <= thick + 1) column(foot + 1, sy + 1, post == LOG ? LOG : COBBLE);
                }
            }

            // ── arches ────────────────────────────────────────────────

            /** Length of one arch: the higher the bridge, the wider. */
            double archSpan() {
                return switch (k.look) {
                    case ARCH -> clamp(k.span.high() * 3.5, 14, 48);
                    case HUMPBACK -> Math.max(8, k.len);
                    default -> clamp(k.span.high() * 1.7, 12, 24);
                };
            }

            void arches() {
                double[] c = k.span.cuts(k.t, archSpan());
                double thick = k.look == BridgeStructure.ARCH ? 2.2 : 3.4, half = (c[1] - c[0]) / 2 - thick / 2, x = Math.abs(k.t - (c[0] + c[1]) / 2);
                int crown = under - 1;
                boolean side = k.role == RIM, gate = crossed();
                if (half < 1.5 || x >= half) {
                    if (gate) {
                        vault(crown, crown, side);
                        return;
                    }
                    column(foot + 1, crown, slab);
                    return;
                }
                double rise = Math.min(k.span.high() - 2, half * (k.look == BridgeStructure.ARCH ? 0.9 : 1.05));
                int y = ring(crown, rise, x, half), low = ring(crown, rise, Math.min(half, x + 0.8), half);
                if (gate) {
                    y = Math.max(y, Math.min(crown, sy + 5));
                    low = Math.max(low, Math.min(crown, sy + 5));
                }
                vault(low, y, side);
            }

            int ring(int crown, double rise, double x, double half) {
                return crown - (int) Math.round(rise * (1 - Math.sqrt(Math.max(0, 1 - x * x / (half * half)))));
            }

            /** The ring of an arch, with a wall above it on the outside. */
            void vault(int low, int ring, boolean side) {
                int crown = under - 1;
                for (int y = low; y <= ring; y++) prop(y, side ? ANDESITE : slab);
                if (side) column(ring + 1, crown, slab);
                else if (ring + 1 <= crown) prop(ring + 1, slab);
            }

            // ── truss ─────────────────────────────────────────────────

            void truss() {
                boolean pony = k.len < 26 && !p.rail;
                int h = p.foot ? 4 : pony ? 3 : 8;
                double panel = 5, part = k.t % panel / panel;
                boolean node = every(panel), first = k.t < panel, last = k.t > k.len - panel;
                supports(clamp(k.len, 30, 60));
                if (k.role != RIM) {
                    if (!pony && !p.foot && !first && !last && node) {
                        put(top + h, steel);
                        put(top + h - 1, flat(BARS, true));
                    }
                    return;
                }
                if (k.open) return;
                double f = first ? k.t / panel : last ? (k.len - k.t) / panel : 1;
                if (f < 1) {
                    // sloping end post
                    int y = top + Math.max(1, (int) Math.round(f * h));
                    for (int q = Math.max(top + 1, y - 1); q <= y; q++) put(q, steel);
                    if (y - 1 > top + 1) put(top + 1, joined(BARS, k.link, false));
                    return;
                }
                put(top + h, steel);
                if (node) {
                    for (int y = top + 1; y < top + h; y++) put(y, steel);
                    return;
                }
                boolean rising = (int) Math.floor(k.t / panel) % 2 == 0;
                int y = top + 1 + (int) Math.floor((rising ? part : 1 - part) * (h - 1));
                put(top + 1, flat(BARS, false));
                put(y, flat(BARS, false));
                if (y + 1 < top + h) put(y + 1, flat(BARS, false));
            }

            // ── cables ────────────────────────────────────────────────

            /** Legs beside the deck and beams across it, unless the towers are on the map as buildings. */
            boolean tower(double at, int high, BlockState s, int... beams) {
                double x = Math.abs(k.t - at);
                if (x > 1.6 || k.span.housed(at)) return false;
                if (k.role == RIM || k.role == BESIDE) {
                    if (k.role == BESIDE && k.over > EDGE + OUTER) return false;
                    column(foot + 1, top - 3, s);
                    for (int y = Math.max(foot + 1, top - 2); y <= top + high; y++) put(y, s);
                    if (x <= 0.8) put(top + high + 1, Blocks.SEA_LANTERN.defaultBlockState());
                    return true;
                }
                if (x <= 0.9) {
                    for (int b : beams) put(top + b, s);
                    put(under - 1, s);
                }
                return false;
            }

            int towerHeight() {
                int h = (int) clamp(k.len / 15 + 10, 12, 34);
                return p.foot && !k.span.area ? Math.max(7, h * 3 / 5) : h;
            }

            void suspension() {
                double[] at = k.span.towers(0.2, 0.8);
                int h = towerHeight();
                boolean leg = false;
                for (double a : at) leg |= tower(a, h, steel, h, h - 5);
                if (leg || k.role != RIM) return;
                int a = cable(k.t - 0.6, at, h), b = cable(k.t + 0.6, at, h), lo = Math.min(a, b), hi = Math.max(a, b);
                for (int y = Math.max(top + 1, lo); y <= hi; y++) put(y, hi - lo > 1 ? CHAIN : CHAIN.setValue(ChainBlock.AXIS, k.alongX ? Direction.Axis.X : Direction.Axis.Z));
                if (every(3)) for (int y = top + 2; y < lo; y++) put(y, CHAIN);
                if (k.t < 4 || k.t > k.len - 4) for (int y = top + 1; y <= top + 2; y++) put(y, BRICKS);
            }

            /** Straight from the ends to the first and last tower, hanging in between. */
            int cable(double t, double[] at, int h) {
                double a = at[0], b = at[at.length - 1];
                if (t <= a) return top + 2 + (int) Math.round((h - 2) * Math.max(0, t) / Math.max(1, a));
                if (t >= b) return top + 2 + (int) Math.round((h - 2) * Math.max(0, k.len - t) / Math.max(1, k.len - b));
                int q = 0;
                while (at[q + 1] < t) q++;
                double x = (t - (at[q] + at[q + 1]) / 2) / ((at[q + 1] - at[q]) / 2);
                return top + h - (int) Math.round((h - 3) * (1 - x * x));
            }

            void stays() {
                double[] at = k.len >= 140 ? k.span.towers(1 / 3.0, 2 / 3.0) : k.span.towers(0.5);
                int best = 0;
                for (int q = 1; q < at.length; q++) if (Math.abs(k.t - at[q]) < Math.abs(k.t - at[best])) best = q;
                double a = at[best], left = best > 0 ? (a - at[best - 1]) / 2 - 1 : a * 0.94, right = best < at.length - 1 ? (at[best + 1] - a) / 2 - 1 : (k.len - a) * 0.94;
                double most = 0;
                for (int q = 0; q < at.length; q++) most = Math.max(most, Math.max(q > 0 ? (at[q] - at[q - 1]) / 2 : at[0], q < at.length - 1 ? (at[q + 1] - at[q]) / 2 : k.len - at[q]));
                int h = (int) clamp(most * 0.45 + 6, 14, 44);
                if (p.foot) h = Math.max(8, h * 3 / 5);
                boolean leg = false;
                for (double q : at) leg |= tower(q, h, steel, h, h / 2);
                if (leg || k.role == BESIDE) return;
                double x = Math.abs(k.t - a), reach = Math.min(90, k.t < a ? left : right), each = Math.max(5, reach / 9);
                if (k.role == RIM)
                    for (int c = 1; c * each <= reach + 0.1; c++) {
                        double end = c * each, y0 = top + 1, y1 = top + h - 1 - (reach / each - c) * 0.9;
                        if (x > end) continue;
                        double lo = y0 + (y1 - y0) * (1 - Math.min(end, x + 0.55) / end), hi = y0 + (y1 - y0) * (1 - Math.max(0, x - 0.55) / end);
                        for (int y = (int) Math.round(lo); y <= Math.round(hi); y++) if (y > top) put(y, CHAIN);
                    }
                if (x > reach + 4) supports(26);
            }

            // ── cantilever ────────────────────────────────────────────

            void cantilever() {
                double[] at = k.span.towers(0.25, 0.75);
                double x = Double.MAX_VALUE, near = at[0];
                for (double q : at)
                    if (Math.abs(k.t - q) < x) {
                        x = Math.abs(k.t - q);
                        near = q;
                    }
                double arm = Math.min(k.len * 0.24, Math.max(8, Math.min(near, k.len - near) * 0.96));
                int h = (int) clamp(k.len / 8, 8, 20);
                boolean leg = false;
                for (double q : at) leg |= tower(q, h, steel, h);
                if (leg || k.role == BESIDE) return;
                if (x > arm) {
                    if (x > arm + 12) supports(24);
                    return;
                }
                double f = 1 - x / arm;
                int up = top + 1 + (int) Math.round(f * (h - 1)), down = under - 1 - (int) Math.round(f * Math.min(5, Math.max(0, k.span.high() - 4)));
                boolean node = every(4);
                if (k.role != RIM) {
                    if (node && up - top > 6) put(up, steel);
                    return;
                }
                if (up > top + 1) put(up, steel);
                if (down < under && down > sy + 3) prop(down, steel);
                if (node) {
                    for (int y = top + 1; y < up; y++) put(y, steel);
                    for (int y = Math.max(sy + 4, down + 1); y < under; y++) prop(y, steel);
                } else {
                    double part = k.t % 4 / 4;
                    int y = top + 1 + (int) Math.round((k.t < near ? part : 1 - part) * Math.max(0, up - top - 2));
                    if (y > top + 1 && y < up) put(y, flat(BARS, false));
                }
            }

            // ── movable ───────────────────────────────────────────────

            void movable() {
                String kind = tag(p.s, "bridge:movable");
                if (kind == null) kind = tag(k.span.s, "bridge:movable");
                // between two fixed bridges everything moves, else only the middle
                double[] m = k.span.area ? new double[] {0, k.len, 0, 0} : k.span.moving();
                double from = m[2] > 0 ? 0.8 : Math.max(m[1] / 2 - 14, m[1] * 0.2), to = m[3] > 0 ? m[1] - 0.8 : Math.min(m[1] / 2 + 14, m[1] * 0.8);
                double half = (to - from) / 2, mid = (from + to) / 2 - m[0], x = Math.abs(k.t - mid);
                boolean leaf = x < half;
                if (leaf && k.role == LANE && !p.rail && !p.foot && k.d <= p.hw && x > half - 1) put(top, YELLOW);
                if (leaf && top - 1 > sy) put(top - 1, steel);
                if ("swing".equals(kind)) {
                    double r = Math.max(1.6, Math.min(half * 0.5, k.span.hw + 1.5));
                    if (Math.hypot(k.t - mid, k.d) <= r) column(foot + 1, under - 1, BRICKS);
                    if (k.role == RIM && x < 1.2) for (int y = top + 1; y <= top + 4; y++) put(y, y == top + 3 ? Blocks.GLASS.defaultBlockState() : BRICKS);
                } else if ("lift".equals(kind) || "vertical_lift".equals(kind)) {
                    int h = p.foot ? 8 : 14;
                    boolean leg = tower(mid - half, h, steel, h, h - 1) | tower(mid + half, h, steel, h, h - 1);
                    if (!leg && k.role == RIM && Math.abs(x - half + 1.6) < 0.7) for (int y = top + 2; y <= top + h - 1; y++) put(y, CHAIN);
                } else {
                    int h = p.foot ? 4 : 7;
                    if (tower(mid - half, h, BRICKS) | tower(mid + half, h, BRICKS)) {
                        put(top + h - 2, Blocks.GLASS.defaultBlockState());
                        put(top + h - 1, Blocks.GLASS.defaultBlockState());
                    }
                    if (leaf && x < 0.8 && k.role != RIM && !p.rail) put(top, GRAY);
                }
                if (!leaf && x > half + 6) supports(18);
            }

            // ── wood, ropes, roofs ────────────────────────────────────

            void covered() {
                double reach = p.deckHw + EDGE;
                int wall = p.foot ? 4 : 5, ridge = top + wall + (int) Math.round(Math.max(0, reach - k.d));
                boolean frame = every(8);
                BlockState dark = Blocks.DARK_OAK_LOG.defaultBlockState();
                if (k.role == RIM && !k.open) {
                    double part = k.t % 5;
                    for (int y = top + 1; y <= top + wall; y++)
                        put(y, frame ? dark : y > top + 2 && y < top + wall && part >= 1 && part < 4 ? AIR : Blocks.DARK_OAK_PLANKS.defaultBlockState());
                } else if (frame && k.d < 0.7) put(top + wall, Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true));
                put(ridge + 1, k.d < 0.7 ? dark : Blocks.SPRUCE_SLAB.defaultBlockState());
                if (k.role != RIM) put(ridge, frame ? dark : Blocks.SPRUCE_PLANKS.defaultBlockState());
                supports(14);
            }

            void trestle() {
                if (!every(6)) return;
                boolean gate = crossed();
                if (!gate && (k.role == RIM || Math.abs(k.d - p.hw / 2) < 0.7 || p.hw < 3 && k.d < 0.6)) column(foot + 1, under - 1, LOG);
                else for (int y = under - 4; y > sy + (gate ? 4 : 1); y -= 4) prop(y, flat(FENCE, true));
                put(under - 1, STRIPPED);
            }

            void rope() {
                if (k.role != RIM) return;
                if (k.t < 1.5 || k.t > k.len - 1.5) {
                    for (int y = top + 1; y <= top + 4; y++) put(y, LOG);
                    column(foot + 1, top - 1, LOG);
                    return;
                }
                put(top + 2, CHAIN.setValue(ChainBlock.AXIS, k.alongX ? Direction.Axis.X : Direction.Axis.Z));
                if (every(2)) put(top + 1, CHAIN);
            }

            // ── beside the deck ───────────────────────────────────────

            /** Towers are wider than the deck, and some piers stand next to it. */
            void beside() {
                if (p.steps || k.at < 0.5 || k.at > p.line.len - 0.5) return;
                switch (k.look) {
                    case SUSPENSION -> { for (double a : k.span.towers(0.2, 0.8)) tower(a, towerHeight(), steel); }
                    case CABLE_STAYED -> stays();
                    case CANTILEVER -> cantilever();
                    case ARCH, VIADUCT, AQUEDUCT -> {
                        // pointed cutwaters in front of the piers
                        if (!water || k.over > EDGE + 2.2) return;
                        double[] c = k.span.cuts(k.t, archSpan());
                        double x = Math.min(c[0] > 0.5 ? k.t - c[0] : 99, c[1] < k.len - 0.5 ? c[1] - k.t : 99);
                        if (x <= 2 - (k.over - EDGE) * 0.8) column(foot + 1, Math.min(sy + 2, under - 1), slab);
                    }
                    case TRUSS -> supports(clamp(k.len, 30, 60));
                    case BEAM, PEDESTRIAN -> supports(p.foot ? 16 : 22);
                    default -> { }
                }
            }
        }
    }



    private final Map<String, Line> tracks = new ConcurrentHashMap<>();

    /**
     * The rail of a track on the ground in one column, turned the way the track runs, or null beside it. The line is
     * one block wide and never touches itself at a corner only, on the ground as on a bridge.
     */
    BlockState rail(OsmStructure s, int bx, int bz, int y, Chunk c) {
        if (tracks.size() > 4000) tracks.clear();
        Line l = tracks.computeIfAbsent(s.osmId + ":" + s.nodes.length + ":" + nodeKey(s.nodes[0]), q -> new Line(s.nodes));
        if (!onTrack(l, bx, bz)) return null;
        boolean[] on = new boolean[4], up = new boolean[4];
        for (int q = 0; q < 4; q++)
            if (onTrack(l, bx + DX[q], bz + DZ[q])) {
                int ground = tdf.classify(bx + DX[q], bz + DZ[q]).surfaceY;
                on[q] = true;
                up[q] = (c == null ? ground : c.track((bx & 15) + DX[q], (bz & 15) + DZ[q], ground, y)) == y + 1;
            }
        double[] g = tdf.toGeo(bx, bz), d = l.dir(l.project(g[1], g[0])[1]);
        return rails(on, up, Math.abs(d[0]) >= Math.abs(d[1]));
    }

    private boolean onTrack(Line l, int bx, int bz) {
        double[] h = near(l, bx, bz);
        if (h == null) return false;
        if (onLine(l, h)) return true;
        for (int q = 0; q < 4; q++) {
            int e = (q + 1) % 4;
            double[] a = near(l, bx + DX[q], bz + DZ[q]), b = near(l, bx + DX[e], bz + DZ[e]), c = near(l, bx + DX[q] + DX[e], bz + DZ[q] + DZ[e]);
            if (a == null || b == null || !onLine(l, a) || !onLine(l, b)) continue;
            if (c == null || !onLine(l, c) && (h[0] < c[0] - 1e-9 || h[0] < c[0] + 1e-9 && q < 2)) return true;
        }
        return false;
    }

    private double[] near(Line l, int bx, int bz) {
        double[] g = tdf.toGeo(bx, bz);
        if (g == null || Double.isNaN(g[0]) || Double.isNaN(g[1])) return null;
        double[] h = l.project(g[1], g[0]);
        return h[0] > 1.6 ? null : h;
    }

    /** True where the middle of a track passes through a column that was projected on it. */
    private static boolean onLine(Line l, double[] h) {
        if (h[0] > 1) return false;
        double[] d = l.dir(h[1]);
        double r = 0.5 * (Math.abs(d[0]) + Math.abs(d[1]));
        return h[2] > -r && h[2] <= r;
    }

    /** The bridges of a chunk, given all structures around it. */
    Chunk chunk(int cx, int cz, List<OsmStructure> list) {
        return new Chunk(cx, cz, list);
    }

    private static int floor(double y) {
        return (int) Math.floor(y + 0.02);
    }



    // ================================================================
    // BLOCKS
    // ================================================================

    private static final BlockState AIR = Blocks.AIR.defaultBlockState(), SMOOTH = Blocks.SMOOTH_STONE.defaultBlockState(),
        BRICKS = Blocks.STONE_BRICKS.defaultBlockState(), ANDESITE = Blocks.POLISHED_ANDESITE.defaultBlockState(),
        COBBLE = Blocks.COBBLESTONE.defaultBlockState(), IRON = Blocks.IRON_BLOCK.defaultBlockState(), BARS = Blocks.IRON_BARS.defaultBlockState(),
        CHAIN = Blocks.CHAIN.defaultBlockState(), WALL = Blocks.COBBLESTONE_WALL.defaultBlockState(), STONE_WALL = Blocks.STONE_BRICK_WALL.defaultBlockState(),
        GRAY = Blocks.GRAY_CONCRETE.defaultBlockState(), LIGHT = Blocks.LIGHT_GRAY_CONCRETE.defaultBlockState(), WHITE = Blocks.WHITE_CONCRETE.defaultBlockState(),
        YELLOW = Blocks.YELLOW_CONCRETE.defaultBlockState(), PLANKS = Blocks.OAK_PLANKS.defaultBlockState(), FENCE = Blocks.OAK_FENCE.defaultBlockState(),
        LOG = Blocks.OAK_LOG.defaultBlockState(), STRIPPED = Blocks.STRIPPED_OAK_LOG.defaultBlockState();

    /** A wall, fence or grating that reaches out to its neighbours, given in Direction order N, E, S, W. */
    static BlockState joined(BlockState s, boolean[] link, boolean post) {
        Block b = s.getBlock();
        if (b instanceof WallBlock) {
            boolean straight = link[0] && link[2] && !link[1] && !link[3] || link[1] && link[3] && !link[0] && !link[2];
            return s.setValue(WallBlock.NORTH_WALL, link[0] ? WallSide.LOW : WallSide.NONE).setValue(WallBlock.EAST_WALL, link[1] ? WallSide.LOW : WallSide.NONE)
                .setValue(WallBlock.SOUTH_WALL, link[2] ? WallSide.LOW : WallSide.NONE).setValue(WallBlock.WEST_WALL, link[3] ? WallSide.LOW : WallSide.NONE)
                .setValue(WallBlock.UP, post || !straight);
        }
        if (b instanceof CrossCollisionBlock)
            return s.setValue(CrossCollisionBlock.NORTH, link[0]).setValue(CrossCollisionBlock.EAST, link[1])
                .setValue(CrossCollisionBlock.SOUTH, link[2]).setValue(CrossCollisionBlock.WEST, link[3]);
        return s;
    }

    /** Rails for a column whose neighbours (N, E, S, W) carry rails, some of them one block higher. */
    static BlockState rails(boolean[] on, boolean[] up, boolean alongX) {
        RailShape s;
        if (up[0] && (on[2] || !on[1] && !on[3])) s = RailShape.ASCENDING_NORTH;
        else if (up[1] && (on[3] || !on[0] && !on[2])) s = RailShape.ASCENDING_EAST;
        else if (up[2] && (on[0] || !on[1] && !on[3])) s = RailShape.ASCENDING_SOUTH;
        else if (up[3] && (on[1] || !on[0] && !on[2])) s = RailShape.ASCENDING_WEST;
        else if (on[0] && on[2] && !(alongX && on[1] && on[3])) s = RailShape.NORTH_SOUTH;
        else if (on[1] && on[3]) s = RailShape.EAST_WEST;
        else if (on[1] && on[2]) s = RailShape.SOUTH_EAST;
        else if (on[2] && on[3]) s = RailShape.SOUTH_WEST;
        else if (on[0] && on[3]) s = RailShape.NORTH_WEST;
        else if (on[0] && on[1]) s = RailShape.NORTH_EAST;
        else if (on[0] || on[2]) s = RailShape.NORTH_SOUTH;
        else if (on[1] || on[3]) s = RailShape.EAST_WEST;
        else s = alongX ? RailShape.EAST_WEST : RailShape.NORTH_SOUTH;
        return Blocks.RAIL.defaultBlockState().setValue(RailBlock.SHAPE, s);
    }

    /** Half a step in the colour of a street. */
    static BlockState slabOf(BlockState s) {
        if (s.is(Blocks.BLACK_CONCRETE)) return Blocks.BLACKSTONE_SLAB.defaultBlockState();
        if (s.is(Blocks.GRAY_CONCRETE)) return Blocks.DEEPSLATE_TILE_SLAB.defaultBlockState();
        if (s.is(Blocks.WHITE_CONCRETE)) return Blocks.SMOOTH_QUARTZ_SLAB.defaultBlockState();
        if (s.is(Blocks.YELLOW_CONCRETE)) return Blocks.CUT_SANDSTONE_SLAB.defaultBlockState();
        if (s.is(Blocks.RED_CONCRETE)) return Blocks.MANGROVE_SLAB.defaultBlockState();
        if (s.is(Blocks.COBBLESTONE)) return Blocks.COBBLESTONE_SLAB.defaultBlockState();
        if (s.is(Blocks.STONE_BRICKS)) return Blocks.STONE_BRICK_SLAB.defaultBlockState();
        if (s.is(Blocks.BRICKS)) return Blocks.BRICK_SLAB.defaultBlockState();
        if (s.is(Blocks.OAK_PLANKS)) return Blocks.OAK_SLAB.defaultBlockState();
        if (s.is(Blocks.DIRT_PATH) || s.is(Blocks.DIRT)) return Blocks.MUD_BRICK_SLAB.defaultBlockState();
        if (s.is(Blocks.SAND) || s.is(Blocks.SANDSTONE)) return Blocks.SANDSTONE_SLAB.defaultBlockState();
        if (s.is(Blocks.GRAVEL)) return Blocks.ANDESITE_SLAB.defaultBlockState();
        return Blocks.SMOOTH_STONE_SLAB.defaultBlockState();
    }
}
