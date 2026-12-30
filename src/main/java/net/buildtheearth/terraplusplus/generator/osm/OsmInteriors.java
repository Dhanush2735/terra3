package net.buildtheearth.terraplusplus.generator.osm;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Inferred building interiors, following the OpenStreetMap Carto symbol families.
 *
 * <p>Nothing here is surveyed: an OSM building outline says where the walls are, never where the
 * shelving is. The plan below is the cheapest believable arrangement for the use the TAGS imply -
 * aisles and checkouts for a supermarket, beds round a nurse station, seat rows facing a screen -
 * and it is deliberately coarse: one rect per shelving run, no attempts at exact till counts.
 *
 * <p>Every plan is anchored on the front door: the corridor is a straight run inward from the door
 * column, so a door always has somewhere to open onto, and furniture only fills the bands beside
 * that corridor. Columns that fall outside the real polygon never reach this code (the generator
 * only calls it for interior columns), so a plan may safely use the bounding box.
 */
final class OsmInteriors {

    private OsmInteriors() {}

    // furniture kinds; the height of each is in HEIGHT
    static final int NONE = 0;
    static final int SHELF = 1;       // supermarket shelving run
    static final int COUNTER = 2;     // till / reception / nurse station
    static final int BED = 3;         // hospital ward bed
    static final int SEAT = 4;        // cinema / theatre seat row
    static final int SCREEN = 5;      // cinema screen
    static final int RACK = 6;        // warehouse racking
    static final int PARTITION = 7;   // room wall (office / hotel / school / hospital)
    static final int DESK = 8;        // one desk or wardrobe per room
    static final int PEW = 9;         // worship pew row
    static final int ALTAR = 10;      // worship altar / mihrab
    static final int LANE = 11;       // fire station engine bay floor marking
    static final int BAY = 12;        // fire station bay divider
    /** A cleared cell: a doorway punched by the connectivity pass. Never furniture. */

    static final int[] HEIGHT = {0, 1, 1, 1, 1, 4, 2, 2, 1, 1, 1, 1, 1};

    /** Counters for the connectivity pass, printed by the generator under -Dterra.interior.stats. */
    static final java.util.concurrent.atomic.AtomicInteger
        CK_BUILDINGS = new java.util.concurrent.atomic.AtomicInteger(),
        CK_FLOORS = new java.util.concurrent.atomic.AtomicInteger(),
        CK_SPACES = new java.util.concurrent.atomic.AtomicInteger(),
        CK_PUNCHED = new java.util.concurrent.atomic.AtomicInteger(),
        CK_FAILED = new java.util.concurrent.atomic.AtomicInteger();

    // families
    static final int F_NONE = 0;
    static final int F_SUPERMARKET = 1;
    static final int F_HOSPITAL = 2;
    static final int F_CINEMA = 3;
    static final int F_WAREHOUSE = 4;
    static final int F_OFFICE = 5;
    static final int F_WORSHIP = 6;
    static final int F_FIRE = 7;
    static final int F_SHOP = 8;        // small shop: shelving on the walls, open floor
    static final int F_RESTAURANT = 9;
    private static final boolean DEBUG = Boolean.getBoolean("terra.interior.debug");  // cafe / restaurant: bar, tables, kitchen

    static final String[] FAMILY_NAME = {
        "none", "supermarket", "hospital", "cinema", "warehouse", "office", "worship", "fire_station",
        "shop", "restaurant"
    };

    /** x0, z0, x1, z1, floor, kind. Rectangles are inclusive in x and z. */
    static final class Plan {
        final int[] rects;
        /**
         * Cells cleared AFTER the layout was built: x0, z0, x1, z1, floor. These are the doorways
         * the connectivity pass punched so that no room is sealed off from the front door. They
         * are tested before {@link #rects}, so a doorway cut through a partition really is open.
         */
        final int[] opens;
        final int family;
        /** Which way pews / seating face: toward the altar or screen. */
        final net.minecraft.core.Direction focal;

        Plan(int[] rects, int[] opens, int family, net.minecraft.core.Direction focal) {
            this.rects = rects;
            this.opens = opens;
            this.family = family;
            this.focal = focal;
        }

        static final Plan EMPTY = new Plan(new int[0], new int[0], F_NONE,
            net.minecraft.core.Direction.NORTH);

        /** Furniture kind at a column on a floor, or NONE. */
        int kindAt(int x, int z, int floor) {
            for (int i = 0; i < opens.length; i += 5) {
                if (opens[i + 4] != floor) continue;
                if (x < opens[i] || x > opens[i + 2]) continue;
                if (z < opens[i + 1] || z > opens[i + 3]) continue;
                return NONE;
            }
            for (int i = 0; i < rects.length; i += 6) {
                if (rects[i + 4] != floor) continue;
                if (x < rects[i] || x > rects[i + 2]) continue;
                if (z < rects[i + 1] || z > rects[i + 3]) continue;
                return rects[i + 5];
            }
            return NONE;
        }
    }

    static BlockState blockFor(int kind, net.minecraft.core.Direction toward) {
        switch (kind) {
            case SHELF:     return Blocks.BARREL.defaultBlockState();
            case COUNTER:   return Blocks.SMOOTH_STONE_SLAB.defaultBlockState();
            case BED:       return Blocks.WHITE_WOOL.defaultBlockState();
            case SEAT:      return Blocks.RED_WOOL.defaultBlockState();
            case SCREEN:    return Blocks.BLACK_CONCRETE.defaultBlockState();
            case RACK:      return Blocks.SPRUCE_PLANKS.defaultBlockState();
            case PARTITION: return Blocks.LIGHT_GRAY_CONCRETE.defaultBlockState();
            case DESK:      return Blocks.OAK_SLAB.defaultBlockState();
            case PEW:       return Blocks.OAK_STAIRS.defaultBlockState()
                                .setValue(net.minecraft.world.level.block.StairBlock.FACING, toward);
            case ALTAR:     return Blocks.QUARTZ_BLOCK.defaultBlockState();
            case LANE:      return Blocks.RED_CARPET.defaultBlockState();
            case BAY:       return Blocks.IRON_BLOCK.defaultBlockState();
            default:        return null;
        }
    }

    /** Which Carto-style interior family the tags imply. */
    static int familyOf(Map<String, String> tags, String subType) {
        if (tags == null && subType == null) return F_NONE;
        String shop = tag(tags, "shop");
        String amenity = tag(tags, "amenity");
        String building = tag(tags, "building");
        String manMade = tag(tags, "man_made");
        String tourism = tag(tags, "tourism");
        String industrial = tag(tags, "industrial");
        String landuse = tag(tags, "landuse");
        String height = tag(tags, "building:levels");
        String st = subType == null ? "" : subType.toLowerCase(java.util.Locale.ROOT);

        if (amenity.equals("fire_station") || st.equals("fire_station")) return F_FIRE;
        if (amenity.equals("hospital") || amenity.equals("clinic") || amenity.equals("doctors")
                || amenity.equals("dentist") || amenity.equals("veterinary")
                || building.equals("hospital") || st.equals("hospital")) return F_HOSPITAL;
        if (amenity.equals("cinema") || amenity.equals("theatre") || amenity.equals("arts_centre")
                || building.equals("cinema") || building.equals("theatre")) return F_CINEMA;
        if (amenity.equals("place_of_worship") || building.equals("church")
                || building.equals("cathedral") || building.equals("chapel")
                || building.equals("mosque") || building.equals("synagogue")
                || building.equals("temple") || st.equals("church") || st.equals("place_of_worship"))
            return F_WORSHIP;
        if (amenity.equals("restaurant") || amenity.equals("cafe") || amenity.equals("bar")
                || amenity.equals("pub") || amenity.equals("fast_food") || amenity.equals("food_court")
                || amenity.equals("biergarten") || st.equals("restaurant") || st.equals("cafe"))
            return F_RESTAURANT;
        if (shop.equals("supermarket") || shop.equals("convenience") || shop.equals("department_store")
                || shop.equals("mall") || shop.equals("doityourself") || shop.equals("furniture")
                || building.equals("supermarket"))
            return F_SUPERMARKET;
        // building=retail on its own says "this is a shop", not "this is a supermarket": routing it
        // to the gondola grid gave a bakery, a bookshop and a supermarket the same interior, and it
        // is why 101 of 163 furnished buildings in one Munich square shared one layout.
        if (building.equals("retail") || st.equals("retail")) return F_SHOP;
        if (building.equals("warehouse") || building.equals("industrial") || building.equals("factory")
                || building.equals("hangar") || building.equals("manufacture")
                || manMade.equals("warehouse") || industrial.length() > 0
                || landuse.equals("industrial") || st.equals("warehouse") || st.equals("industrial"))
            return F_WAREHOUSE;
        if (building.equals("office") || building.equals("hotel") || building.equals("school")
                || building.equals("university") || building.equals("college")
                || building.equals("dormitory") || building.equals("government")
                || building.equals("public") || building.equals("commercial")
                || tourism.equals("hotel") || tourism.equals("hostel")
                || tourism.equals("guest_house") || amenity.equals("school")
                || amenity.equals("university") || amenity.equals("college")
                || amenity.equals("library") || st.equals("office") || st.equals("hotel")
                || st.equals("school")) return F_OFFICE;
        // Any other shop is a small shop: it gets wall shelving and a till rather than the
        // supermarket gondola grid, because it has no trolley aisles to serve.
        if (!shop.isEmpty() || !st.equals("") && st.startsWith("shop")) return F_SHOP;
        return F_NONE;
    }

    private static String tag(Map<String, String> tags, String key) {
        if (tags == null) return "";
        String v = tags.get(key);
        return v == null ? "" : v.toLowerCase(java.util.Locale.ROOT).trim();
    }

    /**
     * Builds the plan for one building.
     *
     * @param minX  footprint bounding box in block coordinates (inclusive)
     * @param levels number of storeys; furniture is repeated on each floor that has height
     * @param doorX front door column, or {@link Integer#MIN_VALUE} when the building has none
     */
    static Plan build(int family, int minX, int minZ, int maxX, int maxZ,
            int levels, int doorX, int doorZ, double[] ringX, double[] ringZ) {
        if (family == F_NONE) return Plan.EMPTY;
        int w = maxX - minX + 1;
        int d = maxZ - minZ + 1;
        if (w < 5 || d < 5) return Plan.EMPTY;   // too small to furnish believably
        boolean longX = w >= d;
        int len = longX ? w : d;
        int cross = longX ? d : w;

        List<int[]> r = new ArrayList<>();

        // Bands come from the OUTLINE, not the bounding box: an L-shaped building's bbox edge is
        // usually outside the walls, so a run laid along it is clipped away entirely (measured on
        // the real fire station: clipping to the polygon removed all 2,890 of its furniture
        // blocks). Sample the outline's own span along the long axis and use the median span as
        // the building's real cross-axis range.
        if (ringX != null && ringX.length >= 3) {
            int[] los = new int[96], his = new int[96];
            int nSpan = 0;
            int from = longX ? minX + 1 : minZ + 1;
            int to = longX ? maxX - 1 : maxZ - 1;
            for (int l = from; l <= to && nSpan < los.length; l++) {
                double[] sp = longX
                    ? spanAt(l + 0.5, minZ, maxZ, ringX, ringZ)
                    : spanAtZ(l + 0.5, minX, maxX, ringX, ringZ);
                if (sp == null) continue;
                los[nSpan] = (int) Math.ceil(sp[0] - 0.5);
                his[nSpan] = (int) Math.floor(sp[1] - 0.5);
                nSpan++;
            }
            if (nSpan >= 2) {
                java.util.Arrays.sort(los, 0, nSpan);
                java.util.Arrays.sort(his, 0, nSpan);
                // WIDEST span, not the median one. The median is the typical arm of an L, and a band
                // placed there leaves the other arm - and the engine bays along it - outside the
                // outline, where the clip deletes them: the fire station went from 830 lane markings
                // to none. The widest span is where the building actually is.
                int pLo = los[0], pHi = his[nSpan - 1];
                if (pHi - pLo >= 4) {
                    if (longX) { minZ = Math.max(minZ, pLo); maxZ = Math.min(maxZ, pHi); }
                    else       { minX = Math.max(minX, pLo); maxX = Math.min(maxX, pHi); }
                }
            }
        }
        int w2 = maxX - minX + 1, d2 = maxZ - minZ + 1;
        if (w2 < 5 || d2 < 5) return Plan.EMPTY;
        longX = w2 >= d2;
        cross = longX ? d2 : w2;

        // The corridor: a 2 block run inward from the door, along the long axis, held clear.
        int crossDoor = longX ? (doorZ == Integer.MIN_VALUE ? (minZ + maxZ) / 2 : doorZ)
                              : (doorX == Integer.MIN_VALUE ? (minX + maxX) / 2 : doorX);
        int corrHalf = cross >= 9 ? 1 : 0;
        int cMin = (longX ? minZ : minX) + 1;
        int cMax = (longX ? maxZ : maxX) - 1;
        // Keep the corridor near the door, but never so near the edge that one side of the
        // building has no room for furniture: on the real Hyderabad fire station the door sat on
        // the bbox edge, the corridor was clamped there and the bay lane had nowhere to go.
        int minBand = 3;
        int hiBound = Math.max(cMin + minBand, cMax - minBand - 2 * corrHalf);
        int cLo = clamp(crossDoor - corrHalf, cMin + minBand, hiBound);
        int cHi = Math.min(cLo + 2 * corrHalf, cMax - minBand);

        // bands usable for furniture, one block of walking space either side of the corridor
        int bandA0 = cMin;
        int bandA1 = cLo - 1;
        int bandB0 = cHi + 1;
        int bandB1 = cMax;
        int inA0 = (longX ? minX : minZ) + 1;
        int inA1 = (longX ? maxX : maxZ) - 1;

        int floors = Math.max(1, levels);
        if (DEBUG) System.err.println("IBAND " + (longX ? "longX" : "longZ")
            + " in " + inA0 + ".." + inA1 + "  A " + bandA0 + ".." + bandA1
            + "  B " + bandB0 + ".." + bandB1 + "  corridor " + cLo + ".." + cHi
            + "  cross " + cMin + ".." + cMax);
        net.minecraft.core.Direction focal = focalFor(longX, family, doorX, doorZ, inA0, inA1,
            minX, minZ, maxX, maxZ);
        {
            for (int f = 0; f < floors; f++) {
            // FLOOR PROGRAMMING. A shop floor, an engine bay, a cinema screen or a warehouse rack
            // grid belongs on the ground floor, and repeating it on every storey was the most
            // obviously wrong thing about the old interiors: a cinema had seating upstairs and a
            // fire station had engine bays upstairs. Above the ground floor these buildings are
            // offices, stockrooms and staff rooms - which is what they are in reality.
            boolean ground = f == 0;
            switch (family) {
                case F_SUPERMARKET:
                    if (ground) supermarket(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, doorX, doorZ, minX, minZ, maxX, maxZ);
                    else rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 5, DESK);
                    break;
                case F_SHOP:
                    if (ground) shop(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f);
                    else rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 5, DESK);
                    break;
                case F_RESTAURANT:
                    if (ground) restaurant(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f);
                    else rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 5, DESK);
                    break;
                case F_HOSPITAL:
                    rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 4, BED);
                    if (ground) nurseStation(r, longX, inA0, inA1, cLo, cHi, f, 4);
                    break;
                case F_CINEMA:
                    if (ground) cinema(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, doorX, doorZ, minX, minZ, maxX, maxZ);
                    else rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 5, DESK);
                    break;
                case F_WAREHOUSE:
                    if (ground) warehouse(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f);
                    else rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 6, RACK);
                    break;
                case F_OFFICE:
                    rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 5, DESK);
                    break;
                case F_WORSHIP:
                    // the ground floor is the nave; above it is a gallery, left open
                    if (ground) worship(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, doorX, doorZ, minX, minZ, maxX, maxZ);
                    break;
                case F_FIRE:
                    if (ground) fireStation(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f);
                    else rooms(r, longX, inA0, inA1, bandA0, bandA1, bandB0, bandB1, f, 5, DESK);
                    break;
                default:
                    break;
            }
            }
        }
        if (ringX != null && ringX.length >= 3) {
            // Clipping is only applied when the outline agrees with the plan. For some real
            // outlines (the Hyderabad fire station is one) the polygon spans almost none of the
            // planned rows and clipping wiped the whole interior, which is worse than furniture
            // that is planned in a bbox corner and never placed - the generator only ever asks the
            // plan about interior columns, so an unclipped plan cannot put a block outside a wall.
            long before = 0, after = 0;
            for (int[] q : r) before += (long) (q[2] - q[0] + 1) * (q[3] - q[1] + 1);
            List<int[]> copy = new ArrayList<>(r);
            clipToOutline(r, ringX, ringZ);
            for (int[] q : r) after += (long) (q[2] - q[0] + 1) * (q[3] - q[1] + 1);
            if (after * 4 < before) {
                r.clear();
                r.addAll(copy);
            }
        }
        if (r.isEmpty()) return Plan.EMPTY;
        int[] rects = toArray(r);
        // Every room must have a doorway. Layouts are laid out band by band and the doorway cell
        // is left open at plan time, but clipping to a real (L- or T-shaped) outline, a band that
        // is only one cell deep, or two partitions meeting at a corner can still seal a space.
        // Measured on the Munich square that was 5 buildings in 182. This pass finds every space
        // that the front door cannot reach and punches the cheapest one block doorway into it.
        int[] opens = connect(rects, minX, minZ, maxX, maxZ, floors, ringX, ringZ);
        CK_BUILDINGS.incrementAndGet();
        return new Plan(rects, opens, family, focal);
    }

    /**
     * Clip every planned rectangle to the mapped outline.
     *
     * <p>The layout is laid out in the building's bounding box, because that is what a corridor
     * axis and a shelving pitch need. A bounding box is not a building: an L-shaped outline (the
     * Hyderabad fire station is one) leaves runs of furniture planned for corners that are outside
     * the walls. Nothing was ever PLACED there - the generator only calls the plan for interior
     * columns - but the plan then described more furniture than the building can hold, and the
     * corridor could be planned along a bbox edge that is not inside the polygon at all.
     *
     * <p>Each rectangle is split into one-block rows and each row intersected with the polygon's
     * span at that row; consecutive rows with the same span are merged back into one rectangle.
     */
    private static void clipToOutline(List<int[]> r, double[] ringX, double[] ringZ) {
        List<int[]> out = new ArrayList<>();
        for (int[] q : r) {
            int x0 = q[0], z0 = q[1], x1 = q[2], z1 = q[3], floor = q[4], kind = q[5];
            int mark = out.size();
            int runLo = Integer.MIN_VALUE, runHi = Integer.MIN_VALUE, runX0 = 0, runX1 = 0;
            for (int x = x0; x <= x1 + 1; x++) {
                int lo = Integer.MIN_VALUE, hi = Integer.MIN_VALUE;
                if (x <= x1) {
                    double[] span = spanAt(x + 0.5, z0, z1, ringX, ringZ);
                    if (span != null) { lo = (int) Math.ceil(span[0] - 0.5); hi = (int) Math.floor(span[1] - 0.5); }
                }
                boolean same = lo != Integer.MIN_VALUE && lo == runLo && hi == runHi;
                if (same) { runX1 = x; continue; }
                if (runLo != Integer.MIN_VALUE && runLo <= runHi)
                    add(out, runX0, runX1, runLo, runHi, floor, kind);
                if (lo != Integer.MIN_VALUE && lo <= hi) {
                    runLo = lo; runHi = hi; runX0 = x; runX1 = x;
                } else { runLo = Integer.MIN_VALUE; runHi = Integer.MIN_VALUE; }
            }
            // A rectangle the outline barely covers is kept WHOLE rather than trimmed to nothing:
            // an engine-bay lane or a divider runs across an L-shaped building, and clipping it to
            // the arm it happens to cross deleted all 830 lane markings the fire station had. The
            // furniture is only ever placed on interior columns, so a rectangle that reaches past the
            // wall cannot put a block outside it - it can only describe more than is built.
            long was = (long) (x1 - x0 + 1) * (z1 - z0 + 1), now = 0;
            for (int k = mark; k < out.size(); k++) {
                int[] e = out.get(k);
                now += (long) (e[2] - e[0] + 1) * (e[3] - e[1] + 1);
            }
            if (now * 5 < was * 2) {
                while (out.size() > mark) out.remove(out.size() - 1);
                out.add(new int[]{x0, z0, x1, z1, floor, kind});
            }
        }
        r.clear();
        r.addAll(out);
    }

    /** The inside span along x at a given z, the mirror of {@link #spanAt}. */
    private static double[] spanAtZ(double z, int x0, int x1, double[] ringX, double[] ringZ) {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        int n = ringX.length;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            double ax = ringX[i], az = ringZ[i], bx = ringX[j], bz = ringZ[j];
            if ((az <= z && bz > z) || (bz <= z && az > z)) {
                double t = (z - az) / (bz - az);
                double x = ax + t * (bx - ax);
                lo = Math.min(lo, x); hi = Math.max(hi, x);
            }
        }
        if (lo > hi) return null;
        double a = Math.max(lo, x0), b = Math.min(hi, x1);
        return a <= b ? new double[]{a, b} : null;
    }

    /** The inside span of the polygon along z at a given x, or null when that column misses it. */
    private static double[] spanAt(double x, int z0, int z1, double[] ringX, double[] ringZ) {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        int n = ringX.length;
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            double ax = ringX[i], az = ringZ[i], bx = ringX[j], bz = ringZ[j];
            if ((ax <= x && bx > x) || (bx <= x && ax > x)) {
                double t = (x - ax) / (bx - ax);
                double z = az + t * (bz - az);
                lo = Math.min(lo, z); hi = Math.max(hi, z);
            }
        }
        if (lo > hi) return null;
        double a = Math.max(lo, z0), b = Math.min(hi, z1);
        return a <= b ? new double[]{a, b} : null;
    }

    /**
     * The direction seating looks: away from the door, toward the far end of the long axis.
     * Pews and cinema seats are placed on this side so the altar or screen really is in front.
     */
    private static net.minecraft.core.Direction focalFor(boolean longX, int family,
            int doorX, int doorZ, int inA0, int inA1, int minX, int minZ, int maxX, int maxZ) {
        int doorL = doorLongCoord(longX, inA0, inA1, doorX, doorZ, minX, minZ, maxX, maxZ);
        boolean altarAtStart = doorL > (inA0 + inA1) / 2;
        if (longX) {
            return altarAtStart ? net.minecraft.core.Direction.WEST : net.minecraft.core.Direction.EAST;
        }
        return altarAtStart ? net.minecraft.core.Direction.NORTH : net.minecraft.core.Direction.SOUTH;
    }

    private static int[] toArray(List<int[]> r) {
        int[] out = new int[r.size() * 6];
        int i = 0;
        for (int[] q : r) {
            System.arraycopy(q, 0, out, i, 6);
            i += 6;
        }
        return out;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** Adds an inclusive rect; degrades to nothing if it is empty. */
    private static void add(List<int[]> r, int a0, int a1, int b0, int b1, int floor, int kind) {
        if (a1 < a0 || b1 < b0) return;
        if (r.size() >= 400) return;
        r.add(new int[]{a0, b0, a1, b1, floor, kind});
    }

    /** Wraps a rect given in (long, cross) space into world (x, z). */
    private static void addLC(List<int[]> r, boolean longX, int l0, int l1, int c0, int c1,
            int floor, int kind) {
        if (longX) add(r, l0, l1, c0, c1, floor, kind);
        else       add(r, c0, c1, l0, l1, floor, kind);
    }

    // ---- families -------------------------------------------------------

    /** Corridor extent on the cross axis, held clear of furniture by every family. */
    private static int keepLo = Integer.MIN_VALUE;
    private static int keepHi = Integer.MIN_VALUE;

    private static void supermarket(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f,
            int doorX, int doorZ, int minX, int minZ, int maxX, int maxZ) {
        // shelving runs parallel to the long axis, one block of goods with a 2 block aisle
        for (int c = a0; c <= a1; c += 3) addLC(r, longX, inA0, inA1 - 2, c, c, f, SHELF);
        for (int c = b0; c <= b1; c += 3) addLC(r, longX, inA0, inA1 - 2, c, c, f, SHELF);
        // Tills across the door end, over the full width: only eight tills in a 100 building
        // square came out when they were restricted to the narrow bands beside the corridor.
        int tillEnd = doorLongCoord(longX, inA0, inA1, doorX, doorZ, minX, minZ, maxX, maxZ);
        boolean atStart = tillEnd <= (inA0 + inA1) / 2;
        int base = atStart ? inA0 + 1 : inA1 - 2;
        int cLoAll = (longX ? minZ : minX) + 1;
        int cHiAll = (longX ? maxZ : maxX) - 1;
        for (int c = cLoAll; c <= cHiAll; c += 3) {
            if (c >= keepLo && c <= keepHi) continue;      // the corridor stays clear
            addLC(r, longX, base, base + 1, c, c, f, COUNTER);
        }
    }

    private static void cinema(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f,
            int doorX, int doorZ, int minX, int minZ, int maxX, int maxZ) {
        // screen at the end away from the door, seats in rows facing it
        int doorL = doorLongCoord(longX, inA0, inA1, doorX, doorZ, minX, minZ, maxX, maxZ);
        boolean screenAtStart = doorL > (inA0 + inA1) / 2;
        int screenL = screenAtStart ? inA0 : inA1;
        for (int k = 0; k <= 2; k++) {
            int l = screenAtStart ? screenL + k : screenL - k;
            addLC(r, longX, l, l, a0, a1, f, SCREEN);
            addLC(r, longX, l, l, b0, b1, f, SCREEN);
        }
        int seatsFrom = screenAtStart ? inA0 + 4 : inA1 - 4;
        int seatsTo = screenAtStart ? inA1 - 1 : inA0 + 1;
        int step = seatsFrom <= seatsTo ? 2 : -2;
        for (int l = seatsFrom; step > 0 ? l <= seatsTo : l >= seatsTo; l += step) {
            for (int c = a0; c <= a1; c += 2) addLC(r, longX, l, l, c, c, f, SEAT);
            for (int c = b0; c <= b1; c += 2) addLC(r, longX, l, l, c, c, f, SEAT);
        }
    }

    private static void warehouse(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f) {
        // Racking runs along the long axis, three blocks shorter than the building so there is a
        // clear loading strip at the far end. Both bands get racking: restricting the second band
        // to wide buildings left the one real mapped warehouse with 26 rack blocks.
        for (int c = a0; c <= a1; c += 4) addLC(r, longX, inA0, inA1 - 3, c, c, f, RACK);
        for (int c = b0; c <= b1; c += 4) addLC(r, longX, inA0, inA1 - 3, c, c, f, RACK);
    }

    /**
     * Cellular floor: rooms along the long axis on BOTH sides of the corridor, each with a doorway
     * onto it.
     *
     * <p>The old version ran every partition the full depth of the band, so each "room" was a sealed
     * box: nothing could be reached from the front door. The doorway is the cell next to the
     * corridor - the innermost cell of the band - which keeps every room on the circulation spine.
     *
     * <p>Sizes are from published practice, at 1 block = 1 m: an office workplace wants about 10 m²
     * with a corridor of at least 1.2 m, a single patient room 10-16 m² with a 1.25 m clear door for
     * a bed. A 4-5 m deep band crossed every 4-5 blocks gives 16-25 m² rooms; the door is one block
     * because a two block opening would erase the one block thick partition it sits in.
     */
    /**
     * Small shop (bakery, clothes, books): shelving on the walls, open floor in the middle, a till
     * inside the door. No gondola grid - a 150 m² shop has no trolley aisles - and no rooms, because
     * a shop floor is one space.
     */
    private static void shop(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f) {
        for (int l = inA0 + 1; l <= inA1 - 1; l += 2) {
            if (a1 >= a0) addLC(r, longX, l, l, a0, a0, f, SHELF);
            if (b1 >= b0) addLC(r, longX, l, l, b1, b1, f, SHELF);
        }
        int till = Math.min(inA1 - 1, inA0 + 2);
        int midA = (a0 + a1) / 2;
        addLC(r, longX, till, till, Math.max(a0, midA - 1), Math.min(a1, midA + 1), f, COUNTER);
    }

    /**
     * Cafe / restaurant: a bar along one wall, tables on a 3 block grid on the other side, and a
     * partition cutting a kitchen off the far end. A 3 block table pitch leaves 1.5-2 m of
     * circulation, which is what a dining room needs between tables for staff to move.
     */
    private static void restaurant(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f) {
        if (a1 >= a0) addLC(r, longX, inA0 + 1, inA1 - 2, a0, a0, f, COUNTER);
        for (int l = inA0 + 2; l <= inA1 - 3; l += 3) {
            if (b1 >= b0) {
                int mid = (b0 + b1) / 2;
                addLC(r, longX, l, l, mid, mid, f, COUNTER);
                addLC(r, longX, l + 1, l + 1, mid, mid, f, SEAT);
            }
        }
        int k = inA1 - 3;
        if (k > inA0 + 3 && a1 - a0 >= 3) addLC(r, longX, k, k, a0, a1 - 1, f, PARTITION);
    }

    private static void rooms(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f, int pitch, int furnish) {
        for (int l = inA0 + pitch; l <= inA1 - 2; l += pitch) {
            if (a1 - a0 >= 3) {
                // band A sits above the corridor: leave its innermost cell (a1) open as the doorway
                addLC(r, longX, l, l, a0, a1 - 1, f, PARTITION);
                int mid = (a0 + a1) / 2;
                addLC(r, longX, l + 1, l + 1, mid, mid, f, furnish);
                if (a1 - a0 >= 4) addLC(r, longX, l + 3, l + 3, mid, mid, f, furnish);
            }
            if (b1 - b0 >= 3) {
                // band B sits below the corridor: leave b0 open instead
                addLC(r, longX, l, l, b0 + 1, b1, f, PARTITION);
                int mid = (b0 + b1) / 2;
                addLC(r, longX, l + 1, l + 1, mid, mid, f, furnish);
                if (b1 - b0 >= 4) addLC(r, longX, l + 3, l + 3, mid, mid, f, furnish);
            }
        }
        // A band too shallow to hold a room still holds furniture: a 2 m deep strip cannot be
        // partitioned into rooms that anything could stand in, but leaving it bare turned whole
        // buildings into empty shells (154 furnished instead of 163 in one Munich square). These are
        // corridor-adjacent alcoves, not rooms: no partitions, just the props along the wall.
        for (int l = inA0 + 1; l <= inA1 - 1; l += 2) {
            if (a1 - a0 < 3 && a1 >= a0) addLC(r, longX, l, l, a1, a1, f, furnish);
            if (b1 - b0 < 3 && b1 >= b0) addLC(r, longX, l, l, b0, b0, f, furnish);
        }
    }

    private static void nurseStation(List<int[]> r, boolean longX, int inA0, int inA1,
            int cLo, int cHi, int f, int len) {
        int l0 = inA0 + 2;
        addLC(r, longX, l0, l0 + len, keepLo, keepHi, f, COUNTER);
    }

    private static void worship(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f,
            int doorX, int doorZ, int minX, int minZ, int maxX, int maxZ) {
        int doorL = doorLongCoord(longX, inA0, inA1, doorX, doorZ, minX, minZ, maxX, maxZ);
        boolean altarAtStart = doorL > (inA0 + inA1) / 2;
        int altarL = altarAtStart ? inA0 + 1 : inA1 - 1;
        addLC(r, longX, altarL, altarL, (a0 + b1) / 2 - 1, (a0 + b1) / 2 + 1, f, ALTAR);
        int from = altarAtStart ? inA0 + 4 : inA1 - 4;
        int to = altarAtStart ? inA1 - 1 : inA0 + 1;
        int step = from <= to ? 2 : -2;
        for (int l = from; step > 0 ? l <= to : l >= to; l += step) {
            if (a1 >= a0) addLC(r, longX, l, l, a0, a1, f, PEW);
            if (b1 >= b0) addLC(r, longX, l, l, b0, b1, f, PEW);
        }
    }

    private static void fireStation(List<int[]> r, boolean longX, int inA0, int inA1,
            int a0, int a1, int b0, int b1, int f) {
        // Engine bays: clear floor with a lane marking and a divider post line every 6 blocks.
        // The lane goes in first: the rect list is capped, so anything added last can be dropped.
        for (int lane = a0 + 1; lane <= Math.min(a0 + 3, a1); lane++)
            addLC(r, longX, inA0 + 1, inA1 - 1, lane, lane, f, LANE);
        for (int c = a0; c <= a1; c += 6) addLC(r, longX, inA0, inA1, c, c, f, BAY);
        for (int c = b0; c <= b1; c += 6) addLC(r, longX, inA0, inA1, c, c, f, BAY);
    }

    /** A partition line or an engine-bay divider: both are two blocks high and block a walker. */
    private static boolean wallKind(int kind) {
        // A bay divider is a painted kerb one block high: a truck drives over it, so it does not
        // separate two spaces. Only a real partition stops a walker.
        return kind == PARTITION;
    }

    /** kindAt over a raw rect list (the plan itself is not built yet when this runs). */
    private static int kindAtRects(int[] rects, int x, int z, int floor) {
        for (int i = 0; i < rects.length; i += 6) {
            if (rects[i + 4] != floor) continue;
            if (x < rects[i] || x > rects[i + 2]) continue;
            if (z < rects[i + 1] || z > rects[i + 3]) continue;
            return rects[i + 5];
        }
        return NONE;
    }

    /** Is a point inside the mapped outline? Ring coordinates are block-space doubles. */
    private static boolean inside(double px, double pz, double[] ringX, double[] ringZ) {
        boolean in = false;
        int n = ringX.length;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double zi = ringZ[i], zj = ringZ[j];
            if ((zi > pz) != (zj > pz)) {
                double xi = ringX[i], xj = ringX[j];
                if (px < xi + (pz - zi) / (zj - zi) * (xj - xi)) in = !in;
            }
        }
        return in;
    }

    /**
     * Connectivity pass: every interior space must be reachable from the front door.
     *
     * <p>Rooms are laid out band by band and each band leaves one cell of its partition line open
     * as the doorway, so the layout is connected by construction - except when it is not. Clipping
     * to a real outline can cut a band into two limbs that only touch outside the polygon; a band
     * one cell deep has no room for a doorway; two bands' partitions can meet in a corner and
     * close the last gap. Measured on the Munich square that left 5 buildings in 182 with a sealed
     * pocket - a room with no door, which is exactly the acceptance criterion that must be zero.
     *
     * <p>The pass floods the passable cells of each floor (outline, minus partitions and bay
     * dividers), keeps the space the front door opens into, and for every other space finds the
     * cheapest crossing - a 0-1 breadth first search where stepping into a partition costs one
     * punch and stepping into open floor is free - then punches those cells as one block wide
     * doorways, the same clear width the doors themselves use.
     */
    private static int[] connect(int[] rects, int minX, int minZ, int maxX, int maxZ,
            int floors, double[] ringX, double[] ringZ) {
        int w = maxX - minX + 1, d = maxZ - minZ + 1;
        if (w < 3 || d < 3) return new int[0];
        final int n = w * d;
        java.util.List<Integer> cut = new ArrayList<>();
        byte[] st = new byte[n];
        boolean[] inside = new boolean[n];
        boolean[] noCut = new boolean[n];
        for (int z = 0; z < d; z++) {
            for (int x = 0; x < w; x++) {
                inside[z * w + x] = ringX == null || ringX.length < 3
                    || inside(minX + x + 0.5, minZ + z + 0.5, ringX, ringZ);
            }
        }
        for (int z = 0; z < d; z++) {
            for (int x = 0; x < w; x++) {
                // A doorway may only be cut on a cell that has interior floor on all four sides.
                // A cell on the mapped wall line is a wall in the world, so punching there does
                // nothing and leaves the room sealed - which is how 7 hospital buildings still had
                // a sealed pocket after the first repair pass.
                noCut[z * w + x] = x == 0 || x == w - 1 || z == 0 || z == d - 1
                    || !inside[(z - 1) * w + x] || !inside[(z + 1) * w + x]
                    || !inside[z * w + x - 1] || !inside[z * w + x + 1];
            }
        }
        int[] comp = new int[n];
        int[] stack = new int[n];
        int[] dist = new int[n];
        int[] from = new int[n];
        for (int f = 0; f < floors; f++) {
            for (int z = 0; z < d; z++) {
                for (int x = 0; x < w; x++) {
                    int bx = minX + x, bz = minZ + z;
                    // The perimeter ring is the exterior wall, not floor: a walker cannot go round
                    // the outside of the building to reach a room.
                    if (bx == minX || bx == maxX || bz == minZ || bz == maxZ) {
                        st[z * w + x] = 0;
                        continue;
                    }
                    if (ringX != null && ringX.length >= 3
                            && !inside(bx + 0.5, bz + 0.5, ringX, ringZ)) {
                        st[z * w + x] = 0;
                        continue;
                    }
                    st[z * w + x] = (byte) (wallKind(kindAtRects(rects, bx, bz, f)) ? 2 : 1);
                }
            }
            CK_FLOORS.incrementAndGet();
            int spaces = floodFill(st, comp, stack, w, d, n);
            CK_SPACES.addAndGet(spaces);
            if (spaces <= 1) {
                if (DEBUG && CK_BUILDINGS.get() < 2)
                    System.err.println("PCON floor " + f + " spaces=1 (nothing to do)");
                continue;
            }
            int punchedHere = 0;
            for (int round = 0; round < 32 && spaces > 1; round++) {
                int main = largestGroup(comp, stack, n);
                if (main < 0) break;
                if (!punchNearestSealed(st, comp, main, dist, from, stack, w, d, n,
                        minX, minZ, f, cut, noCut)) {
                    break;                  // nothing within reach: report it, do not invent a path
                }
                punchedHere++;
                spaces = floodFill(st, comp, stack, w, d, n);
            }
            if (spaces > 1) {
                CK_FAILED.incrementAndGet();
                if (DEBUG) {
                    System.err.println("PCON RESIDUAL bbox=" + minX + "," + minZ + ".."
                        + maxX + "," + maxZ + " floor=" + f + " spaces-after=" + spaces
                        + " rounds=" + punchedHere);
                    for (int z = 0; z < d; z++) {
                        StringBuilder row = new StringBuilder("PCONR  ");
                        for (int x = 0; x < w; x++) {
                            int v = st[z * w + x];
                            row.append(v == 0 ? ' ' : v == 2 ? '#' : '.');
                        }
                        System.err.println(row);
                    }
                }
            }
        }
        if (cut.isEmpty()) return new int[0];
        int[] out = new int[cut.size()];
        for (int i = 0; i < out.length; i++) out[i] = cut.get(i);
        return out;
    }

    /** Counters of the last connectivity pass, for the stats hook. */
    static String connectReport() {
        return "PLANCHECK buildings=" + CK_BUILDINGS.get()
            + " floors=" + CK_FLOORS.get()
            + " spaces=" + CK_SPACES.get()
            + " doorways-punched=" + CK_PUNCHED.get()
            + " sealed-after=" + CK_FAILED.get();
    }

    /** Number of passable groups, and the group id of every cell (-1 when not passable). */
    private static int floodFill(byte[] st, int[] comp, int[] stack, int w, int d, int n) {
        java.util.Arrays.fill(comp, -1);
        int groups = 0;
        for (int i = 0; i < n; i++) {
            if (st[i] != 1 || comp[i] >= 0) continue;
            int gid = groups++;
            int sp = 0;
            stack[sp++] = i;
            comp[i] = gid;
            while (sp > 0) {
                int u = stack[--sp];
                int ux = u % w, uz = u / w;
                if (ux > 0 && st[u - 1] == 1 && comp[u - 1] < 0) { comp[u - 1] = gid; stack[sp++] = u - 1; }
                if (ux < w - 1 && st[u + 1] == 1 && comp[u + 1] < 0) { comp[u + 1] = gid; stack[sp++] = u + 1; }
                if (uz > 0 && st[u - w] == 1 && comp[u - w] < 0) { comp[u - w] = gid; stack[sp++] = u - w; }
                if (uz < d - 1 && st[u + w] == 1 && comp[u + w] < 0) { comp[u + w] = gid; stack[sp++] = u + w; }
                // A diagonal step is a real opening when the wall between the two cells is itself
                // diagonal: both cells that share a side with the pair are outside the mapped
                // outline. On a triangular plot (one Munich building is) the interior is a one
                // cell wide diagonal stair, and 4-neighbour flooding calls that two rooms.
                for (int dz = -1; dz <= 1; dz += 2) {
                    for (int dx = -1; dx <= 1; dx += 2) {
                        int sx = ux + dx, sz = uz + dz;
                        if (sx < 0 || sx >= w || sz < 0 || sz >= d) continue;
                        int diag = sz * w + sx;
                        if (st[diag] != 1 || comp[diag] >= 0) continue;
                        if (st[uz * w + sx] == 0 && st[sz * w + ux] == 0) {
                            comp[diag] = gid;
                            stack[sp++] = diag;
                        }
                    }
                }
            }
        }
        return groups;
    }

    /** The group with the most floor cells: the space the front door opens into. */
    private static int largestGroup(int[] comp, int[] stack, int n) {
        java.util.Arrays.fill(stack, 0);
        int groups = 0;
        for (int i = 0; i < n; i++) {
            int g = comp[i];
            if (g < 0) continue;
            stack[g]++;
            if (g + 1 > groups) groups = g + 1;
        }
        int maxG = -1, maxSize = 0;
        for (int g = 0; g < groups; g++) if (stack[g] > maxSize) { maxSize = stack[g]; maxG = g; }
        return maxG;
    }

    /**
     * Connect the nearest sealed space to the main one by punching the one block doorways on the
     * cheapest route: a 0-1 breadth first search where open floor costs nothing and a partition
     * cell costs one punch. Returns false when no space can be reached at all.
     */
    private static boolean punchNearestSealed(byte[] st, int[] comp, int main, int[] dist, int[] from,
            int[] stack, int w, int d, int n, int minX, int minZ, int f,
            java.util.List<Integer> cut, boolean[] noCut) {
        java.util.Arrays.fill(dist, Integer.MAX_VALUE);
        java.util.ArrayDeque<Integer> dq = new java.util.ArrayDeque<>();
        for (int i = 0; i < n; i++) {
            if (comp[i] == main) { dist[i] = 0; from[i] = -1; dq.add(i); }
        }
        while (!dq.isEmpty()) {
            int u = dq.pollFirst();
            int du = dist[u];
            int ux = u % w, uz = u / w;
            for (int k = 0; k < 4; k++) {
                int v;
                if (k == 0) { if (ux == 0) continue; v = u - 1; }
                else if (k == 1) { if (ux == w - 1) continue; v = u + 1; }
                else if (k == 2) { if (uz == 0) continue; v = u - w; }
                else { if (uz == d - 1) continue; v = u + w; }
                if (st[v] == 0) continue;                       // outside the outline: never crossed
                // A cut on a cell the outline touches may not appear in the world (the generator
                // puts the exterior wall there), so it costs three instead of one: the search only
                // takes it when there is no clean crossing anywhere in the building.
                int nd = du + (st[v] != 2 ? 0 : (noCut[v] ? 3 : 1));
                if (nd >= dist[v]) continue;
                dist[v] = nd;
                from[v] = u;
                if (st[v] == 2) dq.addLast(v); else dq.addFirst(v);
            }
        }
        int target = -1, best = Integer.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (comp[i] < 0 || comp[i] == main) continue;
            if (dist[i] < best) { best = dist[i]; target = i; }
        }
        if (target < 0 || best == Integer.MAX_VALUE) return false;
        for (int v = target; v >= 0; v = from[v]) {
            if (st[v] != 2) continue;
            int cx = minX + v % w, cz = minZ + v / w;
            boolean known = false;
            for (int i = 0; i < cut.size(); i += 5) {
                if (cut.get(i) == cx && cut.get(i + 1) == cz && cut.get(i + 4) == f) { known = true; break; }
            }
            if (!known) {
                cut.add(cx); cut.add(cz); cut.add(cx); cut.add(cz); cut.add(f);
                CK_PUNCHED.incrementAndGet();
            }
            st[v] = 1;                                     // the doorway is open for the next round
        }
        return true;
    }

    /** Long-axis coordinate of the door, used to decide which end of the building faces it. */
    private static int doorLongCoord(boolean longX, int inA0, int inA1,
            int doorX, int doorZ, int minX, int minZ, int maxX, int maxZ) {
        if (doorX == Integer.MIN_VALUE) return (inA0 + inA1) / 2;
        int v = longX ? doorX : doorZ;
        return clamp(v, inA0, inA1);
    }
}
