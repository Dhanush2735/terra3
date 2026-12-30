// ============================================================
// FILE: OsmStructureIndex.java
// CHANGES:
//   - Replaced unsynchronized AtomicLong+sleep race condition
//     with OverpassRateLimiter (one instance per endpoint)
//   - Disk cache check moved before thread pool submission
//     in getStructuresForChunkBlocking() and prefetchTiles()
//     — disk hits never consume a rate limit slot or thread
//     pool thread
//   - fetchTile() no longer does disk check (done by callers)
//   - DL_THREADS increased from 2 to 4
//   - pending map cleaned up on timeout
//   - setEnabled(true) resets all endpoint limiters
//   - All prior fixes retained (startYear/endYear fields,
//     null-on-partial-timeout, historical date parsing)
// ============================================================
package net.buildtheearth.terraplusplus.generator.osm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.historical.HistoricalDateParser;
import net.buildtheearth.terraplusplus.generator.util.OverpassRateLimiter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.buildtheearth.terraplusplus.util.HttpBody;

public class OsmStructureIndex {
    /** Warn once per session when Overpass hands back a non-JSON body
     *  (HTML/XML error page, proxy interstitial). Without this the
     *  same one-line warning would repeat for every tile. */
    private static final java.util.concurrent.atomic.AtomicBoolean BAD_BODY_WARNED =
        new java.util.concurrent.atomic.AtomicBoolean(false);


    private static final Logger LOGGER =
        LogManager.getLogger("Terra++Struct/OSM");

    // ── CONSTANTS ─────────────────────────────────────────────
    private static final double TILE_DEG       = 0.01;
    private static final double OVERLAP_MARGIN = 0.001;
    private static final int    MEM_CACHE_MAX  = 256;
    private static final int    HTTP_TIMEOUT_MS = 25000;
    private static final int    DL_THREADS      = 4; // increased from 2
    private static final int    MAX_CONSECUTIVE_FAILURES = 15;
    private static final long   DISK_TTL_MS     =
        30L * 24 * 60 * 60 * 1000;
    private static final long   TILE_WAIT_MS    = 200;
    private static final long   PAUSE_ON_FAILURES_MS = 30000;

    public static final double METRES_PER_BLOCK = 1.0;
    public static final double METRES_PER_FLOOR = 3.0;


    private static final String[] OVERPASS_ENDPOINTS = {
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
    };

    // ── RATE LIMITERS ─────────────────────────────────────────
    // One token bucket per endpoint.
    // Replaces the old unsynchronized AtomicLong+sleep
    // which had a race condition allowing simultaneous
    // requests that violated the rate limit.
    private final OverpassRateLimiter[] endpointLimiters;

    // ── ENUMS ─────────────────────────────────────────────────

    public enum StructureType {
        BUILDING, BUILDING_PART, ROAD, RAILWAY, BRIDGE,
        WALL, FENCE, GARDEN, PARK, FARMLAND, FOREST,
        MEADOW, PARKING, FOOTWAY, CYCLEWAY, STREET_LAMP,
        BARRIER, HEDGE,
        // ── extended OSM coverage ──
        SAND,      // natural=sand
        ROCK,      // natural=bare_rock|scree|shingle, landuse=quarry
        TREE_ROW,  // natural=tree_row (linear)
        TREE,      // natural=tree (node)
        PIER,      // man_made=pier|breakwater|groyne
        TOWER,     // man_made=tower|chimney|water_tower|... (node or small area)
        PYLON,     // power=tower|pole (node)
        SUBSTATION,// power=substation|plant (2D area)
        TRANSFORMER,// power=transformer (node or small area)
        RUNWAY,    // aeroway=runway|taxiway|helipad
        APRON,     // aeroway=apron (area)
        POOL,      // leisure=swimming_pool (area)
        BIOME_AREA, // mapped beach/wetland/mangrove/glacier
        PLATFORM,  // railway=platform (area or line)
        CANAL_TUNNEL, // navigable waterway=canal + tunnel=yes/canal
        NODE_FEATURE  // OSM point nodes mapped via OsmBlockMappingRegistry (bench, signals, buffer_stop, etc.)
    }

    /**
     * Architectural 3D cross-section shapes for underground tunnels, subways,
     * portals, and covered surface passages.
     */
    public enum TunnelShape {
        NONE,
        ARCHED_ROAD,       // Horseshoe vaulted highway / mountain road bore
        BOX_UNDERPASS,     // Cut-and-cover rectangular concrete box underpass
        UNDERWATER_TUBE,   // Reinforced tiled sub-river / sub-sea tunnel
        SUBWAY_TUBE,       // Circular/octagonal TBM metro tube with track trough
        RAIL_HORSESHOE,    // Stone-brick / brick vaulted mainline railway tunnel
        PEDESTRIAN_SUBWAY, // Bright tiled pedestrian / cycleway concourse
        SUBWAY_STAIRS,     // Sloped underground entrance staircase (street <-> concourse)
        CANAL_TUNNEL,      // Brick-vaulted navigable boat canal tunnel (water + towpath + air)
        AVALANCHE_GALLERY, // Mountain rock-shed (upslope wall + roof + open valley colonnade)
        BUILDING_PASSAGE   // Ground-level vaulted archway carved through a building
    }

    public enum BridgeStructure {
        BEAM, ARCH, TRUSS, SUSPENSION, CABLE_STAYED,
        VIADUCT, PEDESTRIAN, ROPE, AQUEDUCT, MOVABLE,
        BOARDWALK, CANTILEVER, COVERED,
        LOW_WATER_CROSSING, TRESTLE, FLOATING,
        SIMPLE_SUSPENSION, HUMPBACK, CLAPPER;

        public static BridgeStructure fromBridgeTag(
                String bridgeValue) {
            if (bridgeValue == null) return null;
            return switch (
                    bridgeValue.toLowerCase().trim()) {
                case "aqueduct"           -> AQUEDUCT;
                case "boardwalk"          -> BOARDWALK;
                case "cable-stayed",
                     "cable_stayed"       -> CABLE_STAYED;
                case "cantilever"         -> CANTILEVER;
                case "covered"            -> COVERED;
                case "low_water_crossing" ->
                    LOW_WATER_CROSSING;
                case "movable"            -> MOVABLE;
                case "trestle"            -> TRESTLE;
                case "viaduct"            -> VIADUCT;
                // taginfo: 234 ways say suspension_bridge
                // directly in the bridge tag
                case "suspension",
                     "suspension_bridge"  -> SUSPENSION;
                // 336 log bridges: felled logs -> wooden deck
                case "log_bridge"         -> BOARDWALK;
                default                   -> null;
            };
        }

        public static BridgeStructure fromStructureTag(
                String structureValue) {
            if (structureValue == null) return null;
            String v = structureValue.toLowerCase().trim();
            // taginfo: 40+ multi-values like "beam;arch" —
            // first token is the dominant structure
            int semi = v.indexOf(';');
            if (semi > 0) v = v.substring(0, semi).trim();
            return switch (v) {
                case "arch", "arch_bridge"  -> ARCH;
                case "beam", "girder",
                     "box_girder",
                     "plate_girder",
                     "slab"                 -> BEAM;
                case "truss", "through_truss",
                     "pony"                 -> TRUSS;
                case "suspension"           -> SUSPENSION;
                case "cable-stayed",
                     "cable_stayed"         -> CABLE_STAYED;
                case "floating", "pontoon"  -> FLOATING;
                case "simple-suspension",
                     "simple_suspension",
                     "hanging",
                     "swinging"             ->
                    SIMPLE_SUSPENSION;
                case "humpback",
                     "moon_bridge"          -> HUMPBACK;
                case "clapper"              -> CLAPPER;
                case "viaduct"              -> VIADUCT;
                case "aqueduct"             -> AQUEDUCT;
                case "movable", "drawbridge",
                     "swing", "bascule",
                     "lift"                 -> MOVABLE;
                case "rope", "rope_bridge"  -> ROPE;
                case "trestle"              -> TRESTLE;
                case "cantilever"           -> CANTILEVER;
                case "covered"              -> COVERED;
                case "boardwalk"            -> BOARDWALK;
                // taginfo additions: wooden variants (~210 uses)
                // render as plank decks
                case "log", "simple_wooden",
                     "wood", "plank"        -> BOARDWALK;
                default                     -> null;
            };
        }
    }

    // ── OSM NODE ──────────────────────────────────────────────

    public static class OsmNode {
        public final double lat, lon;
        public final long nodeId;

        public OsmNode(double lat, double lon) {
            this(lat, lon, 0L);
        }

        public OsmNode(double lat, double lon, long nodeId) {
            this.lat = lat;
            this.lon = lon;
            this.nodeId = nodeId;
        }
    }

    // ── OSM STRUCTURE ─────────────────────────────────────────

    public static class OsmStructure {
        public final StructureType   type;
        public final String          subType, name,
                                     material;
        public final String          roofShape,
                                     roofMaterial,
                                     surface;
        public final String          colour,
                                     roofColour;
        public final OsmNode[]       nodes;
        /** Courtyard/island rings for area relations; empty for simple ways. */
        public OsmNode[][]           innerRings = new OsmNode[0][];
        /** OSM element type ("node", "way", "relation", or "ml") & raw key=value tags. */
        public String                osmElementType = "way";
        public Map<String, String>   rawTags = java.util.Collections.emptyMap();
        /** Mapped entrance=* / door=* nodes attached to this building ring. */
        public OsmNode[]             entranceNodes = new OsmNode[0];
        /**
         * Explicit width=* tag in metres, 0 when untagged. Set
         * post-construction (like innerRings) so the many existing
         * constructor call sites stay untouched.
         */
        public double                explicitWidth = 0;
        /** Shape of a man_made=bridge area, whose nodes are only its long axis; null for every other way. */
        public OsmNode[]             outlineRing = null;
        /**
         * Key:layer vertical-context flags (set post-construction so existing
         * constructor signatures remain unchanged):
         *  - underground: physical subterranean object (location=underground or buried tunnel),
         *    never set from a bare negative layer=* alone.
         *  - buildingPassage: ground-level archway/covered passage (tunnel=building_passage / covered=yes).
         *  - hasValidLayerContext: way carries a physical vertical tag (bridge/tunnel/covered/steps/location).
         */
        public boolean               underground = false;
        public boolean               buildingPassage = false;
        public boolean               hasValidLayerContext = false;
        /** True only when a local Studio pack explicitly changed this building's layer tag. */
        public boolean               studioLayerOverride = false;
        public boolean               indoorUpperLevel = false;
        /**
         * 0D -> 1D link. Every power=tower|pole node within {@link #TOWER_LINK_RADIUS_M} of this
         * line's polyline, sorted along the line, so the conductor can run through their peaks
         * instead of being interpolated from the ground at the two ends of the way.
         * Filled by {@link #attachTowersToPowerLines} inside the single tile parse, therefore the
         * same in every run regardless of the order the chunks are generated in.
         */
        public OsmNode[]             towerNodes = new OsmNode[0];
        /** Metres along the line for each entry of {@link #towerNodes}. */
        public double[]              towerAlongM = new double[0];
        /** The tower's own height=* in metres, 0 when untagged. */
        public int[]                 towerHeightM = new int[0];
        /** Highest voltage of a line through that tower, 0 when untagged. */
        public int[]                 towerVoltage = new int[0];
        /**
         * On a TOWER structure: the highest voltage of any line that uses this tower node. Resolved
         * in the tile parse because the generator could only see the lines in its own chunk - a
         * tower on a chunk edge lost its line, fell back to the lowest tower class and was built a
         * few blocks shorter than the wire hanging on it assumed. That is one of the reasons the
         * conductor sat several blocks under the peak.
         */
        public int                   towerNodeVoltage = 0;
        /**
         * True when this way (a stair, an escalator, a passage) lies inside a building footprint of
         * the same tile. Decided in the tile parse, so the generator does not have to guess from
         * whatever buildings happen to be in the chunk it is working on - that guess is why an
         * indoor stair at Marienplatz 11 was still carving air through the building it stands in.
         */
        public boolean               insideBuilding = false;
        public TunnelShape           tunnelShape = TunnelShape.NONE;
        public String                levelTag = null;
        public String                inclineTag = null;
        public boolean               escalator = false;
        public int                   handrailMode = 0;
        public final boolean         isArea, isOneWay,
                                     isPart, tunnel,
                                     isRailBridge;
        public final long            osmId, parentOsmId;
        public final int             levels, lanes;
        /**
         * Vertical layer. Mutable only so {@link #applyChainFloors} can give a buried
         * path without its own {@code layer}/{@code level} the depth of the ways it joins.
         */
        public int                   layer;
        /** Floors of this way's nodes that carry their own tag (a lift, say), for the same rule. */
        public Map<Long, Integer>    nodeFloors = Map.of();
        public final double          height, minHeight,
                                     roofHeight,
                                     roofDirection;
        public final double          minLat, maxLat,
                                     minLon, maxLon;
        public final BridgeStructure bridgeStructure;
        public final int             startYear;
        public final int             endYear;

        public OsmStructure(StructureType type,
                String subType, String name,
                OsmNode[] nodes, boolean isArea,
                long osmId, String material,
                int levels, double height,
                String roofShape, String roofMaterial,
                String surface, int lanes,
                boolean isOneWay, double minHeight,
                double roofHeight, double roofDirection,
                String colour, String roofColour,
                boolean isPart, long parentOsmId,
                int layer, boolean tunnel,
                boolean isRailBridge,
                BridgeStructure bridgeStructure,
                int startYear, int endYear) {
            this.type            = type;
            this.subType         = subType;
            this.name            = name;
            this.nodes           = nodes;
            this.isArea          = isArea;
            this.osmId           = osmId;
            this.material        = material;
            this.levels          = levels;
            this.height          = height;
            this.roofShape       = roofShape;
            this.roofMaterial    = roofMaterial;
            this.surface         = surface;
            this.lanes           = lanes;
            this.isOneWay        = isOneWay;
            this.minHeight       = minHeight;
            this.roofHeight      = roofHeight;
            this.roofDirection   = roofDirection;
            this.colour          = colour;
            this.roofColour      = roofColour;
            this.isPart          = isPart;
            this.parentOsmId     = parentOsmId;
            this.layer           = layer;
            this.tunnel          = tunnel;
            this.isRailBridge    = isRailBridge;
            this.bridgeStructure =
                bridgeStructure != null
                    ? bridgeStructure
                    : BridgeStructure.BEAM;
            this.startYear       = startYear;
            this.endYear         = endYear;

            double mnLat = Double.MAX_VALUE,
                   mxLat = -Double.MAX_VALUE;
            double mnLon = Double.MAX_VALUE,
                   mxLon = -Double.MAX_VALUE;
            for (OsmNode n : nodes) {
                if (n.lat < mnLat) mnLat = n.lat;
                if (n.lat > mxLat) mxLat = n.lat;
                if (n.lon < mnLon) mnLon = n.lon;
                if (n.lon > mxLon) mxLon = n.lon;
            }
            this.minLat = mnLat; this.maxLat = mxLat;
            this.minLon = mnLon; this.maxLon = mxLon;
        }

        // Backward-compat — no dates
        public OsmStructure(StructureType type,
                String subType, String name,
                OsmNode[] nodes, boolean isArea,
                long osmId, String material,
                int levels, double height,
                String roofShape, String roofMaterial,
                String surface, int lanes,
                boolean isOneWay, double minHeight,
                double roofHeight, double roofDirection,
                String colour, String roofColour,
                boolean isPart, long parentOsmId,
                int layer, boolean tunnel,
                boolean isRailBridge,
                BridgeStructure bridgeStructure) {
            this(type, subType, name, nodes, isArea,
                osmId, material, levels, height,
                roofShape, roofMaterial, surface,
                lanes, isOneWay, minHeight, roofHeight,
                roofDirection, colour, roofColour,
                isPart, parentOsmId, layer, tunnel,
                isRailBridge, bridgeStructure,
                HistoricalDateParser.UNKNOWN_YEAR,
                HistoricalDateParser.UNKNOWN_YEAR);
        }

        // Minimal — no dates, no extended fields
        public OsmStructure(StructureType type,
                String subType, String name,
                OsmNode[] nodes, boolean isArea,
                long osmId, String material,
                int levels, double height,
                String roofShape, String roofMaterial,
                String surface, int lanes,
                boolean isOneWay) {
            this(type, subType, name, nodes, isArea,
                osmId, material, levels, height,
                roofShape, roofMaterial, surface,
                lanes, isOneWay, 0, 0, 0, null, null,
                false, 0, 0, false, false,
                BridgeStructure.BEAM,
                HistoricalDateParser.UNKNOWN_YEAR,
                HistoricalDateParser.UNKNOWN_YEAR);
        }

        public boolean containsPoint(
                double lat, double lon) {
            if (lat < minLat || lat > maxLat
                    || lon < minLon || lon > maxLon)
                return false;
            if (!isArea || nodes.length < 3)
                return false;
            if (!pointInPolygon(lat, lon, nodes)) return false;
            for (OsmNode[] ring : innerRings)
                if (ring != null && ring.length >= 3
                        && pointInPolygon(lat, lon, ring))
                    return false;
            return true;
        }

        public double distanceToLine(
                double lat, double lon) {
            // Longitude degrees shrink by cos(lat); without this
            // correction, N-S oriented ways were rendered too
            // narrow at higher latitudes (previously up to ~36%
            // at London's latitude).
            double cosLat = Math.cos(
                Math.toRadians(lat));
            double minD = Double.MAX_VALUE;
            for (int i = 0; i < nodes.length - 1;
                    i++) {
                double d = ptSegDist(
                    lat, lon * cosLat,
                    nodes[i].lat,
                    nodes[i].lon * cosLat,
                    nodes[i+1].lat,
                    nodes[i+1].lon * cosLat);
                if (d < minD) minD = d;
            }
            return minD * 111320.0;
        }

        public double resolvedHeightMetres() {
            if (height > 0) return height;
            if (levels > 0)
                return levels * METRES_PER_FLOOR;
            return -1;
        }

        public int resolvedHeightBlocks() {
            double h = resolvedHeightMetres();
            return h < 0
                ? -1
                : Math.max(1, (int) Math.round(h));
        }

        public int minHeightBlocks() {
            return (int) Math.round(minHeight);
        }

        public int roofHeightBlocks() {
            if (roofHeight > 0)
                return Math.max(1,
                    (int) Math.round(roofHeight));
            if (roofShape == null) return 1;
            return switch (
                    roofShape.toLowerCase()) {
                case "pyramidal"          -> 3;
                case "gabled", "hipped"   -> 2;
                case "dome", "onion"      -> 4;
                case "mansard"            -> 3;
                case "gambrel"            -> 3;
                case "saltbox"            -> 2;
                case "sawtooth"           -> 3;
                case "cone"               -> 3;
                case "apse"               -> 3;
                case "bell"               -> 4;
                case "side_hipped"        -> 2;
                case "half-hipped", "side_half-hipped" -> 2;
                case "half-dome", "round" -> 3;
                case "conical"            -> 3;
                case "gabled_row"         -> 2;
                case "lean_to", "mono_pitched" -> 1;
                default                   -> 1;
            };
        }

        public OsmNode startNode() {
            return nodes.length > 0
                ? nodes[0] : null;
        }

        public OsmNode endNode() {
            return nodes.length > 0
                ? nodes[nodes.length - 1] : null;
        }

        /**
         * Case-3 resolution, filled in once at load time by AsyncStructureManager (or
         * HistoricalStructureManager for the other path). `startYear` stays final and keeps
         * recording what the map data said; these record what the existence model decided.
         */
        public int     resolvedStart = 0;
        public boolean resolved      = false;
        public double  resolvedConf  = 0;

        public boolean isVisibleAt(int year) {
            if (resolved && startYear == HistoricalDateParser.UNKNOWN_YEAR) {
                // Modelled structure (case 3): hidden when the world is set to records only,
                // and hidden outside the interval the model can defend.
                if (!net.buildtheearth.terraplusplus.generator.historical.DateProvenance
                        .guessEnabled()) return false;
                if (resolvedStart == HistoricalDateParser.UNKNOWN_YEAR) return false;
                if (year < resolvedStart) return false;
                return endYear == HistoricalDateParser.UNKNOWN_YEAR || year <= endYear;
            }
            return HistoricalDateParser.isVisibleAt(
                startYear, endYear, year, true);
        }

        private static boolean pointInPolygon(
                double lat, double lon,
                OsmNode[] ring) {
            boolean inside = false;
            for (int i = 0, j = ring.length - 1;
                    i < ring.length; j = i++) {
                if (((ring[i].lat > lat)
                            != (ring[j].lat > lat))
                        && (lon < (ring[j].lon
                            - ring[i].lon)
                            * (lat - ring[i].lat)
                            / (ring[j].lat
                                - ring[i].lat)
                            + ring[i].lon))
                    inside = !inside;
            }
            return inside;
        }

        public static double ptSegDist(
                double px, double py,
                double ax, double ay,
                double bx, double by) {
            double dx = bx - ax, dy = by - ay;
            double len2 = dx * dx + dy * dy;
            if (len2 < 1e-20) {
                double ex = px - ax, ey = py - ay;
                return Math.sqrt(
                    ex * ex + ey * ey);
            }
            double t = Math.max(0, Math.min(1,
                ((px - ax) * dx
                    + (py - ay) * dy) / len2));
            double cx2 = ax + t * dx - px;
            double cy2 = ay + t * dy - py;
            return Math.sqrt(cx2*cx2 + cy2*cy2);
        }
    }

    // ── STRUCTURE TILE ────────────────────────────────────────

    public static class StructureTile {
        public final OsmStructure[] structures;
        public final boolean        valid;
        public final long           fetchTimeMs;

        public StructureTile(OsmStructure[] structures,
                boolean valid) {
            this.structures  = structures;
            this.valid       = valid;
            this.fetchTimeMs =
                System.currentTimeMillis();
        }

        /** A successful source response containing no structures. */
        public static final StructureTile EMPTY =
            new StructureTile(
                new OsmStructure[0], true);
        /** Source unavailable/timeout: callers must retry, never finalise empty. */
        public static final StructureTile FAILED =
            new StructureTile(
                new OsmStructure[0], false);
    }

    // ── FIELDS ────────────────────────────────────────────────

    private final ConcurrentHashMap<Long,
        StructureTile> memCache =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long,
        CompletableFuture<StructureTile>> pending =
        new ConcurrentHashMap<>();
    private final ExecutorService dlPool;
    private final AtomicInteger endpointIdx =
        new AtomicInteger(0);
    private final AtomicInteger totalQueries =
        new AtomicInteger(0);
    private final AtomicInteger dbgCount =
        new AtomicInteger(0);
    private final Path    diskDir;
    private final boolean diskOk;
    private volatile boolean enabled = true;
    private volatile int  consecutiveFailures = 0;
    private volatile long pauseUntilMs = 0;

    // ── CONSTRUCTOR ───────────────────────────────────────────

    private final net.buildtheearth.terraplusplus.config.WorldWayPatch localPatch;
    private final java.util.Set<Long> studioTargetTraceLogged =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    public boolean reserved(MicrosoftIndex.MicrosoftBuilding b){
        return localPatch.hasReserve(b.osmId)||(localPatch.near(b.minLat,b.maxLat,b.minLon,b.maxLon)&&localPatch.replaces(b.polygon));
    }
    public boolean reserved(SourceCooperativeIndex.VidaBuilding b){
        return localPatch.near(b.minLat,b.maxLat,b.minLon,b.maxLon)&&reservedNodes(b.nodes);
    }
    private boolean reservedNodes(OsmNode[] nodes){
        return nodes!=null&&localPatch.replaces(java.util.Arrays.stream(nodes).map(n->new double[]{n.lat,n.lon}).toArray(double[][]::new));
    }
    public boolean reservedFallback(OsmStructure s){
        return !s.underground&&(s.type==StructureType.BUILDING||s.type==StructureType.BUILDING_PART)
            &&localPatch.near(s.minLat,s.maxLat,s.minLon,s.maxLon)&&reservedNodes(s.nodes);
    }
    public OsmStructureIndex() {this(net.buildtheearth.terraplusplus.config.WorldWayPatch.EMPTY);}
    public OsmStructureIndex(net.buildtheearth.terraplusplus.config.WorldWayPatch localPatch) {
        this.localPatch=java.util.Objects.requireNonNull(localPatch);
        if(!localPatch.empty())LOGGER.info("[World Studio] Generator OSM way overrides active");
        // One rate limiter per endpoint — parallel
        // fetches to different endpoints never block
        // each other. Fixes the AtomicLong race that
        // could allow simultaneous requests.
        this.endpointLimiters =
            new OverpassRateLimiter[
                OVERPASS_ENDPOINTS.length];
        for (int i = 0;
                i < OVERPASS_ENDPOINTS.length; i++) {
            endpointLimiters[i] =
                OverpassRateLimiter.forOsmEndpoint(
                    epName(OVERPASS_ENDPOINTS[i]));
        }

        this.dlPool = Executors.newFixedThreadPool(
            DL_THREADS, r -> {
                Thread t = new Thread(r,
                    "Terra++OSM-Struct");
                t.setDaemon(true);
                return t;
            });

        Path dir = net.buildtheearth.terraplusplus.util.TerraCachePaths.dir("osm_structures_v6"); // v6: site-relation filter, S3DB inheritance, Carto areas/symbols/zones
        boolean ok = false;
        try {
            Files.createDirectories(dir);
            ok = true;
        } catch (Exception e) {
            LOGGER.warn(
                "Structure disk cache failed: {}",
                e.getMessage());
        }
        this.diskDir = dir;
        this.diskOk  = ok;

        LOGGER.info("OsmStructureIndex init "
            + "(disk={}, endpoints={}, "
            + "threads={})",
            ok, OVERPASS_ENDPOINTS.length,
            DL_THREADS);
    }

    // ── PUBLIC API ────────────────────────────────────────────

    public StructureTile query(
            double lat, double lon) {
        if (!enabled || lat <= -85 || lat >= 85)
            return StructureTile.EMPTY;
        if (System.currentTimeMillis()
                < pauseUntilMs)
            return StructureTile.FAILED;

        long key = tileKey(lat, lon);
        StructureTile cached = memCache.get(key);
        if (cached != null) return cached;

        // Disk check before thread pool
        if (diskOk) {
            StructureTile disk = loadDisk(key);
            if (disk != null) {
                memCache.put(key, disk);
                return disk;
            }
        }

        CompletableFuture<StructureTile> future =
            pending.computeIfAbsent(key, k -> {
                double tLat = Math.floor(
                    lat / TILE_DEG) * TILE_DEG;
                double tLon = Math.floor(
                    lon / TILE_DEG) * TILE_DEG;
                return CompletableFuture.supplyAsync(
                    () -> fetchTile(k, tLat, tLon),
                    dlPool);
            });
        try {
            return future.get(TILE_WAIT_MS,
                TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return StructureTile.FAILED;
        }
    }

    public List<OsmStructure> getStructuresAt(
            double lat, double lon,
            TerraWorldConfig config) {
        try {
            return collectFromKeys(
                getTileKeysForPoint(lat, lon),
                lat - 0.0005, lat + 0.0005,
                lon - 0.0005, lon + 0.0005,
                config, false);
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * True when every tile this area needs is already in memory (loaded or
     * known-bad). False means {@link #getStructuresForChunk} would answer
     * "nothing here" for a tile it has simply never seen.
     *
     * The distinction matters: the non-blocking path skips tiles that are not
     * resident and returns an EMPTY LIST, which every caller reads as a real
     * answer ("this place has no structures"). The refresh engine then clears
     * the chunk and marks it done. newworld16: Secunderabad West station was
     * built correctly while the chunks were generated away from the player, then
     * wiped the moment the player walked up, because by then the tile was no
     * longer in memory and the answer came back empty instead of "not ready".
     */
    public boolean hasResidentTiles(
            double minLat, double maxLat,
            double minLon, double maxLon) {
        try {
            for (long key : getTileKeysForArea(
                    minLat, maxLat, minLon, maxLon))
                if (!memCache.containsKey(key)) return false;
            return true;
        } catch (Exception e) {
            return true;        // square with the old behaviour on error
        }
    }

    public List<OsmStructure> getStructuresForChunk(
            double minLat, double maxLat,
            double minLon, double maxLon,
            TerraWorldConfig config) {
        try {
            return collectFromKeys(
                getTileKeysForArea(
                    minLat, maxLat, minLon, maxLon),
                minLat - OVERLAP_MARGIN,
                maxLat + OVERLAP_MARGIN,
                minLon - OVERLAP_MARGIN,
                maxLon + OVERLAP_MARGIN,
                config, false);
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Blocking fetch. Returns null on partial timeout.
     *
     * Disk cache for ALL needed tiles is checked here,
     * before any tile is submitted to the thread pool.
     * Only truly missing tiles trigger network fetches.
     */
    public List<OsmStructure>
            getStructuresForChunkBlocking(
            double minLat, double maxLat,
            double minLon, double maxLon,
            TerraWorldConfig config,
            long timeoutMs) {
        try {
            Set<Long> neededKeys =
                getTileKeysForArea(
                    minLat, maxLat, minLon, maxLon);

            // ── DISK CHECK FOR ALL TILES FIRST ────────
            // Done here, before thread pool submission.
            // Any tile found on disk is loaded for free
            // — no rate limit slot, no thread consumed.
            if (diskOk) {
                for (long key : neededKeys) {
                    if (memCache.containsKey(key))
                        continue;
                    StructureTile disk =
                        loadDisk(key);
                    if (disk != null)
                        memCache.put(key, disk);
                }
            }

            // Find tiles still missing after disk check.
            // Invalid (FAILED) cached tiles count as missing so
            // a transient bad response can never permanently
            // stall the refresh pipeline.
            Set<Long> missingKeys = new HashSet<>();
            for (long key : neededKeys) {
                StructureTile t = memCache.get(key);
                if (t == null) { missingKeys.add(key); continue; }
                if (!t.valid) {
                    memCache.remove(key, t);
                    missingKeys.add(key);
                }
            }

            if (missingKeys.isEmpty())
                return collectFromKeys(neededKeys,
                    minLat - OVERLAP_MARGIN,
                    maxLat + OVERLAP_MARGIN,
                    minLon - OVERLAP_MARGIN,
                    maxLon + OVERLAP_MARGIN,
                    config, false);

            // COLD-START BATCHING: 2+ missing tiles = one
            // area request instead of N rate-limited singles.
            if (missingKeys.size() >= 2) {
                Set<Long> got =
                    fetchMissingAsBatches(missingKeys);
                missingKeys.removeAll(got);
                if (missingKeys.isEmpty())
                    return collectFromKeys(neededKeys,
                        minLat - OVERLAP_MARGIN,
                        maxLat + OVERLAP_MARGIN,
                        minLon - OVERLAP_MARGIN,
                        maxLon + OVERLAP_MARGIN,
                        config, false);
            }

            // Submit network fetches for missing tiles
            List<CompletableFuture<StructureTile>>
                futures = new ArrayList<>();
            for (long key : missingKeys) {
                int tLatI = (int)(key >> 32);
                int tLonI = (int) key;
                double tLat = tLatI * TILE_DEG;
                double tLon = tLonI * TILE_DEG;
                CompletableFuture<StructureTile> f =
                    pending.computeIfAbsent(key,
                        k -> CompletableFuture
                            .supplyAsync(
                                () -> fetchTile(
                                    k, tLat, tLon),
                                dlPool));
                futures.add(f);
            }

            boolean timedOut = false;
            try {
                CompletableFuture.allOf(
                    futures.toArray(
                        new CompletableFuture[0]))
                    .get(timeoutMs,
                        TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                timedOut = true;
            } catch (Exception e) {
                LOGGER.debug(
                    "Blocking fetch error: {}",
                    e.getMessage());
            }

            if (timedOut) {
                int loaded = 0;
                for (long key : missingKeys)
                    if (memCache.containsKey(key))
                        loaded++;
                if (loaded < missingKeys.size()) {
                    // Clean up futures for keys that
                    // did not complete in time
                    for (long key : missingKeys) {
                        if (!memCache.containsKey(
                                key)) {
                            CompletableFuture<
                                StructureTile> f =
                                pending.get(key);
                            if (f != null
                                    && f.isDone()
                                    == false)
                                pending.remove(
                                    key, f);
                        }
                    }
                    if (dbgCount
                            .getAndIncrement() < 20)
                        LOGGER.info(
                            "BLOCKING TIMEOUT: "
                            + "{}/{} tiles in "
                            + "{}ms — null",
                            loaded,
                            missingKeys.size(),
                            timeoutMs);
                    return null;
                }
                if (dbgCount
                        .getAndIncrement() < 20)
                    LOGGER.info(
                        "BLOCKING TIMEOUT resolved:"
                        + " all {} tiles loaded",
                        missingKeys.size());
            }

            // A failed/missing tile is retryable source state, not proof that
            // this geographic area contains no structures.
            for (long key : neededKeys) {
                StructureTile tile = memCache.get(key);
                if (tile == null || !tile.valid)
                    return null;
            }

            return collectFromKeys(neededKeys,
                minLat - OVERLAP_MARGIN,
                maxLat + OVERLAP_MARGIN,
                minLon - OVERLAP_MARGIN,
                maxLon + OVERLAP_MARGIN,
                config, false);

        } catch (Exception e) {
            LOGGER.debug(
                "getStructuresForChunkBlocking: {}",
                e.getMessage());
            return null;
        }
    }

    /**
     * Ensures a tile is actually resident in {@code memCache}, hydrating it from the
     * disk cache when possible. Endpoint-planning callers immediately follow this with
     * a cache-only {@link #getStructuresForChunk} query, so file existence alone is
     * not enough to report the tile as loaded.
     */
    private StructureTile getCachedOrLoadDisk(long key) {
        StructureTile cached = memCache.get(key);
        if (cached != null && cached.valid) return cached;
        if (!diskOk) return cached;

        StructureTile disk = loadDisk(key);
        if (disk == null || !disk.valid) return cached;
        while (true) {
            cached = memCache.get(key);
            if (cached != null && cached.valid) return cached;
            if (cached == null) {
                if (memCache.putIfAbsent(key, disk) == null) return disk;
            } else if (memCache.replace(key, cached, disk)) {
                return disk;
            }
        }
    }

    /**
     * Returns true only when every tile has usable structure data resident in memory.
     * A disk-cache file is loaded into memory before success is reported, and failed
     * placeholder tiles are not considered ready.
     */
    public boolean areTilesLoaded(
            double minLat, double maxLat,
            double minLon, double maxLon) {
        for (long key : getTileKeysForArea(
                minLat, maxLat, minLon, maxLon)) {
            StructureTile tile = getCachedOrLoadDisk(key);
            if (tile == null || !tile.valid) return false;
        }
        return true;
    }

    /**
     * Prefetch tiles for an area.
     * Disk check happens before thread pool submission.
     */
    public void prefetchTiles(double minLat,
            double maxLat, double minLon,
            double maxLon) {
        // Collect genuinely missing tiles (mem + disk checked
        // first: cache hits never cost a token or a thread).
        Set<Long> missing = new HashSet<>();
        for (long key : getTileKeysForArea(
                minLat, maxLat, minLon, maxLon)) {
            if (memCache.containsKey(key)) continue;
            if (pending.containsKey(key)) continue;
            if (diskOk) {
                StructureTile disk = loadDisk(key);
                if (disk != null) {
                    memCache.put(key, disk);
                    continue;
                }
            }
            missing.add(key);
        }
        if (missing.isEmpty()) return;

        if (missing.size() >= 2) {
            // Cold start: one batched area request. Register a
            // pending future per tile so concurrent callers wait
            // on the batch instead of firing their own fetches.
            Map<Long, CompletableFuture<StructureTile>> claimed =
                new HashMap<>();
            for (long key : missing) {
                CompletableFuture<StructureTile> f =
                    new CompletableFuture<>();
                if (pending.putIfAbsent(key, f) == null)
                    claimed.put(key, f);
            }
            if (claimed.isEmpty()) return;
            dlPool.submit(() -> {
                Set<Long> got = fetchMissingAsBatches(
                    claimed.keySet());
                for (var e : claimed.entrySet()) {
                    if (!got.contains(e.getKey())) {
                        // fall back to single-tile path
                        long k = e.getKey();
                        int tLatI = (int)(k >> 32);
                        int tLonI = (int) k;
                        StructureTile st = fetchTile(k,
                            tLatI * TILE_DEG,
                            tLonI * TILE_DEG);
                        e.getValue().complete(st);
                        pending.remove(k, e.getValue());
                    } else {
                        // fetchBatch completed+removed it;
                        // ensure future is resolved.
                        StructureTile st =
                            memCache.get(e.getKey());
                        if (!e.getValue().isDone())
                            e.getValue().complete(st != null
                                ? st : StructureTile.FAILED);
                        pending.remove(e.getKey(),
                            e.getValue());
                    }
                }
            });
            return;
        }

        for (long key : missing) {
            int tLatI = (int)(key >> 32);
            int tLonI = (int) key;
            double tLat = tLatI * TILE_DEG;
            double tLon = tLonI * TILE_DEG;
            pending.computeIfAbsent(key,
                k -> CompletableFuture.supplyAsync(
                    () -> fetchTile(k, tLat, tLon),
                    dlPool));
        }
    }

    public int     getCacheSize()    { return memCache.size(); }
    public int     getTotalQueries() { return totalQueries.get(); }
    public boolean isEnabled()       { return enabled; }

    public void setEnabled(boolean e) {
        this.enabled = e;
        if (e) {
            consecutiveFailures = 0;
            pauseUntilMs = 0;
            // Restore burst capacity on all endpoints
            for (OverpassRateLimiter lim :
                    endpointLimiters)
                lim.reset();
        }
    }

    // ── TILE KEYS ─────────────────────────────────────────────

    private long tileKey(double lat, double lon) {
        int tLat = (int) Math.floor(lat / TILE_DEG);
        int tLon = (int) Math.floor(lon / TILE_DEG);
        return ((long) tLat << 32)
            | (tLon & 0xFFFFFFFFL);
    }

    private Set<Long> getTileKeysForPoint(
            double lat, double lon) {
        Set<Long> keys = new HashSet<>();
        keys.add(tileKey(lat, lon));
        double tLat =
            Math.floor(lat / TILE_DEG) * TILE_DEG;
        double tLon =
            Math.floor(lon / TILE_DEG) * TILE_DEG;
        boolean nS =
            (lat - tLat) < OVERLAP_MARGIN;
        boolean nN =
            ((tLat + TILE_DEG) - lat) < OVERLAP_MARGIN;
        boolean nW =
            (lon - tLon) < OVERLAP_MARGIN;
        boolean nE =
            ((tLon + TILE_DEG) - lon) < OVERLAP_MARGIN;
        if (nS) keys.add(tileKey(
            lat - OVERLAP_MARGIN, lon));
        if (nN) keys.add(tileKey(
            lat + OVERLAP_MARGIN, lon));
        if (nW) keys.add(tileKey(
            lat, lon - OVERLAP_MARGIN));
        if (nE) keys.add(tileKey(
            lat, lon + OVERLAP_MARGIN));
        if (nS && nW) keys.add(tileKey(
            lat - OVERLAP_MARGIN,
            lon - OVERLAP_MARGIN));
        if (nS && nE) keys.add(tileKey(
            lat - OVERLAP_MARGIN,
            lon + OVERLAP_MARGIN));
        if (nN && nW) keys.add(tileKey(
            lat + OVERLAP_MARGIN,
            lon - OVERLAP_MARGIN));
        if (nN && nE) keys.add(tileKey(
            lat + OVERLAP_MARGIN,
            lon + OVERLAP_MARGIN));
        return keys;
    }

    private Set<Long> getTileKeysForArea(
            double minLat, double maxLat,
            double minLon, double maxLon) {
        Set<Long> keys = new HashSet<>();
        for (double tLat = Math.floor(
                (minLat - OVERLAP_MARGIN)
                / TILE_DEG) * TILE_DEG;
                tLat <= maxLat + OVERLAP_MARGIN;
                tLat += TILE_DEG)
            for (double tLon = Math.floor(
                    (minLon - OVERLAP_MARGIN)
                    / TILE_DEG) * TILE_DEG;
                    tLon <= maxLon + OVERLAP_MARGIN;
                    tLon += TILE_DEG)
                keys.add(tileKey(
                    tLat + TILE_DEG / 2,
                    tLon + TILE_DEG / 2));
        return keys;
    }

    // ── COLLECT ───────────────────────────────────────────────

    private List<OsmStructure> collectFromKeys(
            Set<Long> tileKeys,
            double qMinLat, double qMaxLat,
            double qMinLon, double qMaxLon,
            TerraWorldConfig config,
            boolean triggerFetch) {
        List<OsmStructure> result = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();
        for (long key : tileKeys) {
            StructureTile tile =
                memCache.get(key);
            if (tile == null && triggerFetch) {
                int tLatI = (int)(key >> 32);
                int tLonI = (int) key;
                tile = query(
                    tLatI * TILE_DEG + TILE_DEG / 2,
                    tLonI * TILE_DEG + TILE_DEG / 2);
            }
            if (tile == null || !tile.valid
                    || tile.structures.length == 0)
                continue;
            for (OsmStructure s : tile.structures) {
                if (!isEnabled(s.type, config))
                    continue;
                if (s.maxLat < qMinLat
                        || s.minLat > qMaxLat
                        || s.maxLon < qMinLon
                        || s.minLon > qMaxLon)
                    continue;
                if (s.osmId != 0
                        && !seenIds.add(s.osmId))
                    continue;
                result.add(s);
            }
        }
        dropCoveredCarriageways(result);
        return result;
    }

    private boolean isEnabled(StructureType type,
            TerraWorldConfig config) {
        return switch (type) {
            case BUILDING,
                 BUILDING_PART,
                 TOWER          -> config.buildings;
            case ROAD, FOOTWAY,
                 CYCLEWAY       -> config.roads;
            case RAILWAY,
                 PLATFORM       -> config.railways;
            case BRIDGE, PIER   -> config.bridges;
            case CANAL_TUNNEL   -> config.roads || config.railways || config.bridges;
            case WALL, FENCE,
                 BARRIER        -> config.walls;
            case GARDEN, PARK,
                 HEDGE, POOL    -> config.gardens;
            case FARMLAND, FOREST,
                 MEADOW, PARKING,
                 SAND, ROCK, TREE_ROW,
                 TREE, RUNWAY,
                 APRON, BIOME_AREA -> config.landuse;
            case STREET_LAMP   -> config.streetLights;
            // poles, pylons and point props are structure, not lighting
            case PYLON,
                 TRANSFORMER,
                 NODE_FEATURE   -> true;
            // switchyards follow the building switch: they are built structures, not landuse
            case SUBSTATION -> config.buildings;
        };
    }

    // ── FETCH ─────────────────────────────────────────────────

    /**
     * Network fetch only — disk check is done by all
     * callers before this task is submitted.
     *
     * Picks the best available endpoint and acquires
     * that endpoint's rate limiter token. Threads
     * fetching from different endpoints are never
     * blocked by each other.
     */
    /**
     * Full-coverage query for an arbitrary bbox. Used by both the
     * single-tile fetch and the cold-start batch fetch.
     */
    private static String buildQuery(String bbox, int timeoutSec) {
        // Full-coverage query. Every tag family the generator can render is
        // requested here. Values are whitelisted per family (an unfiltered
        // landuse/natural fetch would return huge residential/industrial
        // polygons that cannot be rendered meaningfully and would multiply
        // payload size). Combined with gzip transfer-encoding this stays
        // cheaper on the wire than the old uncompressed narrow query while
        // covering roughly twice the feature types.
        String queryStr = "[out:json][timeout:" + timeoutSec + "];("
            + "relation[\"amenity\"=\"parking\"](" + bbox + ");"
            + "way[\"building\"](" + bbox + ");"
            + "relation[\"building\"]"
            + "(" + bbox + ");"
            + "way[\"building:part\"]"
            + "(" + bbox + ");"
            + "relation[\"building:part\"]"
            + "(" + bbox + ");"
            + "way[\"highway\"](" + bbox + ");"
            + "relation[\"railway\"=\"platform\"][\"type\"=\"multipolygon\"](" + bbox + ");"
            + "way[\"railway\"~\"^(rail|light_rail"
            + "|subway|tram|narrow_gauge|funicular"
            + "|monorail|platform)$\"](" + bbox + ");"
            + "way[\"bridge\"](" + bbox + ");"
            + "node[\"bridge:support\"](" + bbox + ");"
            + "way[\"bridge:support\"](" + bbox + ");"
            // Some mapped bridges are multipolygon/route relations whose
            // member ways carry no individual bridge tag.
            + "relation[\"bridge\"](" + bbox + ");"
            + "way[\"barrier\"~\"^(wall|fence|hedge"
            + "|retaining_wall|city_wall|guard_rail"
            + "|jersey_barrier|handrail)$\"](" + bbox + ");"
            + "way[\"landuse\"~\"^(farmland|forest"
            + "|meadow|grass|orchard|vineyard"
            + "|parking|allotments|cemetery|quarry"
            + "|recreation_ground|village_green"
            + "|plant_nursery|flowerbed|farmyard"
            + "|industrial|commercial|retail)$\"](" + bbox + ");"
            + "relation[\"landuse\"~\"^(farmland"
            + "|forest|meadow|grass|orchard"
            + "|vineyard|allotments|cemetery"
            + "|recreation_ground|village_green"
            + "|industrial|commercial|retail)$\"](" + bbox + ");"
            + "way[\"leisure\"~\"^(park|garden"
            + "|playground|pitch|golf_course"
            + "|recreation_ground|dog_park"
            + "|swimming_pool|ice_rink|track)$\"](" + bbox + ");"
            + "relation[\"leisure\"~\"^(park|garden"
            + "|golf_course|recreation_ground)$\"](" + bbox + ");"
            + "way[\"golf\"~\"^(bunker|green|fairway|tee)$\"](" + bbox + ");"
            + "way[\"natural\"~\"^(wood|scrub|heath"
            + "|grassland|beach|sand|bare_rock"
            + "|scree|shingle|mud|cliff|tree_row|wetland|glacier|mangrove)$\"]"
            + "(" + bbox + ");"
            + "relation[\"natural\"~\"^(wood|scrub"
            + "|heath|grassland|beach"
            + "|sand|mud|wetland|glacier|mangrove)$\"](" + bbox + ");"
            + "way[\"amenity\"~\"^(parking"
            + "|marketplace|grave_yard|fountain"
            + "|school|university|college|hospital)$\"]"
            + "(" + bbox + ");"
            + "way[\"man_made\"~\"^(pier|breakwater"
            + "|groyne|embankment|dyke|pipeline|tower"
            + "|storage_tank|silo|water_tower|cooling_tower"
            + "|chimney|lighthouse|windmill|obelisk|crane|cross)$\"]"
            + "(" + bbox + ");"
            + "node[\"man_made\"~\"^(tower|chimney"
            + "|water_tower|cooling_tower|lighthouse|mast"
            + "|flagpole|windmill|obelisk|crane|cross"
            + "|communications_tower)$\"]"
            + "(" + bbox + ");"
            + "way[\"aeroway\"~\"^(runway|taxiway"
            + "|apron|helipad)$\"](" + bbox + ");"
            + "node[\"power\"~\"^(tower|pole|generator)$\"]"
            + "(" + bbox + ");"
            // the WIRES: without this clause the index never sees a power=line
            // way, so phyons stand alone and way/243231103 (Hyderabad, 132 kV)
            // has no conductor at all.
            + "way[\"power\"~\"^(line|minor_line|cable)$\"]"
            + "(" + bbox + ");"
            + "way[\"waterway\"~\"^(dam"
            + "|weir)$\"](" + bbox + ");"
            + "way[\"waterway\"=\"canal\"][\"tunnel\"]"
            + "(" + bbox + ");"
            + "node[\"highway\"~\"^(street_lamp|traffic_signals|bus_stop)$\"]"
            + "(" + bbox + ");"
            + "node[\"amenity\"~\"^(bench|waste_basket"
            + "|recycling|fountain|drinking_water|post_box"
            + "|bicycle_parking|charging_station|shelter)$\"]"
            + "(" + bbox + ");"
            + "node[\"leisure\"=\"picnic_table\"](" + bbox + ");"
            + "node[\"barrier\"~\"^(bollard|cycle_barrier|gate|lift_gate)$\"]"
            + "(" + bbox + ");"
            + "node[\"railway\"~\"^(subway_entrance"
            + "|buffer_stop|switch)$\"]"
            + "(" + bbox + ");"
            + "node[\"entrance\"]"
            + "(" + bbox + ");"
            + "node[\"natural\"=\"tree\"]"
            + "(" + bbox + ");"
            + "node[\"tourism\"~\"^(artwork|hotel|hostel|museum|gallery)$\"]"
            + "(" + bbox + ");"
            + "way[\"historic\"~\"^(monument|memorial|city_gate|arch|castle|fort)$\"]"
            + "(" + bbox + ");"
            // CONTEXT POIs: point features that carry the IDENTITY of the
            // structure they stand inside (way 635428057 is an anonymous
            // building=transportation box; the railway=station node inside
            // it holds the name, the network and the real type).
            + "node[\"railway\"~\"^(station|halt)$\"]"
            + "(" + bbox + ");"
            + "node[\"public_transport\"=\"station\"]"
            + "(" + bbox + ");"
            + "node[\"amenity\"~\"^(place_of_worship|restaurant|cafe|fast_food|pub|bank|pharmacy|school|hospital)$\"]"
            + "(" + bbox + ");"
            + "node[\"shop\"](" + bbox + ");"
            + "node[\"historic\"~\"^(monument|memorial|wayside_cross|city_gate"
            + "|castle|fort|ruins)$\"]"
            + "(" + bbox + ");"
            // BRIDGE OUTLINES: man_made=bridge areas are the
            // identity carriers of major bridges (Durgam Cheruvu
            // 761604461: bridge:structure=suspension + name +
            // wikidata live on the OUTLINE; the two carriageway
            // ways 852586032/35 inside it carry only geometry).
            // Not rendered directly — enrichBridgesFromOutlines()
            // lets contained bridge ways inherit from them.
            + "way[\"man_made\"=\"bridge\"]"
            + "(" + bbox + ");"
            + "relation[\"man_made\"=\"bridge\"]"
            + "(" + bbox + ");"
            + ");out body geom;";
        return queryStr;
    }

    // ── COLD-START BATCH FETCH ────────────────────────────────
    // One Overpass request per AREA instead of per tile.
    // A 5x5-tile batch costs ONE rate-limit token and one HTTP
    // round-trip; fetched individually the same area costs 25
    // tokens = 25+ seconds of rate-limit waiting on a cold start.
    // Measured (dense Hyderabad, 0.05 deg): 1 request, ~6 MB
    // gzipped stream, ~12 s -- vs 30-80 s tile-by-tile.
    private static final int BATCH_MAX_TILES   = 30;
    private static final int BATCH_TIMEOUT_SEC = 60;
    private static final int BATCH_HTTP_READ_MS = 75000;

    /**
     * Fetch a rectangle of tiles in one Overpass request and
     * populate the per-tile caches. Returns the set of tile keys
     * successfully cached (empty on total failure).
     *
     * Correctness: a tile is a subset of the batch bbox, so the
     * batch result is a superset of every per-tile result.
     * Elements are assigned to each tile their bounding box
     * overlaps (plus OVERLAP_MARGIN) -- the same bbox test
     * collectFromKeys() applies at query time. Tiles with no
     * elements are cached as EMPTY (valid), so ocean/rural areas
     * never trigger a refetch.
     */
    private Set<Long> fetchBatch(int tLatMin, int tLatMax,
            int tLonMin, int tLonMax) {
        Set<Long> done = new HashSet<>();
        if (System.currentTimeMillis() < pauseUntilMs)
            return done;

        double minLat = tLatMin * TILE_DEG;
        double maxLat = (tLatMax + 1) * TILE_DEG;
        double minLon = tLonMin * TILE_DEG;
        double maxLon = (tLonMax + 1) * TILE_DEG;
        String bbox = String.format("%.6f,%.6f,%.6f,%.6f",
            minLat, minLon, maxLat, maxLon);
        String queryStr = buildQuery(bbox, BATCH_TIMEOUT_SEC);

        totalQueries.incrementAndGet();

        // ── OSM-BATCH-FIRST (fast-download fix, phase 2) ──────
        // The whole batch block (max 5x6 tiles = 0.05°x0.06° =
        // 0.003 deg²) fits api.osm.org's 0.25 deg² cap ~80x
        // over. One GET replaces an Overpass query that waits
        // in the busy public queue — measured 86-370s there vs
        // 1.5-7s on the API. The 50k-node cap can 400 on very
        // dense multi-tile blocks; that failure falls straight
        // through to the Overpass path below unchanged.
        String json = fetchViaOsmApi(minLat, minLon,
            maxLat, maxLon);
        if (json != null && json.length() > 40) {
            LOGGER.info("BATCH via api.osm.org "
                + "[{}..{},{}..{}]: one request",
                tLatMin, tLatMax, tLonMin, tLonMax);
        } else {
            json = null;
        }

        // Endpoint order: soonest-available first (same policy
        // as fetchTile).
        int lastGood = endpointIdx.get()
            % OVERPASS_ENDPOINTS.length;
        Integer[] order =
            new Integer[OVERPASS_ENDPOINTS.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> {
            long wa = endpointLimiters[a].msUntilNextToken();
            long wb = endpointLimiters[b].msUntilNextToken();
            if (wa != wb) return Long.compare(wa, wb);
            return Boolean.compare(b == lastGood, a == lastGood);
        });

        for (int attempt = 0;
                attempt < OVERPASS_ENDPOINTS.length && json == null;
                attempt++) {
            int idx = order[attempt];
            OverpassRateLimiter limiter = endpointLimiters[idx];
            HttpURLConnection conn = null;
            boolean inFlight = false;
            try {
                limiter.acquire();
                limiter.acquireInFlight();
                inFlight = true;
                conn = (HttpURLConnection)
                    new URL(OVERPASS_ENDPOINTS[idx])
                        .openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(BATCH_HTTP_READ_MS);
                conn.setRequestProperty("Content-Type",
                    "application/x-www-form-urlencoded");
                conn.setRequestProperty("User-Agent",
                    "TerraPlusPlus/2.0 Minecraft");
                conn.setRequestProperty(
                    "Accept-Encoding", "gzip");
                byte[] body = ("data=" + URLEncoder.encode(
                    queryStr, StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
                conn.getOutputStream().write(body);
                conn.getOutputStream().flush();
                int code = conn.getResponseCode();
                if (code == 200) {
                    json = readResponse(conn);
                    endpointIdx.set(idx);
                } else if (code == 429 || code == 504) {
                    limiter.penalize(
                        code == 429 ? 30_000L : 10_000L);
                } else {
                    limiter.penalize(8_000L);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return done;
            } catch (Exception e) {
                limiter.penalize(10_000L);
                LOGGER.debug("Batch fetch failed: {}",
                    e.getMessage());
            } finally {
                net.buildtheearth.terraplusplus.util.HttpKeepAlive.release(conn);
                if (inFlight) limiter.releaseInFlight();
            }
        }
        if (json == null) {
            consecutiveFailures++;
            return done;
        }
        consecutiveFailures = 0;

        // ── Split the batch into per-tile results ──
        try {
            JsonObject root = JsonParser.parseString(json)
                .getAsJsonObject();
            JsonArray elements =
                root.getAsJsonArray("elements");

            int tilesLat = tLatMax - tLatMin + 1;
            int tilesLon = tLonMax - tLonMin + 1;
            int nTiles = tilesLat * tilesLon;
            @SuppressWarnings("unchecked")
            List<OsmStructure>[] perTile =
                new List[nTiles];
            @SuppressWarnings("unchecked")
            List<JsonElement>[] perTileJson =
                new List[nTiles];

            List<ContextPoi> batchPois = new ArrayList<>();
            List<BridgeOutline> batchOutlines = new ArrayList<>();
            List<ZoneOutline> batchZones = new ArrayList<>();
            List<OsmNode> batchEntrances = new ArrayList<>();
            // First visits must join connected tunnels exactly like later visits do.
            List<OsmStructure> batchStructures = new ArrayList<>();
            Map<String, Integer> batchNodeFloors = new HashMap<>();
            boolean locallyChanged=false;
            if (elements != null) {
                for (JsonElement el : elements) {
                    JsonObject obj = localPatch.apply(el.getAsJsonObject());
                    if(obj!=el)locallyChanged=true;
                    if (obj == null) continue;
                    collectChainNodeFloor(obj, batchNodeFloors);
                    OsmNode entNode = entranceNodeOf(obj);
                    if (entNode != null) {
                        batchEntrances.add(entNode);
                        int ea = (int) Math.floor(entNode.lat / TILE_DEG);
                        int eo = (int) Math.floor(entNode.lon / TILE_DEG);
                        for (int ta = Math.max(ea - 1, tLatMin); ta <= Math.min(ea + 1, tLatMax); ta++) {
                            for (int to = Math.max(eo - 1, tLonMin); to <= Math.min(eo + 1, tLonMax); to++) {
                                int slot = (ta - tLatMin) * tilesLon + (to - tLonMin);
                                if (perTileJson[slot] == null) {
                                    perTile[slot] = new ArrayList<>();
                                    perTileJson[slot] = new ArrayList<>();
                                }
                                perTileJson[slot].add(el);
                            }
                        }
                    }
                    ContextPoi poi = contextPoiOf(obj);
                    if (poi != null) {
                        batchPois.add(poi);
                        // The POI element MUST survive into the
                        // per-tile disk subset, or enrichment
                        // silently disappears on disk replay next
                        // session (parseResponse re-derives it
                        // from the raw JSON).
                        int pa = (int) Math.floor(
                            poi.lat / TILE_DEG);
                        int po = (int) Math.floor(
                            poi.lon / TILE_DEG);
                        for (int ta = Math.max(pa - 1, tLatMin);
                                ta <= Math.min(pa + 1, tLatMax);
                                ta++)
                            for (int to = Math.max(po - 1,
                                        tLonMin);
                                    to <= Math.min(po + 1,
                                        tLonMax); to++) {
                                int slot = (ta - tLatMin)
                                    * tilesLon + (to - tLonMin);
                                if (perTileJson[slot] == null) {
                                    perTile[slot] =
                                        new ArrayList<>();
                                    perTileJson[slot] =
                                        new ArrayList<>();
                                }
                                perTileJson[slot].add(el);
                            }
                    }
                    ZoneOutline zo = zoneOutlineOf(obj);
                    if (zo != null) {
                        batchZones.add(zo);
                        int aLoZ = (int) Math.floor(zo.minLat / TILE_DEG);
                        int aHiZ = (int) Math.floor(zo.maxLat / TILE_DEG);
                        int oLoZ = (int) Math.floor(zo.minLon / TILE_DEG);
                        int oHiZ = (int) Math.floor(zo.maxLon / TILE_DEG);
                        for (int ta = Math.max(aLoZ, tLatMin); ta <= Math.min(aHiZ, tLatMax); ta++) {
                            for (int to = Math.max(oLoZ, tLonMin); to <= Math.min(oHiZ, tLonMax); to++) {
                                int slot = (ta - tLatMin) * tilesLon + (to - tLonMin);
                                if (perTileJson[slot] == null) {
                                    perTile[slot] = new ArrayList<>();
                                    perTileJson[slot] = new ArrayList<>();
                                }
                                perTileJson[slot].add(el);
                            }
                        }
                    }
                    BridgeOutline bo = bridgeOutlineOf(obj);
                    if (bo != null) {
                        batchOutlines.add(bo);
                        // Same disk-replay rule as POIs: write the
                        // outline element into every tile its bbox
                        // touches.
                        int aLo2 = (int) Math.floor(
                            bo.minLat / TILE_DEG);
                        int aHi2 = (int) Math.floor(
                            bo.maxLat / TILE_DEG);
                        int oLo2 = (int) Math.floor(
                            bo.minLon / TILE_DEG);
                        int oHi2 = (int) Math.floor(
                            bo.maxLon / TILE_DEG);
                        for (int ta = Math.max(aLo2, tLatMin);
                                ta <= Math.min(aHi2, tLatMax);
                                ta++)
                            for (int to = Math.max(oLo2, tLonMin);
                                    to <= Math.min(oHi2, tLonMax);
                                    to++) {
                                int slot = (ta - tLatMin)
                                    * tilesLon + (to - tLonMin);
                                if (perTileJson[slot] == null) {
                                    perTile[slot] =
                                        new ArrayList<>();
                                    perTileJson[slot] =
                                        new ArrayList<>();
                                }
                                perTileJson[slot].add(el);
                            }
                    }
                    OsmStructure parsed = parseElement(obj);
                    if (parsed == null) continue;
                    List<OsmStructure> parts =
                        splitRelationOuterParts(obj, parsed);
                    List<OsmStructure> all = parts.isEmpty()
                        ? List.of(parsed) : parts;
                    batchStructures.addAll(all);
                    // assign to every tile the bbox overlaps
                    // (margin matches point-query tolerance)
                    int aLo = (int) Math.floor(
                        (parsed.minLat - OVERLAP_MARGIN)
                            / TILE_DEG);
                    int aHi = (int) Math.floor(
                        (parsed.maxLat + OVERLAP_MARGIN)
                            / TILE_DEG);
                    int oLo = (int) Math.floor(
                        (parsed.minLon - OVERLAP_MARGIN)
                            / TILE_DEG);
                    int oHi = (int) Math.floor(
                        (parsed.maxLon + OVERLAP_MARGIN)
                            / TILE_DEG);
                    for (int ta = Math.max(aLo, tLatMin);
                            ta <= Math.min(aHi, tLatMax); ta++)
                        for (int to = Math.max(oLo, tLonMin);
                                to <= Math.min(oHi, tLonMax);
                                to++) {
                            int slot = (ta - tLatMin) * tilesLon
                                + (to - tLonMin);
                            if (perTile[slot] == null) {
                                perTile[slot] =
                                    new ArrayList<>();
                                perTileJson[slot] =
                                    new ArrayList<>();
                            }
                            perTile[slot].addAll(all);
                            perTileJson[slot].add(el);
                        }
                }
            }

            applyChainFloors(batchStructures, batchNodeFloors);

            for (int ta = tLatMin; ta <= tLatMax; ta++) {
                for (int to = tLonMin; to <= tLonMax; to++) {
                    int slot = (ta - tLatMin) * tilesLon
                        + (to - tLonMin);
                    long key = ((long) ta << 32)
                        | (to & 0xFFFFFFFFL);
                    StructureTile tile;
                    if (perTile[slot] == null
                            || perTile[slot].isEmpty()) {
                        tile = StructureTile.EMPTY;
                    } else {
                        attachEntrancesToBuildings(
                            perTile[slot], batchEntrances);
                        enrichFromZones(
                            perTile[slot], batchZones);
                        enrichFromContext(
                            perTile[slot], batchPois);
                        enrichPartsFromParents(
                            perTile[slot]);
                        enrichBridgesFromOutlines(
                            perTile[slot], batchOutlines);
                        tile = new StructureTile(
                            perTile[slot].toArray(
                                new OsmStructure[0]), true);
                    }
                    memCache.put(key, tile);
                    // APPETIZER swap hook: a cold batch tile just
                    // became resident. O(1) no-op when nothing is
                    // provisional (warm start / no appetizers).
                    net.buildtheearth.terraplusplus.generator
                        .historical.ProvisionalServing
                        .notifyTileArrived(
                            ta * TILE_DEG + TILE_DEG / 2,
                            to * TILE_DEG + TILE_DEG / 2);
                    // Disk: store a per-tile Overpass-shaped
                    // JSON subset so loadDisk() replays it
                    // identically on the next cold-ish start.
                    // Membership is computed after local exclusion/classification. Never
                    // publish that subset into the shared raw-source cache.
                    if (diskOk && !locallyChanged) {
                        JsonObject sub = new JsonObject();
                        JsonArray arr = new JsonArray();
                        if (perTileJson[slot] != null)
                            for (JsonElement e :
                                    perTileJson[slot])
                                arr.add(e);
                        sub.add("elements", arr);
                        saveDisk(key, sub.toString());
                    }
                    CompletableFuture<StructureTile> f =
                        pending.remove(key);
                    if (f != null && !f.isDone())
                        f.complete(tile);
                    done.add(key);
                }
            }
            evictIfNeeded();
            LOGGER.info("BATCH fetch [{}..{},{}..{}]: "
                + "{} tiles in one request",
                tLatMin, tLatMax, tLonMin, tLonMax,
                done.size());
        } catch (Exception e) {
            LOGGER.warn("Batch parse failed: {}",
                e.getMessage());
        }
        return done;
    }

    /**
     * Group missing tile keys into bounded rectangles and fetch
     * each rectangle with one request. Returns keys resolved.
     */
    private Set<Long> fetchMissingAsBatches(
            Set<Long> missingKeys) {
        Set<Long> resolved = new HashSet<>();
        if (missingKeys.isEmpty()) return resolved;

        // Bounding rectangle of all missing tiles.
        int aMin = Integer.MAX_VALUE, aMax = Integer.MIN_VALUE;
        int oMin = Integer.MAX_VALUE, oMax = Integer.MIN_VALUE;
        for (long key : missingKeys) {
            int ta = (int) (key >> 32);
            int to = (int) key;
            aMin = Math.min(aMin, ta); aMax = Math.max(aMax, ta);
            oMin = Math.min(oMin, to); oMax = Math.max(oMax, to);
        }
        // Split the rectangle into <= BATCH_MAX_TILES blocks
        // (blocks of up to 5x6 tiles).
        final int BLK = 5;
        for (int a0 = aMin; a0 <= aMax; a0 += BLK) {
            for (int o0 = oMin; o0 <= oMax; o0 += BLK + 1) {
                int a1 = Math.min(a0 + BLK - 1, aMax);
                int o1 = Math.min(o0 + BLK, oMax);
                // does this block contain any missing tile?
                boolean any = false;
                for (long key : missingKeys) {
                    int ta = (int) (key >> 32);
                    int to = (int) key;
                    if (ta >= a0 && ta <= a1
                            && to >= o0 && to <= o1) {
                        any = true; break;
                    }
                }
                if (!any) continue;
                resolved.addAll(
                    fetchBatch(a0, a1, o0, o1));
            }
        }
        return resolved;
    }

    private StructureTile fetchTile(long key,
            double minLat, double minLon) {

        if (System.currentTimeMillis()
                < pauseUntilMs) {
            pending.remove(key);
            return StructureTile.FAILED;
        }

        // ── OFFICIAL OSM API FIRST (fast-download fix) ────────
        // Measured while diagnosing run 13: all 5 Overpass
        // mirrors were down/erroring (dead, 502, 504, 500@47s)
        // while api.openstreetmap.org served the same bbox in
        // 1.5s with full tags. The API has no query engine to
        // overload — it is a plain bbox dump — so it is both
        // faster and far more reliable. Overpass remains the
        // fallback below. Response is converted to Overpass
        // `out geom` shape so parseResponse/saveDisk/enrichment
        // stay byte-compatible.
        String apiJson = fetchViaOsmApi(minLat, minLon,
            minLat + TILE_DEG, minLon + TILE_DEG);
        if (apiJson != null) {
            StructureTile st = parseResponse(apiJson);
            if (st.valid) {
                consecutiveFailures = 0;
                memCache.put(key, st);
                pending.remove(key);
                evictIfNeeded();
                net.buildtheearth.terraplusplus.generator
                    .historical.ProvisionalServing
                    .notifyTileArrived(
                        minLat + TILE_DEG / 2,
                        minLon + TILE_DEG / 2);
                if (diskOk) saveDisk(key, apiJson);
                LOGGER.info(
                    "[TerraStruct] OSM FETCHED "
                    + "[{},{}] features={} "
                    + "(api.osm.org)",
                    String.format("%.4f", minLat),
                    String.format("%.4f", minLon),
                    st.structures.length);
                return st;
            }
        }

        if (consecutiveFailures
                >= MAX_CONSECUTIVE_FAILURES) {
            LOGGER.warn(
                "Pausing OSM struct for {}s "
                + "after {} failures",
                PAUSE_ON_FAILURES_MS / 1000,
                consecutiveFailures);
            pauseUntilMs =
                System.currentTimeMillis()
                + PAUSE_ON_FAILURES_MS;
            consecutiveFailures = 0;
            pending.remove(key);
            return StructureTile.FAILED;
        }

        String bbox = String.format(
            "%.6f,%.6f,%.6f,%.6f",
            minLat, minLon,
            minLat + TILE_DEG,
            minLon + TILE_DEG);

        String queryStr = buildQuery(bbox, 25);

        totalQueries.incrementAndGet();

        // Latency-aware endpoint order: try the endpoint whose rate
        // limiter is ready soonest, tie-broken towards the last
        // successful endpoint. Prevents a cold start from queueing
        // behind an endpoint sitting in a 30s failure cooldown while
        // another endpoint is idle.
        int lastGood = endpointIdx.get()
            % OVERPASS_ENDPOINTS.length;
        Integer[] order =
            new Integer[OVERPASS_ENDPOINTS.length];
        for (int i = 0; i < order.length; i++)
            order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> {
            long wa = endpointLimiters[a]
                .msUntilNextToken();
            long wb = endpointLimiters[b]
                .msUntilNextToken();
            if (wa != wb) return Long.compare(wa, wb);
            // prefer the endpoint that served us last
            return Boolean.compare(
                b == lastGood, a == lastGood);
        });

        for (int attempt = 0;
                attempt < OVERPASS_ENDPOINTS.length;
                attempt++) {
            int idx = order[attempt];
            String ep = OVERPASS_ENDPOINTS[idx];
            OverpassRateLimiter limiter =
                endpointLimiters[idx];

            HttpURLConnection conn = null;
        boolean endpointInFlight = false;
            try {
                // Acquire token for THIS endpoint.
                // Threads using a different endpoint
                // are completely unaffected.
                limiter.acquire();
                limiter.acquireInFlight();
                endpointInFlight = true;

                conn = (HttpURLConnection)
                    new URL(ep).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                // Dead endpoints must fail fast on a cold start;
                // slow-but-alive responses still get the full window.
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);
                conn.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-"
                    + "urlencoded");
                conn.setRequestProperty(
                    "User-Agent",
                    "TerraPlusPlus/2.0 Minecraft");
                conn.setRequestProperty(
                    "Accept-Encoding", "gzip");

                byte[] body = ("data="
                    + URLEncoder.encode(queryStr,
                        StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8);
                conn.getOutputStream().write(body);
                conn.getOutputStream().flush();

                int code = conn.getResponseCode();
                if (code == 200) {
                    String json =
                        readResponse(conn);
                    StructureTile st =
                        parseResponse(json);
                    // 200 + unparseable body = Overpass busy
                    // page. Retryable, never cached/saved.
                    if (!st.valid) {
                        limiter.penalize(15_000L);
                        continue;
                    }
                    endpointIdx.set(idx);
                    consecutiveFailures = 0;
                    memCache.put(key, st);
                    pending.remove(key);
                    evictIfNeeded();
                    net.buildtheearth.terraplusplus.generator
                        .historical.ProvisionalServing
                        .notifyTileArrived(
                            minLat + TILE_DEG / 2,
                            minLon + TILE_DEG / 2);
                    if (diskOk)
                        saveDisk(key, json);
                    LOGGER.info(
                        "[TerraStruct] OSM FETCHED "
                        + "[{},{}] features={} "
                        + "(overpass)",
                        String.format(
                            "%.4f", minLat),
                        String.format(
                            "%.4f", minLon),
                        st.structures.length);
                    return st;
                } else if (code == 429
                        || code == 504) {
                    // Server-side rate limit —
                    // back off this endpoint
                    limiter.penalize(code == 429 ? 30_000L : 10_000L);
                    continue;
                } else {
                    // Unexpected status — cool this endpoint briefly
                    // so latency-aware ordering prefers healthy ones.
                    limiter.penalize(8_000L);
                    LOGGER.debug(
                        "Endpoint {} returned {}",
                        idx, code);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pending.remove(key);
                return StructureTile.FAILED;
            } catch (Exception e) {
                // Connect/read failure — typically a dead or
                // overloaded endpoint. Penalize so the next tiles
                // do not each burn a connect timeout on it again.
                limiter.penalize(10_000L);
                LOGGER.debug(
                    "Struct fetch failed: {}",
                    e.getMessage());
            } finally {
                net.buildtheearth.terraplusplus.util.HttpKeepAlive.release(conn);
                if (endpointInFlight) limiter.releaseInFlight();
            }
        }

        consecutiveFailures++;
        // health signal: API AND all Overpass endpoints failed
        // for this tile — OSM is definitively struggling.
        osmLastFailAt = System.currentTimeMillis();
        LOGGER.warn(
            "[TerraStruct] OSM FAILED [{},{}] "
            + "all endpoints failed",
            String.format("%.4f", minLat),
            String.format("%.4f", minLon));
        pending.remove(key);
        return StructureTile.FAILED;
    }

    // ── OFFICIAL OSM API (api.openstreetmap.org) ─────────────
    // Primary structure source since the fast-download fix. The
    // /api/0.6/map call returns EVERY element in the bbox (raw
    // nodes + ways with node refs, full tags) in one cheap
    // request — no query engine, so none of Overpass's
    // overload/outage behaviour. Constraints respected here:
    // bbox area well under the 0.25 deg² cap (tiles are 0.01°),
    // 50k-node cap can 400 on very dense multi-tile boxes which
    // is why only single tiles use it; polite spacing enforced.

    // ── OSM HEALTH SIGNAL (Overture demotion) ─────────────────
    // User directive: "If osm is fast there is no need for
    // overture." Rather than deleting the appetizer (it is the
    // only cover when EVERYTHING is down), Overture's per-
    // teleport prefetch is now gated on this signal: while OSM
    // is fast and healthy, no Overture bandwidth is spent at
    // all; the appetizer machinery stays dormant and self-
    // activates only on evidence of OSM struggling.
    private static volatile long osmLastGoodDurationMs = 0;
    private static volatile long osmLastFailAt = 0;

    /** True when recent evidence says live OSM is slow or
     *  failing — the only case Overture still earns its keep. */
    public static boolean osmStruggling() {
        long now = System.currentTimeMillis();
        if (now < osmApiDownUntil) return true;          // API in cooldown
        if (now - osmLastFailAt < 60_000) return true;   // fail in last minute
        return osmLastGoodDurationMs > 3_000;            // last success was slow
    }

    private static final String OSM_API_URL =
        "https://api.openstreetmap.org/api/0.6/map.json?bbox=";
    private static final long OSM_API_SPACING_MS = 300;
    private static final Object OSM_API_GATE = new Object();
    private static long osmApiLastCall = 0;
    /** After repeated API failures, skip it for a while so tiles
     *  fall straight through to Overpass without burning a
     *  connect timeout each. */
    private static volatile long osmApiDownUntil = 0;
    private static final AtomicInteger osmApiFails =
        new AtomicInteger();

    /** Fetches a bbox from the official OSM API and converts it
     *  to Overpass `out geom` JSON (ways get inline geometry,
     *  tagged nodes kept for context-POI enrichment, relations
     *  get member geometry assembled from their ways). Returns
     *  null on any failure — caller falls back to Overpass. */
    private String fetchViaOsmApi(double minLat, double minLon,
            double maxLat, double maxLon) {
        if (System.currentTimeMillis() < osmApiDownUntil)
            return null;
        // polite spacing across all threads
        synchronized (OSM_API_GATE) {
            long wait = osmApiLastCall + OSM_API_SPACING_MS
                - System.currentTimeMillis();
            if (wait > 0) {
                try { Thread.sleep(wait); }
                catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            osmApiLastCall = System.currentTimeMillis();
        }
        HttpURLConnection conn = null;
        long fetchStart = System.currentTimeMillis();
        try {
            // API order: left,bottom,right,top (lon,lat)
            String url = OSM_API_URL + String.format(
                "%.6f,%.6f,%.6f,%.6f",
                minLon, minLat, maxLon, maxLat);
            conn = (HttpURLConnection)
                new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent",
                "TerraPlusPlus/2.0 Minecraft");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            int code = conn.getResponseCode();
            if (code != 200) {
                // 400 = node cap / bad bbox, 509 = bandwidth
                // limit; either way count it as a failure.
                if (osmApiFails.incrementAndGet() >= 3)
                    osmApiDownUntil =
                        System.currentTimeMillis() + 120_000L;
                osmLastFailAt = System.currentTimeMillis();
                LOGGER.debug("OSM API returned {}", code);
                return null;
            }
            String raw = readResponse(conn);
            osmApiFails.set(0);
            // health signal: how fast was this real fetch?
            osmLastGoodDurationMs =
                System.currentTimeMillis() - fetchStart;
            return convertApiToOutGeom(raw);
        } catch (Exception e) {
            if (osmApiFails.incrementAndGet() >= 3)
                osmApiDownUntil =
                    System.currentTimeMillis() + 120_000L;
            osmLastFailAt = System.currentTimeMillis();
            LOGGER.debug("OSM API fetch failed: {}",
                e.getMessage());
            return null;
        } finally {
            net.buildtheearth.terraplusplus.util.HttpKeepAlive.release(conn);
        }
    }

    /** API 0.6 map.json -> Overpass `out geom` shape:
     *  - every node's coords indexed; tagged nodes emitted
     *    (context POIs need them);
     *  - ways get a `geometry` array resolved from their node
     *    refs (all refs are guaranteed present in a map call);
     *  - relations get member `geometry` assembled so
     *    multipolygon buildings/bridges keep working. */
    private static String convertApiToOutGeom(String apiJson) {
        JsonObject root = JsonParser.parseString(apiJson)
            .getAsJsonObject();
        JsonArray in = root.getAsJsonArray("elements");
        if (in == null) return null;

        // pass 1: node coordinates + way index
        java.util.HashMap<Long, double[]> nodePos =
            new java.util.HashMap<>();
        java.util.HashMap<Long, JsonObject> waysById =
            new java.util.HashMap<>();
        for (JsonElement el : in) {
            JsonObject o = el.getAsJsonObject();
            String t = o.has("type")
                ? o.get("type").getAsString() : "";
            if ("node".equals(t)) {
                nodePos.put(o.get("id").getAsLong(),
                    new double[]{
                        o.get("lat").getAsDouble(),
                        o.get("lon").getAsDouble()});
            } else if ("way".equals(t)) {
                waysById.put(o.get("id").getAsLong(), o);
            }
        }

        JsonArray out = new JsonArray();
        for (JsonElement el : in) {
            JsonObject o = el.getAsJsonObject();
            String t = o.has("type")
                ? o.get("type").getAsString() : "";
            if ("node".equals(t)) {
                if (o.has("tags")) out.add(o); // context POIs
            } else if ("way".equals(t)) {
                JsonObject w = o.deepCopy();
                JsonArray geom = new JsonArray();
                if (o.has("nodes"))
                    for (JsonElement r
                            : o.getAsJsonArray("nodes")) {
                        double[] p =
                            nodePos.get(r.getAsLong());
                        if (p == null) continue;
                        JsonObject pt = new JsonObject();
                        pt.addProperty("lat", p[0]);
                        pt.addProperty("lon", p[1]);
                        geom.add(pt);
                    }
                w.add("geometry", geom);
                out.add(w);
            } else if ("relation".equals(t)) {
                JsonObject r = o.deepCopy();
                if (o.has("members")) {
                    JsonArray members = new JsonArray();
                    for (JsonElement mEl
                            : o.getAsJsonArray("members")) {
                        JsonObject m = mEl.getAsJsonObject()
                            .deepCopy();
                        if ("way".equals(m.has("type")
                                ? m.get("type").getAsString()
                                : "")
                                && m.has("ref")) {
                            JsonObject w = waysById.get(
                                m.get("ref").getAsLong());
                            if (w != null && w.has("nodes")) {
                                JsonArray geom =
                                    new JsonArray();
                                for (JsonElement nr : w
                                        .getAsJsonArray(
                                            "nodes")) {
                                    double[] p = nodePos.get(
                                        nr.getAsLong());
                                    if (p == null) continue;
                                    JsonObject pt =
                                        new JsonObject();
                                    pt.addProperty(
                                        "lat", p[0]);
                                    pt.addProperty(
                                        "lon", p[1]);
                                    geom.add(pt);
                                }
                                m.add("geometry", geom);
                            }
                        }
                        members.add(m);
                    }
                    r.add("members", members);
                }
                out.add(r);
            }
        }
        JsonObject converted = new JsonObject();
        converted.add("elements", out);
        return converted.toString();
    }

    // ── PARSING ───────────────────────────────────────────────

    /** A tower this close to a line's polyline is taken to carry that line. */
    private static final double TOWER_LINK_RADIUS_M = 30.0;

    public StructureTile parseOsmJson(String json) {
        return parseResponse(json);
    }

    private OsmNode entranceNodeOf(JsonObject obj) {
        if (!"node".equals(obj.has("type") ? obj.get("type").getAsString() : "")) return null;
        if (!obj.has("lat") || !obj.has("lon")) return null;
        JsonObject tags = obj.has("tags") ? obj.getAsJsonObject("tags") : null;
        if (tags == null) return null;
        String ent = getTag(tags, "entrance");
        String door = getTag(tags, "door");
        if ((ent == null || "no".equalsIgnoreCase(ent))
                && (door == null || "no".equalsIgnoreCase(door))) {
            return null;
        }
        long id = obj.has("id") ? obj.get("id").getAsLong() : 0L;
        return new OsmNode(obj.get("lat").getAsDouble(), obj.get("lon").getAsDouble(), id);
    }

    private static void attachEntrancesToBuildings(
            List<OsmStructure> structures, List<OsmNode> entrances) {
        if (entrances.isEmpty()) return;
        for (OsmStructure s : structures) {
            if ((s.type != StructureType.BUILDING && s.type != StructureType.BUILDING_PART)
                    || s.nodes == null || s.nodes.length < 3) {
                continue;
            }
            List<OsmNode> matched = null;
            for (OsmNode e : entrances) {
                if (e.lat < s.minLat - 0.00004 || e.lat > s.maxLat + 0.00004
                        || e.lon < s.minLon - 0.00005 || e.lon > s.maxLon + 0.00005) {
                    continue;
                }
                if (s.distanceToLine(e.lat, e.lon) <= 2.5 || s.containsPoint(e.lat, e.lon)) {
                    if (matched == null) matched = new ArrayList<>(2);
                    matched.add(e);
                }
            }
            if (matched != null && !matched.isEmpty()) {
                s.entranceNodes = matched.toArray(new OsmNode[0]);
            }
        }
    }

    /**
     * 0D -> 1D. Collects the tile's power=tower|pole nodes and attaches the ones that stand on a
     * given power=line way to that way, with their position along it. The generator then hangs the
     * conductor on those peaks; without this the wire was interpolated from the terrain at the two
     * ends of the way and missed every tower in between by up to 20 blocks (measured on a real
     * save: 35 of 740 towers carried their own conductor).
     */
    private void attachTowersToPowerLines(
            List<OsmStructure> structures, JsonArray elements) {
        if (structures.isEmpty() || elements == null) return;
        java.util.Map<Long,Integer> towerNodeVoltages = new java.util.HashMap<>();
        List<double[]> towers = new ArrayList<>();   // lat, lon, height m, voltage, pole
        for (JsonElement el : elements) {
            JsonObject o;
            try { o = el.getAsJsonObject(); } catch (Exception e) { continue; }
            if (o == null || !"node".equals(getTag(o, "type"))) continue;
            JsonObject tags = o.has("tags") && o.get("tags").isJsonObject()
                ? o.getAsJsonObject("tags") : null;
            if (tags == null) continue;
            String power = getTag(tags, "power");
            if (!"tower".equals(power) && !"pole".equals(power)) continue;
            if (!o.has("lat") || !o.has("lon")) continue;
            double h = numberOr(getTag(tags, "height:physical"), -1);
            if (h <= 0) h = numberOr(getTag(tags, "height"), 0);
            double v = numberOr(getTag(tags, "voltage"), 0);
            boolean isPole = "pole".equals(power);
            towers.add(new double[]{
                o.get("lat").getAsDouble(), o.get("lon").getAsDouble(), h, v,
                isPole ? 1 : 0});
        }
        if (towers.isEmpty()) return;

        for (OsmStructure s : structures) {
            if (s.type != StructureType.PYLON) continue;
            if (s.subType == null || !s.subType.contains("line")) continue;
            if (s.nodes == null || s.nodes.length < 2) continue;
            if (s.maxLat < s.minLat) continue;

            int lineVoltage = maxVoltageTag(s);
            List<double[]> hits = new ArrayList<>();   // along, lat, lon, height, voltage, pole
            for (double[] t : towers) {
                double lat = t[0], lon = t[1];
                // cheap reject: 60 m box before touching the geometry
                if (lat < s.minLat - 0.0006 || lat > s.maxLat + 0.0006
                        || lon < s.minLon - 0.0009 || lon > s.maxLon + 0.0009) continue;
                double bestD = Double.MAX_VALUE, bestAlong = 0, acc = 0;
                double cosLat = Math.cos(Math.toRadians(lat));
                for (int i = 0; i < s.nodes.length - 1; i++) {
                    double ax = s.nodes[i].lon * cosLat, ay = s.nodes[i].lat;
                    double bx = s.nodes[i+1].lon * cosLat, by = s.nodes[i+1].lat;
                    double px = lon * cosLat, py = lat;
                    double dx = bx - ax, dy = by - ay;
                    double l2 = dx*dx + dy*dy;
                    double tt = l2 < 1e-20 ? 0
                        : Math.max(0, Math.min(1, ((px-ax)*dx + (py-ay)*dy) / l2));
                    double ddx = ax + tt*dx - px, ddy = ay + tt*dy - py;
                    double d = Math.sqrt(ddx*ddx + ddy*ddy) * 111320.0;
                    double segLen = Math.sqrt(dx*dx + dy*dy) * 111320.0;
                    if (d < bestD) { bestD = d; bestAlong = acc + tt*segLen; }
                    acc += segLen;
                }
                if (bestD <= TOWER_LINK_RADIUS_M)
                    hits.add(new double[]{bestAlong, lat, lon, t[2],
                        t[3] > 0 ? t[3] : lineVoltage, t[4]});
            }
            // One tower is enough to hang a wire on it, but ONLY on a short connector. Requiring
            // two meant a line with a single mapped tower was never attached, so its conductor used
            // the voltage class even when the tower carried height=* (measured: the 120 m TenneT
            // tower in var_height hung its wire 97 blocks below the peak). Allowing it on long ways
            // as well pulled the conductor off the NEXT tower of the same line, which cost corr2 a
            // tower (LITERAL 8/8 -> 7/8), so a single-tower attachment is limited to ways that fit
            // in one span.
            if (hits.isEmpty()) continue;
            // A lone tower with a height=* tag is attached even on a long way: its height is the
            // only thing that says how tall it is, and without the attachment the wire uses the
            // voltage class (measured: the 120 m TenneT tower, wire 97 blocks low). Untagged lone
            // towers keep the old rule.
            // Only a tower that carries its own height=* is attached on its own. Attaching an
            // untagged lone tower also STAMPS it with the highest voltage of the lines through it,
            // so it was then built to that class while its own line's conductor used the line
            // class: on corr2 that made one tower 7 blocks taller than its wire (LITERAL 8/8 ->
            // 7/8). Untagged lone towers keep the old rule and stay unattached.
            boolean loneTagged = hits.size() == 1 && hits.get(0)[3] > 0;
            if (hits.size() < 2 && !loneTagged) continue;
            hits.sort((a, b) -> Double.compare(a[0], b[0]));
            OsmNode[] nodes = new OsmNode[hits.size()];
            double[] along = new double[hits.size()];
            int[] hm = new int[hits.size()];
            int[] volt = new int[hits.size()];
            for (int i = 0; i < hits.size(); i++) {
                double[] h = hits.get(i);
                nodes[i] = new OsmNode(h[1], h[2], 0L);
                along[i] = h[0];
                // a pole is an 8 m mast in the generator, so materialise that height here: the wire
                // must hang on what the tower actually is, not on the class of the line
                hm[i] = h[5] > 0 ? 8 : (int) Math.round(h[3]);
                volt[i] = (int) Math.round(h[4]);
            }
            s.towerNodes = nodes;
            s.towerAlongM = along;
            s.towerHeightM = hm;
            s.towerVoltage = volt;
            for (int i = 0; i < nodes.length; i++) {
                long key = Math.round(nodes[i].lat * 1e6) * 100_000_000L
                    + Math.round(nodes[i].lon * 1e6);
                towerNodeVoltages.merge(key, volt[i], Math::max);
            }
        }
        if (towerNodeVoltages.isEmpty()) return;
        // stamp every tower structure with the voltage of the lines that use it, so placePylon no
        // longer has to guess from the chunk's contents
        for (OsmStructure s : structures) {
            if (s.type != StructureType.PYLON) continue;
            if (s.subType != null && s.subType.contains("line")) continue;
            if (s.nodes == null || s.nodes.length == 0) continue;
            long key = Math.round(s.nodes[0].lat * 1e6) * 100_000_000L
                + Math.round(s.nodes[0].lon * 1e6);
            Integer v = towerNodeVoltages.get(key);
            if (v != null && v > s.towerNodeVoltage) s.towerNodeVoltage = v;
        }
    }

    /** Highest value of a voltage=* tag ("220000;132000" gives 220000). */
    private static int maxVoltageTag(OsmStructure s) {
        if (s == null || s.rawTags == null) return 0;
        String raw = s.rawTags.get("voltage");
        if (raw == null) return 0;
        int best = 0;
        for (String part : raw.split("[;,\\s]+")) {
            try { best = Math.max(best, (int) Math.round(Double.parseDouble(part.trim()))); }
            catch (NumberFormatException ignored) { }
        }
        return best;
    }

    /** Length of a way's geometry in metres, read straight off the parsed JSON. */
    private static double wayLengthMetres(JsonObject obj) {
        if (!obj.has("geometry")) return -1.0;
        JsonArray geom = obj.getAsJsonArray("geometry");
        if (geom.size() < 2) return -1.0;
        double total = 0.0;
        double prevLat = Double.NaN, prevLon = Double.NaN;
        for (JsonElement el : geom) {
            JsonObject g = el.getAsJsonObject();
            if (!g.has("lat") || !g.has("lon")) continue;
            double lat = g.get("lat").getAsDouble();
            double lon = g.get("lon").getAsDouble();
            if (!Double.isNaN(prevLat)) {
                double dLat = Math.toRadians(lat - prevLat);
                double dLon = Math.toRadians(lon - prevLon);
                double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                    + Math.cos(Math.toRadians(prevLat)) * Math.cos(Math.toRadians(lat))
                    * Math.sin(dLon / 2) * Math.sin(dLon / 2);
                total += 2 * 6371000.0 * Math.asin(Math.min(1.0, Math.sqrt(a)));
            }
            prevLat = lat; prevLon = lon;
        }
        return total;
    }

    /** Marks stair/passage ways that lie inside a building outline. The generator uses the flag to
     * treat them as an interior stairwell (steps kept, building shell untouched) instead of a
     * street stair mouth that carves a hole to the sky.
     */
    private void markWaysInsideBuildings(List<OsmStructure> structures) {
        if (structures.size() < 2) return;
        List<OsmStructure> buildings = new ArrayList<>();
        for (OsmStructure s : structures) {
            if ((s.type == StructureType.BUILDING || s.type == StructureType.BUILDING_PART)
                    && s.isArea && s.nodes != null && s.nodes.length >= 3) {
                buildings.add(s);
            }
        }
        if (buildings.isEmpty()) return;
        for (OsmStructure w : structures) {
            if (w.type != StructureType.FOOTWAY && w.type != StructureType.ROAD
                    && w.type != StructureType.RAILWAY && w.type != StructureType.PLATFORM) continue;
            if (w.nodes == null || w.nodes.length < 2) continue;
            if (!w.tunnel && !isStepsWay(w)) continue;
            double lat = w.nodes[w.nodes.length / 2].lat;
            double lon = w.nodes[w.nodes.length / 2].lon;
            for (OsmStructure b : buildings) {
                if (lat < b.minLat || lat > b.maxLat || lon < b.minLon || lon > b.maxLon) continue;
                if (b.containsPoint(lat, lon)) { w.insideBuilding = true; break; }
            }
        }
    }

    /** True for a highway=steps|corridor or a moving-way stair. */
    private static boolean isStepsWay(OsmStructure w) {
        if (w.rawTags == null) return false;
        String h = w.rawTags.get("highway");
        return "steps".equals(h) || "corridor".equals(h)
            || w.rawTags.get("conveying") != null || w.rawTags.get("escalator") != null;
    }

    /** Parses a tag that may carry units ("40 m", "220000;110000") into a plain number. */
    private static double numberOr(String tag, double dflt) {
        if (tag == null) return dflt;
        try {
            String v = tag.trim();
            int semi = v.indexOf(';');
            if (semi > 0) v = v.substring(0, semi).trim();
            int sp = v.indexOf(' ');
            if (sp > 0) v = v.substring(0, sp);
            return Double.parseDouble(v);
        } catch (Exception e) {
            return dflt;
        }
    }

    private StructureTile parseResponse(String json) {
        // Overpass answers 200 with an HTML/XML page when it is busy or
        // rate limiting. That is NOT data: keep the tile retryable instead
        // of letting Gson throw a stack trace (and never cache it as empty).
        if (!HttpBody.looksLikeJson(json)) {
            if (BAD_BODY_WARNED.compareAndSet(false, true))
                LOGGER.warn("OSM structure: non-JSON response ({}) - retrying later",
                        HttpBody.describe(json, 120));
            return StructureTile.FAILED;
        }
        try {
            JsonObject root =
                JsonParser.parseReader(HttpBody.jsonReader(json))
                    .getAsJsonObject();
            // Overpass reports timeouts / rate limits as 200 + {"remark":...}
            // with no elements. Caching that as an empty tile would poison
            // the 30-day disk cache with "no buildings here".
            if (!root.has("elements") && root.has("remark")) {
                if (BAD_BODY_WARNED.compareAndSet(false, true))
                    LOGGER.warn("OSM structure: Overpass remark ({}) - retrying later",
                            HttpBody.preview(String.valueOf(root.get("remark")), 120));
                return StructureTile.FAILED;
            }
            JsonArray elements =
                root.getAsJsonArray("elements");
            if (elements == null
                    || elements.isEmpty())
                return StructureTile.EMPTY;
            List<OsmStructure> structures =
                new ArrayList<>();
            List<ContextPoi> pois = new ArrayList<>();
            List<ZoneOutline> zones = new ArrayList<>();
            List<BridgeOutline> outlines = new ArrayList<>();
            List<OsmNode> entrances = new ArrayList<>();
            Map<String, Integer> chainNodeFloors = new HashMap<>();
            for (JsonElement el : elements) {
                JsonObject obj = localPatch.apply(el.getAsJsonObject());
                if (obj == null) continue;
                collectChainNodeFloor(obj, chainNodeFloors);
                ContextPoi poi = contextPoiOf(obj);
                if (poi != null) pois.add(poi);
                ZoneOutline zo = zoneOutlineOf(obj);
                if (zo != null) zones.add(zo);
                OsmNode entNode = entranceNodeOf(obj);
                if (entNode != null) entrances.add(entNode);
                BridgeOutline bo = bridgeOutlineOf(obj);
                if (bo != null) outlines.add(bo);
                OsmStructure s = parseElement(obj);
                if (s == null) continue;
                List<OsmStructure> parts = splitRelationOuterParts(obj, s);
                if (parts.isEmpty()) structures.add(s);
                else structures.addAll(parts);
            }
            attachEntrancesToBuildings(structures, entrances);
            attachTowersToPowerLines(structures, elements);
            markWaysInsideBuildings(structures);
            enrichFromZones(structures, zones);
            int enriched = enrichFromContext(structures, pois);
            if (enriched > 0)
                LOGGER.info("CONTEXT ENRICH: {} buildings "
                    + "inherited identity from {} contained "
                    + "POIs",
                    enriched, pois.size());
            enrichPartsFromParents(structures);
            int bEnriched = enrichBridgesFromOutlines(
                structures, outlines);
            if (bEnriched > 0)
                LOGGER.info("BRIDGE OUTLINE ENRICH: {} bridge "
                    + "ways inherited name/structure from {} "
                    + "man_made=bridge outlines",
                    bEnriched, outlines.size());
            applyChainFloors(structures, chainNodeFloors);
            return new StructureTile(
                structures.toArray(
                    new OsmStructure[0]), true);
        } catch (Exception e) {
            LOGGER.warn(
                "Structure parse failed: {}",
                e.getMessage());
            return StructureTile.FAILED;
        }
    }

    /**
     * Chain floor switch. On by default. Turn off with {@code -Dterra.chainFloor=false}.
     * See {@link ChainFloorResolver} for the rules.
     */
    static final boolean CHAIN_FLOOR_ON =
            !"false".equalsIgnoreCase(System.getProperty("terra.chainFloor", "true"));

    /** Records a tagged node's floor (layer, else level) for the chain walk. */
    private static void collectChainNodeFloor(JsonObject obj, Map<String, Integer> out) {
        if (!obj.has("type") || !"node".equals(obj.get("type").getAsString())
                || !obj.has("tags") || !obj.has("id")) return;
        JsonObject tags = obj.getAsJsonObject("tags");
        Integer f = ChainFloorResolver.parseFloor(
                jsonString(tags, "layer"), jsonString(tags, "level"));
        if (f != null) out.put(Long.toString(obj.get("id").getAsLong()), f);
    }

    private static String jsonString(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    /**
     * Gives untagged buried footpaths a depth from the chain of connected ways.
     *
     * <p>Only ways that are already buried (tunnel or underground) and have no own
     * {@code layer}/{@code level} are changed, and only when the chain gives one clear
     * floor at or below ground-minus-one. Conflicts and unknowns are left unchanged.
     * Limitation: the chain only sees ways in the same tile response.
     *
     * @return number of ways whose depth was changed
     */
    static int applyChainFloors(List<OsmStructure> structures, Map<String, Integer> nodeFloor) {
        if (!CHAIN_FLOOR_ON) return 0;
        List<ChainFloorResolver.Way> ways = new ArrayList<>();
        Map<String, OsmStructure> byId = new HashMap<>();
        for (OsmStructure s : structures) {
            if (!"way".equals(s.osmElementType) || s.nodes == null || s.isArea
                    || s.rawTags == null) continue;
            String hw = s.rawTags.get("highway");
            if (hw == null) continue;
            List<String> ids = new ArrayList<>(s.nodes.length);
            Map<Long, Integer> own0 = new HashMap<>();
            for (OsmNode n : s.nodes) {
                if (n == null || n.nodeId == 0L) continue;
                String nid = Long.toString(n.nodeId);
                ids.add(nid);
                Integer tagged = nodeFloor.get(nid);
                if (tagged != null) own0.put(n.nodeId, tagged);
            }
            if (!own0.isEmpty()) s.nodeFloors = own0;
            String id = Long.toString(s.osmId);
            Integer own = ChainFloorResolver.parseFloor(
                    s.rawTags.get("layer"), s.rawTags.get("level"));
            ways.add(new ChainFloorResolver.Way(id, hw, own, ids));
            byId.put(id, s);
        }
        Map<String, ChainFloorResolver.Result> res = ChainFloorResolver.resolve(ways, nodeFloor);
        int changed = 0;
        int conflicts = 0;
        for (Map.Entry<String, ChainFloorResolver.Result> e : res.entrySet()) {
            ChainFloorResolver.Result r = e.getValue();
            if (ChainFloorResolver.CONFLICT.equals(r.status)) conflicts++;
            if (!ChainFloorResolver.DERIVED.equals(r.status)) continue;
            OsmStructure s = byId.get(e.getKey());
            if (s == null || r.floor == null || r.floor > -1) continue;
            if (!(s.tunnel || s.underground)) continue;   // only already-buried ways
            if (s.layer <= -1                             // already has a depth of its own
                    || OsmLayerRules.deepestUndergroundLevel(s.levelTag) > 0) continue;
            s.layer = r.floor;
            changed++;
        }
        if (changed > 0 || conflicts > 0) {
            LOGGER.info("CHAIN FLOOR: {} buried ways given a depth from connected ways, "
                + "{} conflicts left unchanged, {} ways in tile",
                changed, conflicts, ways.size());
        }
        return changed;
    }

    /**
     * A multipolygon relation may contain several disconnected outer rings.
     * The old parser flattened them into one artificial polygon, drawing walls
     * across unrelated building parts. Represent each assembled outer ring as
     * an independent placement structure instead.
     */
    private List<OsmStructure> splitRelationOuterParts(
            JsonObject obj, OsmStructure base) {
        if (!base.isArea || !obj.has("members")) return List.of();
        List<List<OsmNode>> rings = new ArrayList<>();
        for (JsonElement memberEl : obj.getAsJsonArray("members")) {
            JsonObject member = memberEl.getAsJsonObject();
            String role = member.has("role") ? member.get("role").getAsString() : "";
            if (!(role.isEmpty() || "outer".equals(role)) || !member.has("geometry")) continue;
            List<OsmNode> segment = new ArrayList<>();
            for (JsonElement pointEl : member.getAsJsonArray("geometry")) {
                JsonObject point = pointEl.getAsJsonObject();
                if (point.has("lat") && point.has("lon"))
                    segment.add(new OsmNode(point.get("lat").getAsDouble(),
                            point.get("lon").getAsDouble()));
            }
            if (segment.size() >= 2) appendRingSegment(rings, segment);
        }
        if (rings.size() <= 1) return List.of();
        List<OsmStructure> parts = new ArrayList<>(rings.size());
        for (List<OsmNode> ring : rings) {
            if (ring.size() < 3) continue;
            OsmNode[] outer = ring.toArray(new OsmNode[0]);
            OsmStructure partStructure = copyWithNodes(base, outer, base.osmId);
            // Keep only courtyard rings enclosed by this particular outer
            // part. A relation with separate wings must not apply one wing's
            // courtyard to every other wing.
            List<OsmNode[]> localInner = new ArrayList<>();
            for (OsmNode[] inner : base.innerRings)
                if (inner != null && inner.length >= 3
                        && pointInRing(inner[0].lat, inner[0].lon, outer))
                    localInner.add(inner);
            partStructure.innerRings = localInner.toArray(new OsmNode[0][]);
            parts.add(partStructure);
        }
        return parts;
    }

    private static void appendRingSegment(List<List<OsmNode>> rings,
            List<OsmNode> segment) {
        for (List<OsmNode> ring : rings) {
            if (sameNode(ring.get(ring.size() - 1), segment.get(0))) {
                ring.addAll(segment.subList(1, segment.size()));
                mergeConnectedChains(rings);
                return;
            }
            if (sameNode(ring.get(ring.size() - 1), segment.get(segment.size() - 1))) {
                java.util.Collections.reverse(segment);
                ring.addAll(segment.subList(1, segment.size()));
                mergeConnectedChains(rings);
                return;
            }
            if (sameNode(ring.get(0), segment.get(segment.size() - 1))) {
                ring.addAll(0, segment.subList(0, segment.size() - 1));
                mergeConnectedChains(rings);
                return;
            }
            if (sameNode(ring.get(0), segment.get(0))) {
                java.util.Collections.reverse(segment);
                ring.addAll(0, segment.subList(0, segment.size() - 1));
                mergeConnectedChains(rings);
                return;
            }
        }
        rings.add(new ArrayList<>(segment));
    }

    private static void mergeConnectedChains(List<List<OsmNode>> rings) {
        boolean merged = true;
        while (merged && rings.size() > 1) {
            merged = false;
            outer:
            for (int i = 0; i < rings.size(); i++) {
                List<OsmNode> a = rings.get(i);
                if (a.size() >= 4 && sameNode(a.get(0), a.get(a.size() - 1))) continue;
                for (int j = i + 1; j < rings.size(); j++) {
                    List<OsmNode> b = rings.get(j);
                    if (b.size() >= 4 && sameNode(b.get(0), b.get(b.size() - 1))) continue;
                    if (sameNode(a.get(a.size() - 1), b.get(0))) {
                        a.addAll(b.subList(1, b.size()));
                        rings.remove(j);
                        merged = true;
                        break outer;
                    }
                    if (sameNode(a.get(a.size() - 1), b.get(b.size() - 1))) {
                        java.util.Collections.reverse(b);
                        a.addAll(b.subList(1, b.size()));
                        rings.remove(j);
                        merged = true;
                        break outer;
                    }
                    if (sameNode(a.get(0), b.get(b.size() - 1))) {
                        a.addAll(0, b.subList(0, b.size() - 1));
                        rings.remove(j);
                        merged = true;
                        break outer;
                    }
                    if (sameNode(a.get(0), b.get(0))) {
                        java.util.Collections.reverse(b);
                        a.addAll(0, b.subList(0, b.size() - 1));
                        rings.remove(j);
                        merged = true;
                        break outer;
                    }
                }
            }
        }
    }

    private static List<List<OsmNode>> extractJoinedRelationRings(JsonObject relation, boolean innerRole) {
        List<List<OsmNode>> rings = new ArrayList<>();
        if (relation == null || !relation.has("members")) return rings;
        for (JsonElement memberEl : relation.getAsJsonArray("members")) {
            JsonObject mObj = memberEl.getAsJsonObject();
            String role = mObj.has("role") ? mObj.get("role").getAsString() : "";
            boolean match = innerRole ? "inner".equals(role) : ("outer".equals(role) || role.isEmpty());
            if (!match || !mObj.has("geometry")) continue;
            List<OsmNode> segment = new ArrayList<>();
            for (JsonElement pointEl : mObj.getAsJsonArray("geometry")) {
                JsonObject point = pointEl.getAsJsonObject();
                if (point.has("lat") && point.has("lon")) {
                    segment.add(new OsmNode(point.get("lat").getAsDouble(), point.get("lon").getAsDouble()));
                }
            }
            if (segment.size() >= 2) {
                appendRingSegment(rings, segment);
            }
        }
        return rings;
    }

    /**
     * Parses an OSM dimensional height/width string into metres, accurately handling:
     * <ul>
     *   <li>Imperial feet &amp; inches ({@code "25'9\""}, {@code "35'"}, {@code "35 ft"}, {@code "35 feet"})</li>
     *   <li>Metric suffixes ({@code "12.5 m"}, {@code "450 cm"}, {@code "4500 mm"})</li>
     *   <li>European decimal commas ({@code "12,5"})</li>
     *   <li>Semicolon lists &amp; hyphenated ranges ({@code "12;15"} or {@code "10-12"} &rarr; never concatenated to {@code 1012}!)</li>
     * </ul>
     */
    public static double parseDimensionMeters(String raw) {
        if (raw == null) return 0.0;
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.isEmpty()) return 0.0;
        int semi = s.indexOf(';');
        if (semi > 0) s = s.substring(0, semi).trim();

        // Feet + optional inches: e.g. 25'9", 25' 9.5", 35'
        int apos = s.indexOf('\'');
        if (apos > 0) {
            try {
                String ftPart = s.substring(0, apos).trim().replace(',', '.');
                double ft = Double.parseDouble(ftPart.replaceAll("[^0-9.+\\-]", ""));
                double in = 0.0;
                String rest = s.substring(apos + 1).replace("\"", "").replace("in", "").trim().replace(',', '.');
                if (!rest.isEmpty()) {
                    String cleanIn = rest.replaceAll("[^0-9.]", "");
                    if (!cleanIn.isEmpty()) {
                        in = Double.parseDouble(cleanIn);
                    }
                }
                return Math.max(0.0, ft * 0.3048 + in * 0.0254);
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }

        double unitScale = 1.0;
        if (s.contains("ft") || s.contains("feet") || s.contains("foot")) {
            unitScale = 0.3048;
        } else if (s.endsWith("cm") || s.contains(" cm")) {
            unitScale = 0.01;
        } else if (s.endsWith("mm") || s.contains(" mm")) {
            unitScale = 0.001;
        } else if (s.endsWith("\"") || s.endsWith("in") || s.contains(" inch")) {
            unitScale = 0.0254;
        }

        s = s.replace(',', '.');
        // Extract first numeric token (or upper bound of a positive A-B range like "10-12")
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(?:-\\s*([0-9]+(?:\\.[0-9]+)?))?").matcher(s);
        if (m.find()) {
            try {
                double v1 = Double.parseDouble(m.group(1));
                if (m.group(2) != null && !s.startsWith("-")) {
                    double v2 = Double.parseDouble(m.group(2));
                    if (v2 >= v1 && v2 <= v1 * 3.0) {
                        return v2 * unitScale;
                    }
                }
                return v1 * unitScale;
            } catch (NumberFormatException ignored) {}
        }
        return 0.0;
    }

    /**
     * Guards against unlabeled-feet municipal imports (e.g. San Francisco residential footprints
     * with {@code height=35} or {@code height=55} on 2–3 storey homes) while preserving genuine
     * tall towers, churches, industrial halls, and skyscrapers.
     */
    public static double normalizeBuildingHeightMeters(
            double heightM,
            int explicitLevels,
            double roofHeightM,
            String subType,
            String roofShape,
            String rawHeightStr) {
        if (heightM <= 0.0) return 0.0;
        if (rawHeightStr != null) {
            String low = rawHeightStr.toLowerCase(java.util.Locale.ROOT);
            // If explicit metric unit was written ("35 m"), trust it unconditionally.
            if (low.contains("m") && !low.contains("ft") && !low.contains("'")) {
                return heightM;
            }
            if (low.contains("'") || low.contains("ft") || low.contains("feet")) {
                return heightM; // Already converted by parseDimensionMeters
            }
        }
        String rs = roofShape != null ? roofShape.toLowerCase(java.util.Locale.ROOT) : "";
        if ("spire".equals(rs) || "dome".equals(rs) || "onion".equals(rs) || "pyramidal".equals(rs)) {
            return heightM;
        }
        String st = subType != null ? subType.toLowerCase(java.util.Locale.ROOT) : "";
        boolean monumentalOrTallUse = "church".equals(st) || "cathedral".equals(st) || "chapel".equals(st)
            || "mosque".equals(st) || "temple".equals(st) || "synagogue".equals(st)
            || "train_station".equals(st) || "transportation".equals(st) || "hangar".equals(st)
            || "warehouse".equals(st) || "industrial".equals(st) || "stadium".equals(st)
            || "tower".equals(st) || "bunker".equals(st);
        if (monumentalOrTallUse) return heightM;

        // 1. Explicit building:levels present, e.g. levels=2 with height=28 (28 ft = 8.5 m)
        if (explicitLevels > 0 && explicitLevels <= 6) {
            double maxPlausibleM = explicitLevels * 5.0 + roofHeightM + 5.0;
            double asFeetM = heightM * 0.3048;
            if (heightM > maxPlausibleM
                    && asFeetM >= explicitLevels * 2.3
                    && asFeetM <= explicitLevels * 4.5 + roofHeightM + 3.5) {
                return asFeetM;
            }
        }
        // 2. Explicit single-storey accessory/bungalow subtypes where >=19m is unmistakably feet
        boolean singleStoreyType = "bungalow".equals(st) || "garage".equals(st)
            || "garages".equals(st) || "shed".equals(st) || "cabin".equals(st) || "hut".equals(st);
        if (explicitLevels == 0 && singleStoreyType && heightM >= 19.0 && heightM <= 45.0) {
            return heightM * 0.3048;
        }
        return heightM;
    }

    private static List<OsmNode> joinLinearRelationMembers(JsonObject relation) {
        List<List<OsmNode>> chains = new ArrayList<>();
        for (JsonElement memberEl : relation.getAsJsonArray("members")) {
            JsonObject member = memberEl.getAsJsonObject();
            String role = member.has("role") ? member.get("role").getAsString() : "";
            if ("inner".equals(role) || !member.has("geometry")) continue;
            List<OsmNode> segment = new ArrayList<>();
            for (JsonElement pointEl : member.getAsJsonArray("geometry")) {
                JsonObject point = pointEl.getAsJsonObject();
                if (point.has("lat") && point.has("lon"))
                    segment.add(new OsmNode(point.get("lat").getAsDouble(),
                            point.get("lon").getAsDouble()));
            }
            if (segment.size() >= 2) appendRingSegment(chains, segment);
        }
        List<OsmNode> longest = List.of();
        for (List<OsmNode> chain : chains)
            if (chain.size() > longest.size()) longest = chain;
        return longest;
    }

    private static boolean pointInRing(double lat, double lon, OsmNode[] ring) {
        boolean inside = false;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++)
            if (((ring[i].lat > lat) != (ring[j].lat > lat))
                    && lon < (ring[j].lon - ring[i].lon) * (lat - ring[i].lat)
                    / (ring[j].lat - ring[i].lat) + ring[i].lon)
                inside = !inside;
        return inside;
    }

    private static boolean sameNode(OsmNode a, OsmNode b) {
        return Math.abs(a.lat - b.lat) < 1e-9 && Math.abs(a.lon - b.lon) < 1e-9;
    }

    /**
     * Long-axis centerline of a closed man_made=bridge ring.
     * metrics[0] = length metres, metrics[1] = width metres.
     */
    static OsmNode[] centerlineFromRing(
            OsmNode[] ring, double[] metrics) {
        int n = ring.length;
        if (n >= 2 && sameNode(ring[0], ring[n - 1])) n--;
        if (n < 3) return null;
        double clat = 0, clon = 0;
        for (int i = 0; i < n; i++) {
            clat += ring[i].lat;
            clon += ring[i].lon;
        }
        clat /= n;
        clon /= n;
        double cos = Math.cos(Math.toRadians(clat));
        double m = 111320.0;
        double xx = 0, xz = 0, zz = 0;
        double[] dx = new double[n];
        double[] dz = new double[n];
        for (int i = 0; i < n; i++) {
            dx[i] = (ring[i].lon - clon) * m * cos;
            dz[i] = (ring[i].lat - clat) * m;
            xx += dx[i] * dx[i];
            xz += dx[i] * dz[i];
            zz += dz[i] * dz[i];
        }
        xx /= n; xz /= n; zz /= n;
        double disc = Math.sqrt(
            (xx - zz) * (xx - zz) + 4 * xz * xz);
        double l1 = (xx + zz + disc) / 2;
        double vx = xz, vz = l1 - xx;
        if (Math.hypot(vx, vz) < 1e-9) {
            vx = l1 - zz;
            vz = xz;
        }
        double vlen = Math.hypot(vx, vz);
        if (vlen < 1e-9) return null;
        vx /= vlen;
        vz /= vlen;
        double tMin = Double.POSITIVE_INFINITY;
        double tMax = Double.NEGATIVE_INFINITY;
        double wMax = 0;
        for (int i = 0; i < n; i++) {
            double t = dx[i] * vx + dz[i] * vz;
            if (t < tMin) tMin = t;
            if (t > tMax) tMax = t;
            double w = Math.abs(-vz * dx[i] + vx * dz[i]);
            if (w > wMax) wMax = w;
        }
        double length = tMax - tMin;
        if (length < 8) return null;
        if (metrics != null && metrics.length >= 2) {
            metrics[0] = length;
            metrics[1] = Math.max(8, wMax * 2);
        }
        OsmNode start = new OsmNode(
            clat + (tMin * vz) / m,
            clon + (tMin * vx) / (m * cos));
        OsmNode end = new OsmNode(
            clat + (tMax * vz) / m,
            clon + (tMax * vx) / (m * cos));
        return new OsmNode[] { start, end };
    }

    private static final Set<Long> droppedCarriagewayLog =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Highway bridge=yes ways that sit inside a man_made=bridge
     * (761604461 vs 852586032/035) are the same physical span.
     * The outline owns placement.
     */
    private static void dropCoveredCarriageways(
            List<OsmStructure> structures) {
        // Keep both highway carriageways (852586032 / 035).
        // man_made=bridge is towers/cables, not a third road.
    }

    private static OsmStructure copyWithNodes(OsmStructure b, OsmNode[] nodes, long osmId) {
        OsmStructure copy = new OsmStructure(b.type, b.subType, b.name, nodes, b.isArea, osmId,
                b.material, b.levels, b.height, b.roofShape, b.roofMaterial,
                b.surface, b.lanes, b.isOneWay, b.minHeight, b.roofHeight,
                b.roofDirection, b.colour, b.roofColour, b.isPart, b.parentOsmId,
                b.layer, b.tunnel, b.isRailBridge, b.bridgeStructure,
                b.startYear, b.endYear);
        copy.innerRings = b.innerRings;
        copy.osmElementType = b.osmElementType;
        copy.rawTags = b.rawTags;
        copy.entranceNodes = b.entranceNodes;
        copy.explicitWidth = b.explicitWidth;
        copy.outlineRing = b.outlineRing;
        copy.underground = b.underground;
        copy.buildingPassage = b.buildingPassage;
        copy.hasValidLayerContext = b.hasValidLayerContext;
        copy.studioLayerOverride = b.studioLayerOverride;
        copy.indoorUpperLevel = b.indoorUpperLevel;
        copy.tunnelShape = b.tunnelShape;
        copy.levelTag = b.levelTag;
        copy.inclineTag = b.inclineTag;
        copy.escalator = b.escalator;
        copy.handrailMode = b.handrailMode;
        return copy;
    }

    // ── CONTEXT ENRICHMENT ────────────────────────────────────
    // A structure inherits identity from what is mapped INSIDE it.
    // Way 635428057 is an anonymous {building=transportation,
    // layer=3} box — but it contains node 7052069757
    // {railway=station, name="Secunderabad East",
    // network="Hyderabad Metro", wikidata=Q58814860}. The way's own
    // tags say almost nothing; the contained node says everything.
    // Buildings with no name / generic subtype adopt the name,
    // subtype and start_date of a context POI they contain, which
    // then flows into ALL downstream consumers for free:
    //   - StructureDateEstimator ("station" → SIG_STATION signal)
    //   - WikiDataLookup (a name to resolve → real opening year)
    //   - ParadoxMath ("station" weight 1.6, named ×1.5)
    //   - visibility filtering at time jumps

    /** Point feature that carries identity for its container. */
    private static final class ContextPoi {
        final double lat, lon;
        final String name, subType;
        final int startYear;
        ContextPoi(double lat, double lon, String name,
                String subType, int startYear) {
            this.lat = lat; this.lon = lon;
            this.name = name; this.subType = subType;
            this.startYear = startYear;
        }
    }

    /** man_made=bridge outline: the identity carrier of a major
     *  bridge. Durgam Cheruvu (761604461) holds name, wikidata
     *  and bridge:structure=suspension on the OUTLINE polygon;
     *  the carriageway ways inside carry only bridge=yes+layer.
     *  Never rendered; donates identity to contained bridges. */
    private static final class BridgeOutline {
        final long osmId;
        final OsmNode[] ring;
        final double minLat, maxLat, minLon, maxLon;
        final String name;
        final BridgeStructure structure;
        final int startYear;
        final int layer;
        BridgeOutline(OsmNode[] ring, String name,
                BridgeStructure structure, int startYear,
                int layer, long osmId) {
            this.osmId = osmId;
            this.ring = ring;
            this.name = name;
            this.structure = structure;
            this.startYear = startYear;
            this.layer = layer;
            double mnLa = 90, mxLa = -90,
                   mnLo = 180, mxLo = -180;
            for (OsmNode n : ring) {
                mnLa = Math.min(mnLa, n.lat);
                mxLa = Math.max(mxLa, n.lat);
                mnLo = Math.min(mnLo, n.lon);
                mxLo = Math.max(mxLo, n.lon);
            }
            this.minLat = mnLa; this.maxLat = mxLa;
            this.minLon = mnLo; this.maxLon = mxLo;
        }
        boolean contains(double lat, double lon) {
            if (lat < minLat || lat > maxLat
                    || lon < minLon || lon > maxLon)
                return false;
            return pointInRing(lat, lon, ring);
        }
    }

    /** Parses a man_made=bridge outline, or null. */
    private BridgeOutline bridgeOutlineOf(JsonObject obj) {
        JsonObject tags = obj.has("tags")
            ? obj.getAsJsonObject("tags") : null;
        if (tags == null) return null;
        if (!"bridge".equals(getTag(tags, "man_made")))
            return null;
        List<OsmNode> ring = new ArrayList<>();
        if (obj.has("geometry")) {
            JsonArray geom = obj.getAsJsonArray("geometry");
            for (int i = 0; i < geom.size(); i++) {
                JsonObject g = geom.get(i).getAsJsonObject();
                if (g.has("lat") && g.has("lon"))
                    ring.add(new OsmNode(
                        g.get("lat").getAsDouble(),
                        g.get("lon").getAsDouble()));
            }
        } else if (obj.has("members")) {
            for (JsonElement m : obj.getAsJsonArray("members")) {
                JsonObject mObj = m.getAsJsonObject();
                String role = mObj.has("role")
                    ? mObj.get("role").getAsString() : "";
                if (!("outer".equals(role) || role.isEmpty())
                        || !mObj.has("geometry")) continue;
                for (JsonElement p : mObj.getAsJsonArray("geometry")) {
                    JsonObject g = p.getAsJsonObject();
                    if (g.has("lat") && g.has("lon"))
                        ring.add(new OsmNode(
                            g.get("lat").getAsDouble(),
                            g.get("lon").getAsDouble()));
                }
            }
        }
        if (ring.size() < 3) return null;
        // structure type: bridge:structure preferred, else the
        // (unusual but observed) bridge:structure value on the
        // bridge tag itself
        BridgeStructure bs = null;
        String structTag = getTag(tags, "bridge:structure");
        if (structTag != null)
            bs = BridgeStructure.fromStructureTag(structTag);
        long id = obj.has("id")
            ? obj.get("id").getAsLong() : 0;
        int outlineLayer = OsmLayerRules.parseLayer(
            getTag(tags, "layer"));
        return new BridgeOutline(
            ring.toArray(new OsmNode[0]),
            getTag(tags, "name"),
            bs,
            HistoricalDateParser.parse(
                getTag(tags, "start_date")),
            outlineLayer,
            id);
    }

    /** Contained bridge ways inherit name/structure/date/layer from a
     *  man_made=bridge outline covering them. Midpoint decides
     *  containment (a carriageway may poke past the outline at
     *  the abutments). */
    private static int enrichBridgesFromOutlines(
            List<OsmStructure> structures,
            List<BridgeOutline> outlines) {
        if (outlines.isEmpty()) return 0;
        int enriched = 0;
        for (int i = 0; i < structures.size(); i++) {
            OsmStructure s = structures.get(i);
            if (s.type != StructureType.BRIDGE) continue;
            if (s.nodes.length < 2) continue;
            OsmNode mid = s.nodes[s.nodes.length / 2];
            for (BridgeOutline o : outlines) {
                if (!o.contains(mid.lat, mid.lon)) continue;
                String newName = (s.name == null
                        || s.name.isBlank())
                    && o.name != null ? o.name : s.name;
                BridgeStructure newBs =
                    (s.bridgeStructure == null
                        || s.bridgeStructure
                            == BridgeStructure.BEAM)
                    && o.structure != null
                    ? o.structure : s.bridgeStructure;
                int newStart = s.startYear
                        == HistoricalDateParser.UNKNOWN_YEAR
                        && o.startYear
                        != HistoricalDateParser.UNKNOWN_YEAR
                    ? o.startYear : s.startYear;
                int newLayer = s.layer == 0 && o.layer > 0
                    ? o.layer : s.layer;
                boolean changed =
                    !Objects.equals(newName, s.name)
                    || newBs != s.bridgeStructure
                    || newStart != s.startYear
                    || newLayer != s.layer;
                if (!changed) continue;
                OsmStructure copy = new OsmStructure(
                    s.type, s.subType, newName, s.nodes,
                    s.isArea, s.osmId, s.material,
                    s.levels, s.height, s.roofShape,
                    s.roofMaterial, s.surface, s.lanes,
                    s.isOneWay, s.minHeight, s.roofHeight,
                    s.roofDirection, s.colour, s.roofColour,
                    s.isPart, s.parentOsmId, newLayer,
                    s.tunnel, s.isRailBridge,
                    newBs, newStart, s.endYear);
                copy.innerRings = s.innerRings;
                copy.osmElementType = s.osmElementType;
                copy.rawTags = s.rawTags;
                copy.entranceNodes = s.entranceNodes;
                copy.explicitWidth = s.explicitWidth;
                copy.outlineRing = s.outlineRing;
                copy.underground = s.underground;
                copy.buildingPassage = s.buildingPassage;
                copy.hasValidLayerContext = s.hasValidLayerContext;
                copy.studioLayerOverride = s.studioLayerOverride;
                copy.indoorUpperLevel = s.indoorUpperLevel;
                copy.tunnelShape = s.tunnelShape;
                copy.levelTag = s.levelTag;
                copy.inclineTag = s.inclineTag;
                copy.escalator = s.escalator;
                copy.handrailMode = s.handrailMode;
                structures.set(i, copy);
                enriched++;
                if (newBs != null
                        && newBs != BridgeStructure.BEAM)
                    LOGGER.info("BRIDGE OUTLINE ENRICH: way {} "
                        + "inherited {} from outline {} ({})",
                        s.osmId, newBs, o.osmId,
                        o.name != null ? o.name : "?");
                break;
            }
        }
        return enriched;
    }

    /** Building subtypes vague enough to be overridden by a
     *  contained POI or zone's more specific identity.
     *  "transportation", "roof", and "public" carry real structural
     *  semantics and must NEVER be hijacked into monuments/shops. */
    private static final Set<String> GENERIC_BUILDING_SUBTYPES =
        Set.of("yes");

    /** Grouping/routing/administrative relation types that are NOT
     *  physical 3D hulls (e.g. relation/7216547 type=site at King's Cross). */
    private static final Set<String> NON_PHYSICAL_RELATION_TYPES =
        Set.of("site", "route", "route_master", "superroute",
            "public_transport", "network", "associatedStreet",
            "street", "boundary", "enforcement", "restriction",
            "waterway", "destination_sign", "connectivity",
            "person", "defaults", "collection", "tmc");

    private static final class ZoneOutline {
        final OsmNode[] ring;
        final String zoneSubType;
        final double minLat, maxLat, minLon, maxLon;
        ZoneOutline(OsmNode[] ring, String zoneSubType) {
            this.ring = ring;
            this.zoneSubType = zoneSubType;
            double mnLa = Double.MAX_VALUE, mxLa = -Double.MAX_VALUE;
            double mnLo = Double.MAX_VALUE, mxLo = -Double.MAX_VALUE;
            for (OsmNode n : ring) {
                if (n.lat < mnLa) mnLa = n.lat;
                if (n.lat > mxLa) mxLa = n.lat;
                if (n.lon < mnLo) mnLo = n.lon;
                if (n.lon > mxLo) mxLo = n.lon;
            }
            this.minLat = mnLa; this.maxLat = mxLa;
            this.minLon = mnLo; this.maxLon = mxLo;
        }
        boolean contains(double lat, double lon) {
            if (lat < minLat || lat > maxLat || lon < minLon || lon > maxLon) return false;
            return pointInRing(lat, lon, ring);
        }
    }

    /** Extracts a zoning/institutional area polygon (0 ground blocks,
     *  donates architectural subtype to untagged building=yes inside it). */
    private ZoneOutline zoneOutlineOf(JsonObject obj) {
        String objType = obj.has("type") ? obj.get("type").getAsString() : "";
        if ("node".equals(objType)) return null;
        JsonObject tags = obj.has("tags") ? obj.getAsJsonObject("tags") : null;
        if (tags == null) return null;
        String landuse = getTag(tags, "landuse");
        String amenity = getTag(tags, "amenity");
        String zSub = null;
        if (landuse != null) {
            zSub = switch (landuse) {
                case "industrial" -> "industrial";
                case "commercial" -> "commercial";
                case "retail"     -> "retail";
                default           -> null;
            };
        }
        if (zSub == null && amenity != null) {
            zSub = switch (amenity) {
                case "school", "college", "university" -> "school";
                case "hospital"                        -> "hospital";
                default                                -> null;
            };
        }
        if (zSub == null) return null;
        List<OsmNode> ring = new ArrayList<>();
        if (obj.has("geometry")) {
            JsonArray geom = obj.getAsJsonArray("geometry");
            for (int i = 0; i < geom.size(); i++) {
                JsonObject g = geom.get(i).getAsJsonObject();
                if (g.has("lat") && g.has("lon"))
                    ring.add(new OsmNode(g.get("lat").getAsDouble(), g.get("lon").getAsDouble()));
            }
        } else if (obj.has("members")) {
            for (JsonElement m : obj.getAsJsonArray("members")) {
                JsonObject mObj = m.getAsJsonObject();
                String role = mObj.has("role") ? mObj.get("role").getAsString() : "";
                if (!("outer".equals(role) || role.isEmpty()) || !mObj.has("geometry")) continue;
                for (JsonElement p : mObj.getAsJsonArray("geometry")) {
                    JsonObject g = p.getAsJsonObject();
                    if (g.has("lat") && g.has("lon"))
                        ring.add(new OsmNode(g.get("lat").getAsDouble(), g.get("lon").getAsDouble()));
                }
            }
        }
        if (ring.size() < 3) return null;
        return new ZoneOutline(ring.toArray(new OsmNode[0]), zSub);
    }

    private static int enrichFromZones(
            List<OsmStructure> structures,
            List<ZoneOutline> zones) {
        if (zones.isEmpty()) return 0;
        int enriched = 0;
        for (int i = 0; i < structures.size(); i++) {
            OsmStructure s = structures.get(i);
            if (s.type != StructureType.BUILDING || !s.isArea || s.nodes.length < 3) continue;
            if (s.subType != null && !GENERIC_BUILDING_SUBTYPES.contains(s.subType)) continue;
            double cLat = (s.minLat + s.maxLat) * 0.5;
            double cLon = (s.minLon + s.maxLon) * 0.5;
            for (ZoneOutline z : zones) {
                if (!z.contains(cLat, cLon)) continue;
                OsmStructure copy = cloneWithOverrides(
                    s, z.zoneSubType, s.name, s.material, s.colour,
                    s.roofMaterial, s.roofColour, s.parentOsmId, s.startYear);
                structures.set(i, copy);
                enriched++;
                break;
            }
        }
        return enriched;
    }

    /** S3DB inheritance: untagged BUILDING_PART polygons enclosed by a
     *  parent BUILDING inherit the parent's material, colour, roofMaterial,
     *  roofColour, subType, name, startYear, and parentOsmId (fixes e.g.
     *  Berlin Alte Nationalgalerie sandstone parts). */
    private static int enrichPartsFromParents(List<OsmStructure> structures) {
        List<OsmStructure> parents = new ArrayList<>();
        for (OsmStructure s : structures) {
            if (s.type == StructureType.BUILDING && s.isArea && s.nodes.length >= 3) {
                parents.add(s);
            }
        }
        if (parents.isEmpty()) return 0;
        int inherited = 0;
        for (int i = 0; i < structures.size(); i++) {
            OsmStructure p = structures.get(i);
            if (p.type != StructureType.BUILDING_PART || !p.isArea || p.nodes.length < 3) continue;
            double cLat = 0, cLon = 0;
            int count = 0;
            for (OsmNode n : p.nodes) {
                cLat += n.lat;
                cLon += n.lon;
                count++;
            }
            if (count == 0) continue;
            cLat /= count;
            cLon /= count;
            OsmStructure bestParent = null;
            double bestArea = Double.MAX_VALUE;
            for (OsmStructure b : parents) {
                if (cLat < b.minLat - 0.00005 || cLat > b.maxLat + 0.00005
                        || cLon < b.minLon - 0.00005 || cLon > b.maxLon + 0.00005) {
                    continue;
                }
                if (!b.containsPoint(cLat, cLon) && !b.containsPoint(p.nodes[0].lat, p.nodes[0].lon)) {
                    continue;
                }
                double bboxArea = (b.maxLat - b.minLat) * (b.maxLon - b.minLon);
                if (bboxArea < bestArea) {
                    bestArea = bboxArea;
                    bestParent = b;
                }
            }
            if (bestParent == null) continue;
            String newMat = (p.material == null || p.material.isBlank()) ? bestParent.material : p.material;
            String newCol = (p.colour == null || p.colour.isBlank()) ? bestParent.colour : p.colour;
            String newRoofMat = (p.roofMaterial == null || p.roofMaterial.isBlank()) ? bestParent.roofMaterial : p.roofMaterial;
            String newRoofCol = (p.roofColour == null || p.roofColour.isBlank()) ? bestParent.roofColour : p.roofColour;
            String newSub = (p.subType == null || "yes".equals(p.subType))
                    && bestParent.subType != null && !"yes".equals(bestParent.subType)
                ? bestParent.subType : p.subType;
            String newName = (p.name == null || p.name.isBlank()) ? bestParent.name : p.name;
            long newParentId = p.parentOsmId != 0 ? p.parentOsmId : bestParent.osmId;
            int newStart = (p.startYear == HistoricalDateParser.UNKNOWN_YEAR)
                ? bestParent.startYear : p.startYear;
            if (Objects.equals(newMat, p.material)
                    && Objects.equals(newCol, p.colour)
                    && Objects.equals(newRoofMat, p.roofMaterial)
                    && Objects.equals(newRoofCol, p.roofColour)
                    && Objects.equals(newSub, p.subType)
                    && Objects.equals(newName, p.name)
                    && newParentId == p.parentOsmId
                    && newStart == p.startYear) {
                continue;
            }
            OsmStructure copy = cloneWithOverrides(
                p, newSub, newName, newMat, newCol, newRoofMat, newRoofCol, newParentId, newStart);
            structures.set(i, copy);
            inherited++;
        }
        return inherited;
    }

    private static OsmStructure cloneWithOverrides(
            OsmStructure s, String newSub, String newName,
            String newMat, String newCol, String newRoofMat, String newRoofCol,
            long newParentId, int newStart) {
        OsmStructure copy = new OsmStructure(
            s.type, newSub, newName, s.nodes,
            s.isArea, s.osmId, newMat,
            s.levels, s.height, s.roofShape,
            newRoofMat, s.surface, s.lanes,
            s.isOneWay, s.minHeight, s.roofHeight,
            s.roofDirection, newCol, newRoofCol,
            s.isPart, newParentId, s.layer,
            s.tunnel, s.isRailBridge,
            s.bridgeStructure, newStart, s.endYear);
        copy.innerRings = s.innerRings;
        copy.osmElementType = s.osmElementType;
        copy.rawTags = s.rawTags;
        copy.entranceNodes = s.entranceNodes;
        copy.explicitWidth = s.explicitWidth;
        copy.outlineRing = s.outlineRing;
        copy.underground = s.underground;
        copy.buildingPassage = s.buildingPassage;
        copy.hasValidLayerContext = s.hasValidLayerContext;
        copy.studioLayerOverride = s.studioLayerOverride;
        copy.indoorUpperLevel = s.indoorUpperLevel;
        copy.tunnelShape = s.tunnelShape;
        copy.levelTag = s.levelTag;
        copy.inclineTag = s.inclineTag;
        copy.escalator = s.escalator;
        copy.handrailMode = s.handrailMode;
        return copy;
    }

    /** bridge=* lifecycle values: the bridge does not physically
     *  exist right now (taginfo worldwide counts in comment at
     *  the usage site). Distinct from abandoned/ruins, which
     *  still stand and are rendered. */
    private static final Set<String> LIFECYCLE_BRIDGE_VALUES =
        Set.of("razed", "construction", "proposed",
            "collapsed", "dismantled", "demolished",
            "destroyed", "removed");

    /** Parses a context POI node, or null if this element is not
     *  one. These nodes never render directly (parseElement
     *  returns null for them unless they are standalone landmarks);
     *  they exist to donate identity. */
    private ContextPoi contextPoiOf(JsonObject obj) {
        if (!"node".equals(obj.has("type")
                ? obj.get("type").getAsString() : ""))
            return null;
        if (!obj.has("lat") || !obj.has("lon")) return null;
        JsonObject tags = obj.has("tags")
            ? obj.getAsJsonObject("tags") : null;
        if (tags == null) return null;

        String railway  = getTag(tags, "railway");
        String pt       = getTag(tags, "public_transport");
        String amenity  = getTag(tags, "amenity");
        String historic = getTag(tags, "historic");
        String tourism  = getTag(tags, "tourism");
        String shop     = getTag(tags, "shop");

        String sub = null;
        if ("station".equals(railway) || "halt".equals(railway)
                || "station".equals(pt)) {
            sub = "train_station";
        } else if ("place_of_worship".equals(amenity)) {
            String rel = getTag(tags, "religion");
            sub = rel == null ? "church" : switch (rel) {
                case "christian"           -> "church";
                case "muslim"              -> "mosque";
                case "jewish"              -> "synagogue";
                case "hindu", "buddhist",
                     "jain", "sikh"        -> "temple";
                default                    -> "temple";
            };
        } else if (historic != null) {
            String memType = getTag(tags, "memorial");
            if ("plaque".equals(memType) || "stolperstein".equals(memType)
                    || "blue_plaque".equals(memType) || "bench".equals(memType)) {
                return null;
            }
            sub = switch (historic) {
                case "monument", "memorial" -> "monument";
                case "castle", "fort"       -> "castle";
                case "ruins"                -> "monument";
                default                     -> null;
            };
        } else if (tourism != null) {
            sub = switch (tourism) {
                case "hotel", "hostel", "motel", "guest_house" -> "hotel";
                case "museum", "gallery"                       -> "civic";
                default                                        -> null;
            };
        } else if (amenity != null) {
            sub = switch (amenity) {
                case "school", "college", "university" -> "school";
                case "hospital", "clinic"              -> "hospital";
                case "restaurant", "cafe", "fast_food",
                     "pub", "bar", "bank", "pharmacy"  -> "retail";
                default                                -> null;
            };
        } else if (shop != null && !"no".equalsIgnoreCase(shop)) {
            sub = "retail";
        }
        if (sub == null) return null;

        return new ContextPoi(
            obj.get("lat").getAsDouble(),
            obj.get("lon").getAsDouble(),
            getTag(tags, "name"),
            sub,
            HistoricalDateParser.parse(
                getTag(tags, "start_date")));
    }

    /** Lets anonymous/generic buildings inherit name, subtype and
     *  start_date from a context POI they geometrically contain.
     *  Replaces entries in-place; returns how many inherited. */
    private static int enrichFromContext(
            List<OsmStructure> structures,
            List<ContextPoi> pois) {
        if (pois.isEmpty()) return 0;
        int enriched = 0;
        for (int i = 0; i < structures.size(); i++) {
            OsmStructure s = structures.get(i);
            if (s.type != StructureType.BUILDING
                    || !s.isArea) continue;
            boolean nameless = s.name == null
                || s.name.isBlank();
            boolean genericSub = s.subType == null
                || GENERIC_BUILDING_SUBTYPES
                    .contains(s.subType);
            if (!nameless && !genericSub) continue;
            double spanLatM = (s.maxLat - s.minLat) * 111320.0;
            double spanLonM = (s.maxLon - s.minLon) * 111320.0
                * Math.cos(Math.toRadians((s.minLat + s.maxLat) * 0.5));
            for (ContextPoi p : pois) {
                if (!s.containsPoint(p.lat, p.lon)) continue;
                // A small monument/memorial node inside a large building (>25m)
                // is an indoor statue/memorial, NOT the identity of the whole building!
                if ("monument".equals(p.subType) && (spanLatM > 25.0 || spanLonM > 25.0)) {
                    continue;
                }
                String newName = (nameless && p.name != null && !"retail".equals(p.subType))
                    ? p.name : s.name;
                String newSub = (genericSub
                        && p.subType != null)
                    ? p.subType : s.subType;
                int newStart = (s.startYear
                        == HistoricalDateParser.UNKNOWN_YEAR
                        && p.startYear
                        != HistoricalDateParser.UNKNOWN_YEAR)
                    ? p.startYear : s.startYear;
                boolean changed =
                    !Objects.equals(newName, s.name)
                    || !Objects.equals(newSub, s.subType)
                    || newStart != s.startYear;
                if (!changed) continue;
                OsmStructure copy = cloneWithOverrides(
                    s, newSub, newName, s.material, s.colour,
                    s.roofMaterial, s.roofColour, s.parentOsmId, newStart);
                structures.set(i, copy);
                enriched++;
                break;
            }
        }
        return enriched;
    }

    private OsmStructure parseElement(JsonObject obj) {
        String objType = obj.has("type")
            ? obj.get("type").getAsString() : "";
        JsonObject tags = obj.has("tags")
            ? obj.getAsJsonObject("tags") : null;
        if (tags == null) return null;
        if ("relation".equals(objType)) {
            String relType = getTag(tags, "type");
            if (relType != null && NON_PHYSICAL_RELATION_TYPES.contains(relType.trim())) {
                return null;
            }
        }
        long osmId = obj.has("id")
            ? obj.get("id").getAsLong() : 0;

        // Dates come from every tag OSM actually uses, not only start_date/end_date, and the
        // provenance of the date is counted so the coverage of real dates is a number.
        net.buildtheearth.terraplusplus.generator.historical.DateProvenance.StartDate startDate =
            net.buildtheearth.terraplusplus.generator.historical.DateProvenance.startDate(k -> getTag(tags, k));
        net.buildtheearth.terraplusplus.generator.historical.DateProvenance.StartDate endDate =
            net.buildtheearth.terraplusplus.generator.historical.DateProvenance.endDate(k -> getTag(tags, k));
        int startYear = startDate.year;
        int endYear   = endDate.year;

        // ── CASE 2 RANGES, LIVE ──────────────────────────────
        // "1890s" used to become 1890 and the building appeared a decade too early in every
        // time jump. A range is now shown from its LATEST year (see
        // HistoricalDateParser.startYearForVisibility); exact tags are unchanged.
        if (startYear != HistoricalDateParser.UNKNOWN_YEAR) {
            int visible = HistoricalDateParser.startYearForVisibility(k -> getTag(tags, k));
            if (visible != HistoricalDateParser.UNKNOWN_YEAR) startYear = visible;
        }
        net.buildtheearth.terraplusplus.generator.historical.DateProvenance
            .count(startYear == HistoricalDateParser.UNKNOWN_YEAR
                ? net.buildtheearth.terraplusplus.generator.historical.DateProvenance.GUESSED
                : startDate.source);

        StructureType type = null;
        String subType = null;
        boolean isArea = false, isPart = false,
                isRailBridge = false,
                tunnel = false;
        BridgeStructure bridgeStructure = null;

        String rawLayerTag = getTag(tags, "layer");
        int layer = OsmLayerRules.parseLayer(rawLayerTag);
        if (osmId == 500394344L && studioTargetTraceLogged.add(osmId)) {
            LOGGER.info("[World Studio] station way {} parsed tags: layerTag={} parsedLayer={} layerEditPresent={} savedLayerEdit={}",
                osmId, rawLayerTag, layer,
                localPatch.hasTagOverride(osmId,"layer"),
                localPatch.tagOverrideValue(osmId,"layer"));
        }
        String tunnelTag = getTag(tags, "tunnel");
        String tunnelStructureTag =
            getTag(tags, "tunnel:structure");
        String coveredTag = getTag(tags, "covered");
        String locationTag = getTag(tags, "location");
        String indoorTag = getTag(tags, "indoor");
        String levelTag = getTag(tags, "level");
        String inclineTag = getTag(tags, "incline");
        String conveyingTag = getTag(tags, "conveying");
        String escalatorTag = getTag(tags, "escalator");
        int handrailMode = OsmLayerRules.parseHandrailMode(
            getTag(tags, "handrail"),
            getTag(tags, "handrail:left"),
            getTag(tags, "handrail:right"),
            getTag(tags, "handrail:center"));
        boolean isEscalator = OsmLayerRules.isEscalator(
            conveyingTag, escalatorTag);
        String cuttingTag = getTag(tags, "cutting");
        String embankmentTag = getTag(tags, "embankment");
        boolean surfacePassage =
            OsmLayerRules.isSurfacePassage(
                tunnelTag, coveredTag, locationTag);
        tunnel = OsmLayerRules.isBuriedWay(
            tunnelTag, coveredTag, locationTag,
            indoorTag, levelTag, layer);
        // D3 level continuity: way/980220977 (Copenhagen, highway=footway, tunnel=yes, no layer and
        // no level) shares both end nodes with surface footways, yet it was built eight blocks
        // below them, cutting the path in two. Without a layer or a level tag OSM says nothing
        // about vertical separation, and a short passage whose ends are at street level IS at
        // street level - so it is drawn there. A real underpass carries layer=-1 and is unaffected.
        boolean tunnelWithoutLevel = tunnel
            && rawLayerTag == null
            && levelTag == null
            && !"subway".equals(getTag(tags, "railway"))
            && !"node".equals(objType);
        // Only pedestrian ways: a road tagged tunnel=yes without a layer is usually a real
        // underpass, and drawing it on the surface would cut the road above it.
        String hwForLevel = getTag(tags, "highway");
        boolean walkable = "footway".equals(hwForLevel) || "path".equals(hwForLevel)
            || "pedestrian".equals(hwForLevel) || "steps".equals(hwForLevel)
            || "corridor".equals(hwForLevel) || "cycleway".equals(hwForLevel);
        if (tunnelWithoutLevel && walkable) {
            double wayLen = wayLengthMetres(obj);
            if (wayLen > 0 && wayLen <= 120.0) {
                tunnel = false;
                layer = 0;
            }
        }
        boolean isSubway =
            "subway".equals(
                getTag(tags, "railway"))
            || "yes".equals(
                getTag(tags, "subway"));

        String bridgeTagValue =
            getTag(tags, "bridge");
        String bridgeStructureTag =
            getTag(tags, "bridge:structure");
        boolean hasBridgeTag =
            bridgeTagValue != null
            && !bridgeTagValue.isEmpty()
            && !"no".equalsIgnoreCase(
                bridgeTagValue)
            // TAGINFO AUDIT: lifecycle values mean the bridge
            // does NOT physically exist today (~1000 ways
            // worldwide: razed=339, construction=437,
            // proposed=127, collapsed/dismantled ~94). They were
            // rendered as real bridges. abandoned(1523)/ruins
            // still stand physically -> still rendered.
            && !LIFECYCLE_BRIDGE_VALUES.contains(
                bridgeTagValue.toLowerCase().trim());

        // OUTLINE WINS: a way can carry BOTH
        // building=yes and building:part=yes -- the
        // Charminar (way 238186115) is tagged exactly
        // like this. Checking building:part first
        // turned the whole monument into an orphan
        // part with no building. If a real building
        // outline tag is present, it IS the building.
        String buildingTag =
            getTag(tags, "building");
        if (buildingTag != null
                && !"no".equalsIgnoreCase(
                    buildingTag.trim())) {
            type = StructureType.BUILDING;
            subType = buildingTag; isArea = true;
        }

        if (type == null) {
            String buildingPart =
                getTag(tags, "building:part");
            if (buildingPart != null) {
                type = StructureType.BUILDING_PART;
                subType = buildingPart;
                isArea = true; isPart = true;
            }
        }

        if (type == null) {
            String highway =
                getTag(tags, "highway");
            if (highway != null) {
                String hwLow = highway.trim().toLowerCase();
                if ("proposed".equals(hwLow)
                        || "planned".equals(hwLow)
                        || "construction".equals(hwLow)
                        || "razed".equals(hwLow)
                        || "dismantled".equals(hwLow)
                        || "no".equals(hwLow)
                        || "elevator".equals(hwLow)) {
                    // non-existent / vertical-shaft highway tag — do not render as road
                } else if ("street_lamp".equals(hwLow)) {
                    type = StructureType.STREET_LAMP;
                    subType = "lamp";
                } else if ("platform".equals(hwLow)) {
                    type = StructureType.PLATFORM;
                    subType = "platform";
                    isArea = "yes".equals(getTag(tags, "area"));
                } else if (
                        "footway".equals(hwLow)
                        || "path".equals(hwLow)
                        || "pedestrian".equals(hwLow)
                        || "steps".equals(hwLow)
                        || "corridor".equals(hwLow)
                        || "bridleway".equals(hwLow)) {
                    type = StructureType.FOOTWAY;
                    subType = hwLow;
                    if ("corridor".equals(hwLow) && !tunnel) {
                        surfacePassage = true;
                    }
                } else if ("cycleway".equals(hwLow)) {
                    type = StructureType.CYCLEWAY;
                    subType = hwLow;
                } else {
                    type = StructureType.ROAD;
                    subType = hwLow;
                }
                if (type != null && hasBridgeTag) {
                    type = StructureType.BRIDGE;
                    tunnel = false;
                    surfacePassage = false;
                    bridgeStructure =
                        resolveBridgeType(
                            bridgeTagValue,
                            bridgeStructureTag);
                }
            }
        }

        if (type == null) {
            String railway =
                getTag(tags, "railway");
            String rwLow = railway != null
                ? railway.trim().toLowerCase() : null;
            if ("platform".equals(rwLow)) {
                type = StructureType.PLATFORM;
                subType = rwLow;
                isArea = "yes".equals(
                    getTag(tags, "area"))
                    || "multipolygon".equals(getTag(tags,"type"))
                    || getTag(tags, "building") != null;
            } else if ("platform_edge".equals(rwLow)
                    && layer < 0 && !tunnel && !hasBridgeTag) {
                // Edge of a platform below the street. Platforms down
                // there are not built, and their edges must not turn
                // into rails and gravel on the street above.
                type = StructureType.PLATFORM;
                subType = rwLow;
            } else if (rwLow != null
                    && !"proposed".equals(rwLow)
                    && !"planned".equals(rwLow)
                    && !"construction".equals(rwLow)
                    && !"razed".equals(rwLow)
                    && !"dismantled".equals(rwLow)
                    && !"abandoned".equals(rwLow)
                    && !"no".equals(rwLow)) {
                type = StructureType.RAILWAY;
                subType = rwLow;
                if (hasBridgeTag) {
                    type = StructureType.BRIDGE;
                    isRailBridge = true;
                    tunnel = false;
                    surfacePassage = false;
                    bridgeStructure =
                        resolveBridgeType(
                            bridgeTagValue,
                            bridgeStructureTag);
                } else if (OsmLayerRules.isBuriedSubway(
                        isSubway, false, tunnelTag,
                        coveredTag, locationTag,
                        indoorTag, levelTag, cuttingTag,
                        embankmentTag, layer)) {
                    if (layer >= 0
                            && OsmLayerRules
                                .deepestUndergroundLevel(
                                    levelTag) == 0)
                        layer = -1;
                    tunnel = true;
                }
            }
        }

        if (type == null && hasBridgeTag) {
            type = StructureType.BRIDGE;
            subType = "yes";
            bridgeStructure = resolveBridgeType(
                bridgeTagValue, bridgeStructureTag);
        }

        if (type == null && !"node".equals(objType)) {
            String barrier =
                getTag(tags, "barrier");
            if (barrier != null)
                switch (barrier) {
                    case "wall" -> {
                        type = StructureType.WALL;
                        subType = "wall";
                    }
                    case "city_wall", "retaining_wall" -> {
                        type = StructureType.WALL;
                        subType = barrier;
                    }
                    case "fence" -> {
                        type = StructureType.FENCE;
                        subType = "fence";
                    }
                    case "hedge" -> {
                        type = StructureType.HEDGE;
                        subType = "hedge";
                    }
                    default -> {
                        type = StructureType.BARRIER;
                        subType = barrier;
                    }
                }
        }

        if (type == null && !"node".equals(objType)) {
            String landuse =
                getTag(tags, "landuse");
            if (landuse != null) {
                switch (landuse) {
                    case "farmland", "orchard",
                         "vineyard", "farmyard",
                         "allotments",
                         "plant_nursery" -> {
                        type = StructureType.FARMLAND;
                        subType = landuse;
                        isArea = true;
                    }
                    case "forest" -> {
                        type = StructureType.FOREST;
                        subType = "forest";
                        isArea = true;
                    }
                    case "meadow", "grass",
                         "village_green",
                         "recreation_ground",
                         "cemetery",
                         "flowerbed" -> {
                        type = StructureType.MEADOW;
                        subType = landuse;
                        isArea = true;
                    }
                    case "parking" -> {
                        type = StructureType.PARKING;
                        subType = "parking";
                        isArea = true;
                    }
                    case "quarry", "landfill" -> {
                        type = StructureType.ROCK;
                        subType = landuse;
                        isArea = true;
                    }
                    default -> {
                        // Carto Description rule: administrative/zoning landuse
                        // (residential, commercial, retail, industrial, military,
                        // railway) defines human use only — 0 artificial ground blocks.
                    }
                }
            }
        }

        if (type == null) {
            String natural =
                getTag(tags, "natural");
            if (natural != null) {
                switch (natural) {
                    case "wood" -> {
                        type = StructureType.FOREST;
                        subType = "wood";
                        isArea = true;
                    }
                    case "scrub", "heath",
                         "grassland" -> {
                        type = StructureType.MEADOW;
                        subType = natural;
                        isArea = true;
                    }
                    case "wetland", "mangrove", "glacier", "beach" -> {
                        type = StructureType.BIOME_AREA;
                        subType = "mangrove".equals(getTag(tags, "wetland"))
                                ? "mangrove" : natural;
                        isArea = true;
                    }
                    case "sand", "mud" -> {
                        type = StructureType.SAND;
                        subType = natural;
                        isArea = true;
                    }
                    case "bare_rock", "scree",
                         "shingle" -> {
                        type = StructureType.ROCK;
                        subType = natural;
                        isArea = true;
                    }
                    case "cliff" -> {
                        if (!"node".equals(objType)) {
                            type = StructureType.WALL;
                            subType = "cliff";
                        }
                    }
                    case "tree_row" -> {
                        type = StructureType.TREE_ROW;
                        subType = natural;
                    }
                    case "tree" -> {
                        type = StructureType.TREE;
                        subType = natural;
                    }
                    default -> { /* unhandled natural value */ }
                }
            }
        }

        if (type == null) {
            String manMade =
                getTag(tags, "man_made");
            if (manMade != null) {
                switch (manMade) {
                    case "bridge" -> {
                        type = StructureType.BRIDGE;
                        subType = "bridge";
                        isArea = true;
                        bridgeStructure = resolveBridgeType(
                            bridgeTagValue,
                            bridgeStructureTag);
                    }
                    case "pier", "breakwater",
                         "groyne", "embankment",
                         "dyke" -> {
                        type = StructureType.PIER;
                        subType = manMade;
                        isArea = "yes".equals(
                            getTag(tags, "area"));
                    }
                    case "pipeline" -> {
                        if (!"node".equals(objType)
                                && ("overground".equals(locationTag)
                                    || "overhead".equals(locationTag)
                                    || "surface".equals(locationTag)
                                    || layer > 0)) {
                            type = StructureType.BARRIER;
                            subType = "pipeline";
                        }
                    }
                    case "tower", "chimney",
                         "water_tower", "cooling_tower",
                         "lighthouse", "mast",
                         "flagpole",
                         "communications_tower",
                         "storage_tank",
                         "silo", "windmill",
                         "obelisk", "crane", "cross" -> {
                        type = StructureType.TOWER;
                        String tType = getTag(tags, "tower:type");
                        if ("cooling".equals(tType)) {
                            subType = "cooling_tower";
                        } else if ("bell_tower".equals(tType)) {
                            subType = "bell_tower";
                        } else if ("observation".equals(tType) || "watchtower".equals(tType)) {
                            subType = "observation_tower";
                        } else {
                            subType = manMade;
                        }
                        isArea = !"node".equals(objType);
                    }
                    default -> { /* unhandled man_made value */ }
                }
            }
        }

        if (type == null) {
            String aeroway =
                getTag(tags, "aeroway");
            if (aeroway != null) {
                switch (aeroway) {
                    case "runway", "taxiway" -> {
                        type = StructureType.RUNWAY;
                        subType = aeroway;
                    }
                    case "apron", "helipad" -> {
                        type = StructureType.APRON;
                        subType = aeroway;
                        isArea = true;
                    }
                    default -> { /* unhandled aeroway value */ }
                }
            }
        }

        if (type == null) {
            String ww = getTag(tags, "waterway");
            if ("dam".equals(ww)
                    || "weir".equals(ww)) {
                type = StructureType.PIER;
                subType = ww;
                isArea = "yes".equals(
                    getTag(tags, "area"));
            } else if (OsmLayerRules
                    .isNavigableCanalTunnel(
                        ww, tunnelTag, locationTag)) {
                type = StructureType.CANAL_TUNNEL;
                subType = "canal";
                tunnel = true;
            }
        }

        if (type == null) {
            String power = getTag(tags, "power");
            if ("tower".equals(power)
                    || "pole".equals(power)) {
                type = StructureType.PYLON;
                subType = power;
            } else if (("line".equals(power) || "minor_line".equals(power)
                    || "cable".equals(power))
                    && !"node".equals(objType)) {
                // the wire itself: a raised cable, drawn by the generator
                type = StructureType.PYLON;
                subType = "power_line";
            } else if ("substation".equals(power)
                    || "plant".equals(power)
                    || "switchgear".equals(power)) {
                // 2D: a fenced switchyard, not a building
                type = StructureType.SUBSTATION;
                subType = power;
                isArea = !"node".equals(objType);
            } else if ("transformer".equals(power)) {
                // 0D: one transformer unit (also mapped as a tiny area)
                type = StructureType.TRANSFORMER;
                subType = "transformer";
                isArea = !"node".equals(objType);
            } else if ("generator".equals(power)
                    && "wind".equals(getTag(tags, "generator:source"))) {
                type = StructureType.TOWER;
                subType = "wind_turbine";
                isArea = !"node".equals(objType);
            }
        }

        if (type == null && !"node".equals(objType)) {
            String golf = getTag(tags, "golf");
            if (golf != null) {
                switch (golf) {
                    case "bunker" -> {
                        type = StructureType.SAND;
                        subType = "bunker";
                        isArea = true;
                    }
                    case "green", "fairway", "tee" -> {
                        type = StructureType.PARK;
                        subType = "pitch";
                        isArea = true;
                    }
                    default -> {}
                }
            }
        }

        if (type == null && !"node".equals(objType)) {
            String leisure =
                getTag(tags, "leisure");
            if (leisure != null) {
                switch (leisure) {
                    case "park", "playground",
                         "dog_park",
                         "recreation_ground" -> {
                        type = StructureType.PARK;
                        subType = leisure;
                        isArea = true;
                    }
                    case "pitch", "golf_course", "track" -> {
                        type = StructureType.PARK;
                        subType = "pitch";
                        isArea = true;
                    }
                    case "garden" -> {
                        type = StructureType.GARDEN;
                        subType = "garden";
                        isArea = true;
                    }
                    case "swimming_pool", "ice_rink" -> {
                        type = StructureType.POOL;
                        subType = leisure;
                        isArea = true;
                    }
                    default -> {
                        // nature_reserve and unknown leisure zones leave natural terrain intact
                    }
                }
            }
        }

        if (type == null) {
            String amenity =
                getTag(tags, "amenity");
            if ("fountain".equals(amenity)) {
                type = StructureType.TOWER;
                subType = "fountain";
                isArea = !"node".equals(objType);
            } else if (amenity != null && !"node".equals(objType)) {
                switch (amenity) {
                    case "parking" -> {
                        type = StructureType.PARKING;
                        subType = "parking";
                        isArea = true;
                    }
                    case "marketplace" -> {
                        type = StructureType.PARK;
                        subType = "marketplace";
                        isArea = true;
                    }
                    case "grave_yard" -> {
                        type = StructureType.MEADOW;
                        subType = "grave_yard";
                        isArea = true;
                    }
                    default -> { /* unhandled amenity value */ }
                }
            }
        }

        // Type-3 standalone historic & artwork landmarks (statues, obelisks,
        // monuments, city gates, wayside crosses) when not already a BUILDING.
        if (type == null) {
            String historic = getTag(tags, "historic");
            String artwork = "artwork".equals(getTag(tags, "tourism"))
                ? getTag(tags, "artwork_type") : null;
            if (historic != null) {
                String memType = getTag(tags, "memorial");
                switch (historic) {
                    case "city_gate", "arch" -> {
                        type = StructureType.TOWER;
                        subType = "city_gate";
                        isArea = !"node".equals(objType);
                    }
                    case "wayside_cross" -> {
                        type = StructureType.TOWER;
                        subType = "wayside_cross";
                        isArea = false;
                    }
                    case "monument" -> {
                        type = StructureType.TOWER;
                        subType = "obelisk".equals(memType) ? "obelisk"
                            : ("statue".equals(memType) ? "statue" : "monument");
                        isArea = !"node".equals(objType);
                    }
                    case "memorial" -> {
                        if (!"plaque".equals(memType)
                                && !"stolperstein".equals(memType)
                                && !"blue_plaque".equals(memType)
                                && !"bench".equals(memType)) {
                            type = StructureType.TOWER;
                            subType = "statue".equals(memType) || "bust".equals(memType) ? "statue"
                                : ("obelisk".equals(memType) || "column".equals(memType) ? "obelisk" : "memorial");
                            isArea = !"node".equals(objType);
                        }
                    }
                    default -> {}
                }
            } else if (artwork != null) {
                switch (artwork) {
                    case "statue", "sculpture", "bust" -> {
                        type = StructureType.TOWER;
                        subType = "statue";
                        isArea = !"node".equals(objType);
                    }
                    case "obelisk" -> {
                        type = StructureType.TOWER;
                        subType = "obelisk";
                        isArea = !"node".equals(objType);
                    }
                    default -> {}
                }
            }
        }

        // Where a bridge really stands: a node or a small area (Southwark
        // Bridge, London Bridge and Tower Bridge are mapped like this).
        if (type == null || type == StructureType.PIER) {
            String support = getTag(tags, "bridge:support");
            if (support != null && !"no".equals(support)) {
                type = StructureType.PIER;
                subType = OsmBridgeBuilder.SUPPORT;
                isArea = false;
            }
        }

        Map<String, String> rawTagMap = null;
        if ("node".equals(objType)) {
            rawTagMap = extractRawTags(tags);
            OsmBlockMappingRegistry.NodePrefabRule prefab =
                OsmBlockMappingRegistry.resolveNodePrefab(rawTagMap);
            // Power nodes have their own renderer (0D tower / transformer); the flat single
            // block node prefab must not swallow them.
            boolean keepsOwnPowerRender = type == StructureType.TRANSFORMER
                || type == StructureType.SUBSTATION
                || type == StructureType.PYLON;
            if (prefab != null && !keepsOwnPowerRender) {
                type = StructureType.NODE_FEATURE;
                subType = prefab.subType();
                isArea = false;
                tunnel = false;
            }
        }

        if (type == null) return null;
        if (rawTagMap == null) {
            rawTagMap = extractRawTags(tags);
        }

        // ── GEOMETRY ──────────────────────────────
        List<OsmNode> nodeList = new ArrayList<>();
        if ("node".equals(objType)) {
            if (obj.has("lat") && obj.has("lon"))
                nodeList.add(new OsmNode(
                    obj.get("lat").getAsDouble(),
                    obj.get("lon").getAsDouble(),
                    osmId));
        } else if (obj.has("geometry")) {
            JsonArray geom =
                obj.getAsJsonArray("geometry");
            JsonArray nodeRefs = obj.has("nodes")
                && obj.get("nodes").isJsonArray()
                ? obj.getAsJsonArray("nodes") : null;
            for (int i = 0; i < geom.size(); i++) {
                JsonObject g =
                    geom.get(i).getAsJsonObject();
                if (g.has("lat") && g.has("lon")) {
                    long refNodeId = (nodeRefs != null && i < nodeRefs.size())
                        ? nodeRefs.get(i).getAsLong() : 0L;
                    nodeList.add(new OsmNode(
                        g.get("lat").getAsDouble(),
                        g.get("lon").getAsDouble(),
                        refNodeId));
                }
            }
        } else if (obj.has("members")) {
            if (!isArea) {
                // Bridges/roads represented as relations contain several way
                // segments. Join connected members instead of drawing an
                // artificial line between unrelated member endpoints.
                nodeList.addAll(joinLinearRelationMembers(obj));
            } else {
                List<List<OsmNode>> outerRings = extractJoinedRelationRings(obj, false);
                if (!outerRings.isEmpty()) {
                    List<OsmNode> bestOuter = outerRings.get(0);
                    for (List<OsmNode> cand : outerRings) {
                        if (cand.size() > bestOuter.size()) bestOuter = cand;
                    }
                    nodeList.addAll(bestOuter);
                }
            }
        }

        List<OsmNode[]> innerRings = new ArrayList<>();
        if (obj.has("members")) {
            for (List<OsmNode> ring : extractJoinedRelationRings(obj, true)) {
                if (ring.size() >= 3) {
                    innerRings.add(ring.toArray(new OsmNode[0]));
                }
            }
        }

        if (nodeList.isEmpty()) return null;
        if ((type == StructureType.BIOME_AREA || "beach".equals(subType))
                && "way".equals(getTag(obj, "type"))
                && (nodeList.size() < 4 || !sameNode(nodeList.get(0),
                        nodeList.get(nodeList.size() - 1)))) return null;

        // Closed man_made=bridge areas (761604461) are a deck
        // footprint, not a loop to walk. Collapse to the long-axis
        // centerline so length + heading come from the way nodes.
        double areaWidth = 0;
        OsmNode[] outlineRing = null;
        // A roundabout or a ring-shaped walkway on a bridge is a closed
        // line as well, but no area.
        if (type == StructureType.BRIDGE
                && nodeList.size() >= 4
                && ("bridge".equals(subType)
                    || "yes".equals(getTag(tags, "area")))) {
            OsmNode first = nodeList.get(0);
            OsmNode last = nodeList.get(
                nodeList.size() - 1);
            if (sameNode(first, last)) {
                double[] metrics = new double[2];
                OsmNode[] cl = centerlineFromRing(
                    nodeList.toArray(new OsmNode[0]),
                    metrics);
                if (cl != null && cl.length >= 2) {
                    LOGGER.info("BRIDGE AREA: {} '{}' "
                        + "ring {} verts -> {}m x {}m "
                        + "centerline structure={}",
                        osmId,
                        getTag(tags, "name") != null
                            ? getTag(tags, "name") : "?",
                        nodeList.size(),
                        (int) Math.round(metrics[0]),
                        (int) Math.round(metrics[1]),
                        bridgeStructure);
                    outlineRing = nodeList.toArray(new OsmNode[0]);
                    nodeList = new ArrayList<>(
                        java.util.Arrays.asList(cl));
                    isArea = false;
                    areaWidth = metrics[1];
                }
            }
        }

        // Point features are valid with a single node.
        boolean pointFeature =
            type == StructureType.STREET_LAMP
            || type == StructureType.TREE
            || type == StructureType.TOWER
            || type == StructureType.PYLON
            || type == StructureType.TRANSFORMER
            || type == StructureType.NODE_FEATURE
            || OsmBridgeBuilder.SUPPORT.equals(subType);
        if (!pointFeature && nodeList.size() < 2)
            return null;

        // ── NUMERIC TAGS ──────────────────────────
        String material =
            getTag(tags, "building:material");
        if (material == null)
            material = getTag(tags, "material");
        String name     = getTag(tags, "name");
        String surfaceTag = getTag(tags, "surface");
        String roofShape  =
            getTag(tags, "roof:shape");
        String roofMat  =
            getTag(tags, "roof:material");

        int levels = 0;
        String levelsStr =
            getTag(tags, "building:levels");
        if (levelsStr != null) try {
            levels = Math.max(0,
                Integer.parseInt(levelsStr.trim()));
        } catch (NumberFormatException ignored) {}

        String heightStr = getTag(tags, "height");
        double height = parseDimensionMeters(heightStr);

        int lanes = 2;
        String lanesStr = getTag(tags, "lanes");
        if (lanesStr != null) try {
            lanes = Integer.parseInt(
                lanesStr.trim());
        } catch (NumberFormatException ignored) {}

        boolean oneWay = "yes".equals(
            getTag(tags, "oneway"));

        String minHStr =
            getTag(tags, "min_height");
        if (minHStr == null)
            minHStr = getTag(tags,
                "building:min_height");
        double minHeight = parseDimensionMeters(minHStr);
        if (minHeight == 0) {
            String minLStr = getTag(tags,
                "building:min_level");
            if (minLStr != null) try {
                minHeight = Integer.parseInt(
                    minLStr.trim())
                    * METRES_PER_FLOOR;
            } catch (
                    NumberFormatException ignored) {}
        }

        String roofHStr =
            getTag(tags, "roof:height");
        double roofHeight = parseDimensionMeters(roofHStr);

        if (type == StructureType.BUILDING || type == StructureType.BUILDING_PART) {
            height = normalizeBuildingHeightMeters(
                height, levels, roofHeight, subType, roofShape, heightStr);
        }

        double roofDir = 0;
        String roofDirStr =
            getTag(tags, "roof:direction");
        if (roofDirStr != null)
            roofDir =
                parseRoofDirection(roofDirStr);

        String colour =
            getTag(tags, "building:colour");
        if (colour == null)
            colour = getTag(tags, "colour");
        String roofColour =
            getTag(tags, "roof:colour");

        boolean subwayStairs =
            type == StructureType.FOOTWAY
            && OsmLayerRules.isSubwayStairs(
                subType, tunnelTag, coveredTag,
                locationTag, indoorTag, levelTag,
                layer);

        boolean effectiveTunnel =
            ((type == StructureType.ROAD
                || type == StructureType.FOOTWAY
                || type == StructureType.CYCLEWAY
                || type == StructureType.RAILWAY
                || type == StructureType.RUNWAY
                || type == StructureType.CANAL_TUNNEL)
                && tunnel)
            || subwayStairs;

        double approxLenM = 0.0;
        for (int ni = 0; ni < nodeList.size() - 1; ni++) {
            OsmNode a = nodeList.get(ni);
            OsmNode b = nodeList.get(ni + 1);
            double dLat = (b.lat - a.lat) * 111320.0;
            double dLon = (b.lon - a.lon) * 111320.0
                * Math.cos(Math.toRadians(
                    (a.lat + b.lat) * 0.5));
            approxLenM += Math.sqrt(
                dLat * dLat + dLon * dLon);
        }

        String undergroundLevelsStr =
            getTag(tags, "building:levels:underground");
        int rawExplicitLevels = 0;
        if (levelsStr != null) try {
            rawExplicitLevels = Integer.parseInt(
                levelsStr.trim());
        } catch (NumberFormatException ignored) {}

        OsmStructure parsed = new OsmStructure(type, subType, name,
            nodeList.toArray(new OsmNode[0]),
            isArea, osmId, material, levels, height,
            roofShape, roofMat, surfaceTag, lanes,
            oneWay, minHeight, roofHeight, roofDir,
            colour, roofColour, isPart, 0, layer,
            effectiveTunnel, isRailBridge, bridgeStructure,
            startYear, endYear);
        parsed.innerRings = innerRings.toArray(new OsmNode[0][]);
        parsed.osmElementType = (objType == null || objType.isBlank()) ? "way" : objType;
        parsed.rawTags = rawTagMap;
        parsed.studioLayerOverride = localPatch.hasTagOverride(parsed.osmId,"layer");
        parsed.levelTag = levelTag;
        parsed.inclineTag = inclineTag;
        parsed.escalator = isEscalator;
        parsed.handrailMode = handrailMode;
        parsed.indoorUpperLevel = type != StructureType.BRIDGE
            && type != StructureType.BUILDING
            && type != StructureType.BUILDING_PART
            && OsmLayerRules.isUpperIndoorLevel(
                subType, indoorTag, levelTag);
        if (type == StructureType.BUILDING
                || type == StructureType.BUILDING_PART) {
            parsed.underground = OsmLayerRules
                .isUndergroundBuilding(
                    subType, locationTag, tunnelTag,
                    indoorTag, levelTag,
                    rawExplicitLevels)
                || OsmLayerRules.isFullyUndergroundByLevelTags(
                    levelsStr, undergroundLevelsStr);
        } else if (type == StructureType.ROAD
                || type == StructureType.FOOTWAY
                || type == StructureType.CYCLEWAY
                || type == StructureType.RAILWAY
                || type == StructureType.RUNWAY
                || type == StructureType.CANAL_TUNNEL) {
            parsed.underground = effectiveTunnel
                || OsmLayerRules.isUndergroundLocation(
                    locationTag);
            parsed.buildingPassage = !parsed.underground
                && surfacePassage;
        } else if (type != StructureType.BRIDGE) {
            parsed.underground = OsmLayerRules
                .isUndergroundNonBuildingFeature(
                    tunnelTag, coveredTag, locationTag,
                    indoorTag, levelTag, layer)
                || (type == StructureType.PARKING
                    && "underground".equalsIgnoreCase(getTag(tags, "parking")))
                || "platform_edge".equals(subType);
            parsed.buildingPassage = !parsed.underground
                && surfacePassage;
        }
        parsed.tunnelShape = OsmLayerRules
            .resolveTunnelShape(
                type, subType, effectiveTunnel,
                parsed.buildingPassage,
                tunnelTag, tunnelStructureTag,
                coveredTag, locationTag,
                indoorTag, levelTag, layer,
                approxLenM);
        parsed.hasValidLayerContext =
            OsmLayerRules.hasValidWayLayerContext(
                type == StructureType.BRIDGE || hasBridgeTag,
                parsed.underground,
                parsed.buildingPassage,
                subType, locationTag, indoorTag);
        // Mappers' explicit width=* beats any per-highway-type guess.
        String widthStr = getTag(tags, "width");
        if (widthStr != null) try {
            parsed.explicitWidth = Double.parseDouble(
                widthStr.replaceAll("[^0-9.]", ""));
        } catch (NumberFormatException ignored) {}
        if (parsed.explicitWidth <= 0 && areaWidth > 0)
            parsed.explicitWidth = areaWidth;
        parsed.outlineRing = outlineRing;
        if (outlineRing != null) parsed.explicitWidth = areaWidth;
        return parsed;
    }

    // ── HELPERS ───────────────────────────────────────────────

    private static Map<String, String> extractRawTags(JsonObject tags) {
        if (tags == null || tags.size() == 0) return java.util.Collections.emptyMap();
        Map<String, String> out = new java.util.LinkedHashMap<>(tags.size());
        for (Map.Entry<String, JsonElement> e : tags.entrySet()) {
            JsonElement v = e.getValue();
            if (v != null && v.isJsonPrimitive()) {
                out.put(e.getKey().intern(), v.getAsString());
            }
        }
        return out.isEmpty()
            ? java.util.Collections.emptyMap()
            : java.util.Collections.unmodifiableMap(out);
    }

    private BridgeStructure resolveBridgeType(
            String bridgeTagValue,
            String bridgeStructureTag) {
        if (bridgeTagValue != null) {
            BridgeStructure p1 =
                BridgeStructure.fromBridgeTag(
                    bridgeTagValue);
            if (p1 != null) return p1;
        }
        if (bridgeStructureTag != null) {
            BridgeStructure p2 =
                BridgeStructure.fromStructureTag(
                    bridgeStructureTag);
            if (p2 != null) return p2;
        }
        return BridgeStructure.BEAM;
    }

    private static double parseRoofDirection(
            String s) {
        if (s == null || s.isEmpty()) return 0;
        s = s.trim().toUpperCase();
        return switch (s) {
            case "N"   -> 0;
            case "NNE" -> 22.5;
            case "NE"  -> 45;
            case "ENE" -> 67.5;
            case "E"   -> 90;
            case "ESE" -> 112.5;
            case "SE"  -> 135;
            case "SSE" -> 157.5;
            case "S"   -> 180;
            case "SSW" -> 202.5;
            case "SW"  -> 225;
            case "WSW" -> 247.5;
            case "W"   -> 270;
            case "WNW" -> 292.5;
            case "NW"  -> 315;
            case "NNW" -> 337.5;
            default -> {
                try {
                    yield Double.parseDouble(s);
                } catch (NumberFormatException e) {
                    yield 0;
                }
            }
        };
    }

    private static String epName(String url) {
        if (url.contains("kumi"))  return "kumi";
        if (url.contains("mail"))  return "mail.ru";
        return "de";
    }

private String getTag(JsonObject tags,
        String key) {
    if (tags.has(key)) {
        JsonElement e = tags.get(key);
        if (e.isJsonPrimitive())
            return e.getAsString();
    }
    return null;
}

    private String readResponse(
            HttpURLConnection conn)
            throws IOException {
        // Sniff gzip/zlib by magic bytes instead of trusting
        // Content-Encoding: the 2026-12-27 log showed Overpass
        // returning gzip bytes with the header stripped, which
        // surfaced as "MalformedJsonException ... column 8".
        return HttpBody.read(conn);
    }

    private void evictIfNeeded() {
        if (memCache.size() <= MEM_CACHE_MAX) return;
        memCache.entrySet().removeIf(
            e -> !e.getValue().valid);
        if (memCache.size() > MEM_CACHE_MAX) {
            int toRemove =
                memCache.size() - MEM_CACHE_MAX / 2;
            var iter =
                memCache.entrySet().iterator();
            while (iter.hasNext() && toRemove > 0) {
                iter.next();
                iter.remove();
                toRemove--;
            }
        }
    }

    private StructureTile loadDisk(long key) {
        try {
            Path file = diskDir.resolve(
                Long.toHexString(key) + ".json");
            if (!Files.exists(file)) return null;
            long age = System.currentTimeMillis()
                - Files.getLastModifiedTime(file)
                    .toMillis();
            if (age > DISK_TTL_MS) {
                Files.deleteIfExists(file);
                return null;
            }
            StructureTile st = parseResponse(
                Files.readString(file,
                    StandardCharsets.UTF_8));
            if (st.valid)
                LOGGER.info(
                    "[TerraStruct] OSM DISK "
                    + "[{},{}] features={}",
                    String.format("%.4f",
                        (key >> 32) * TILE_DEG),
                    String.format("%.4f",
                        ((int) key) * TILE_DEG),
                    st.structures.length);
            return st.valid ? st : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void saveDisk(long key, String json) {
        try {
            Files.writeString(
                diskDir.resolve(
                    Long.toHexString(key)
                    + ".json"),
                json,
                StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
    }

    public void shutdown() {
        dlPool.shutdown();
        try {
            if (!dlPool.awaitTermination(
                    3, TimeUnit.SECONDS))
                dlPool.shutdownNow();
        } catch (InterruptedException e) {
            dlPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
