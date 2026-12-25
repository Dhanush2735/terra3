package net.buildtheearth.terraplusplus.generator.osm;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Works out a floor number for every highway way from the chain of ways that
 * connect to it (shared nodes).
 *
 * <p>Rules:
 * <ul>
 *   <li>A way with its own floor tag keeps it ({@code tagged}).</li>
 *   <li>An untagged way walks from both of its end nodes along connected
 *       untagged walkways. The walk stops at a way with a floor tag, or at a
 *       node with its own floor tag. It never passes through a stair.</li>
 *   <li>One floor found in total gives {@code derived} (clear).</li>
 *   <li>Two or more different floors give {@code conflict}; the caller must not guess.</li>
 *   <li>No floor found gives {@code unknown}.</li>
 * </ul>
 *
 * <p>Floor value: a negative {@code layer} first, else {@code level}. A range such as
 * {@code 0;-1} uses its first value.
 *
 * <p>This class only computes the answer. It does not change any placement by itself.
 */
public final class ChainFloorResolver {

    public static final String TAGGED = "tagged";
    public static final String DERIVED = "derived";
    public static final String CONFLICT = "conflict";
    public static final String UNKNOWN = "unknown";

    /** Highway types the walk may pass through. Stairs and roads are never walked. */
    private static final Set<String> WALK_TYPES = Set.of(
        "footway", "path", "corridor", "pedestrian");

    /** Input way: id, highway type, own floor (null if none), node ids in order. */
    public static final class Way {
        public final String id;
        public final String highway;
        public final Integer ownFloor;
        public final List<String> nodes;

        public Way(String id, String highway, Integer ownFloor, List<String> nodes) {
            this.id = id;
            this.highway = highway;
            this.ownFloor = ownFloor;
            this.nodes = nodes;
        }
    }

    /** Result for one way. {@code floor} is null unless status is tagged or derived. */
    public static final class Result {
        public final Integer floor;
        public final String status;

        Result(Integer floor, String status) {
            this.floor = floor;
            this.status = status;
        }

        @Override
        public String toString() {
            return status + (floor != null ? "(" + floor + ")" : "");
        }
    }

    private ChainFloorResolver() {
    }

    /**
     * Parses a floor value from raw tags. {@code layer} has priority: when it is below
     * ground it is the floor, whatever {@code level} says. Otherwise {@code level} is
     * used, and {@code layer} again when there is no usable {@code level}.
     *
     * @return the floor, or null when there is no usable value
     */
    public static Integer parseFloor(String layerRaw, String levelRaw) {
        Integer layer = layerRaw == null ? null : parseFirstInt(layerRaw);
        if (layer != null && layer < 0) return layer;
        Integer level = levelRaw == null ? null : parseFirstInt(levelRaw);
        return level != null ? level : layer;
    }

    /**
     * Whole floor of the first number of a value such as {@code 0;-1}. Decimals round down, so
     * {@code -4.7} is floor -5. Returns null if there is no number.
     */
    static Integer parseFirstInt(String raw) {
        String first = raw.split("[;,]")[0].trim();
        if (first.isEmpty()) return null;
        try {
            double v = Double.parseDouble(first);
            return Double.isFinite(v) ? (Integer) (int) Math.floor(v) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Resolves the floor of every highway way.
     *
     * @param ways      all highway ways in the area
     * @param nodeFloor floor of each tagged node, by node id
     * @return result per way id, in input order
     */
    public static Map<String, Result> resolve(List<Way> ways, Map<String, Integer> nodeFloor) {
        Map<String, Way> byId = new HashMap<>();
        Map<String, List<String>> nodeWays = new HashMap<>();
        for (Way w : ways) {
            byId.put(w.id, w);
            for (String n : w.nodes) {
                nodeWays.computeIfAbsent(n, k -> new ArrayList<>()).add(w.id);
            }
        }

        Map<String, Result> out = new LinkedHashMap<>();
        for (Way w : ways) {
            if (w.ownFloor != null) {
                out.put(w.id, new Result(w.ownFloor, TAGGED));
                continue;
            }
            if (w.nodes.size() < 1) {
                out.put(w.id, new Result(null, UNKNOWN));
                continue;
            }
            Set<Integer> vals = new HashSet<>();
            vals.addAll(walkFrom(w.nodes.get(0), w.id, byId, nodeWays, nodeFloor));
            vals.addAll(walkFrom(w.nodes.get(w.nodes.size() - 1), w.id, byId, nodeWays, nodeFloor));
            if (vals.size() == 1) {
                out.put(w.id, new Result(vals.iterator().next(), DERIVED));
            } else if (vals.size() > 1) {
                out.put(w.id, new Result(null, CONFLICT));
            } else {
                out.put(w.id, new Result(null, UNKNOWN));
            }
        }
        return out;
    }

    /** Floors reachable from a node through untagged walkways. */
    private static Set<Integer> walkFrom(String start, String ownId,
                                         Map<String, Way> byId,
                                         Map<String, List<String>> nodeWays,
                                         Map<String, Integer> nodeFloor) {
        Set<Integer> found = new HashSet<>();
        Integer own = nodeFloor.get(start);
        if (own != null) {
            found.add(own);
            return found;
        }
        Set<String> seenNodes = new HashSet<>();
        Set<String> seenWays = new HashSet<>();
        seenNodes.add(start);
        seenWays.add(ownId);
        Deque<String> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty()) {
            String n = queue.poll();
            for (String wid : nodeWays.getOrDefault(n, Collections.emptyList())) {
                if (!seenWays.add(wid)) continue;
                Way w = byId.get(wid);
                if (w == null || !WALK_TYPES.contains(w.highway)) continue;
                if (w.ownFloor != null) {
                    found.add(w.ownFloor);
                    continue;
                }
                for (String m : w.nodes) {
                    Integer mf = nodeFloor.get(m);
                    if (mf != null) {
                        found.add(mf);
                        continue;
                    }
                    if (seenNodes.add(m)) queue.add(m);
                }
            }
        }
        return found;
    }
}
