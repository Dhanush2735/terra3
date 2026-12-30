// ============================================================
// FILE: BuildingClass.java
//
// M2c: a church, a shed and an apartment block in the same cell
// do not share a build-year distribution, so they must not share
// a histogram either.
//
// Measured motivation: the Asian holdout mixes a 1412 temple with
// 2024 towers inside single cells. One distribution for both means
// either the temple is placed in 1998 or the towers in 1500.
//
// The classes are deliberately coarse — they are the categories
// that actually behave differently over time in OSM data, not a
// taxonomy. Everything unrecognised stays OTHER and falls back to
// the cell-wide distribution, so an unknown class never loses
// information it would have had before.
// ============================================================
package net.buildtheearth.terraplusplus.generator.historical;

public final class BuildingClass {

    private BuildingClass() {}

    public static final int OTHER       = 0;
    public static final int RESIDENTIAL = 1;
    public static final int RELIGIOUS   = 2;
    public static final int CIVIC       = 3;   // schools, hospitals, government, stations
    public static final int COMMERCIAL  = 4;   // shops, offices, hotels
    public static final int INDUSTRIAL  = 5;   // factories, warehouses, works
    public static final int COUNT       = 6;

    /** Map an OSM building=* subtype onto one of the classes above. */
    public static int of(String subType) {
        if (subType == null) return OTHER;
        String s = subType.toLowerCase().trim();
        if (s.isEmpty()) return OTHER;

        if (s.contains("church") || s.contains("chapel") || s.contains("cathedral")
                || s.contains("mosque") || s.contains("temple") || s.contains("synagogue")
                || s.contains("shrine") || s.contains("monastery") || s.contains("abbey")
                || s.contains("religious") || s.contains("pagoda") || s.contains("stupa"))
            return RELIGIOUS;

        if (s.contains("school") || s.contains("university") || s.contains("college")
                || s.contains("hospital") || s.contains("clinic") || s.contains("civic")
                || s.contains("government") || s.contains("townhall") || s.contains("courthouse")
                || s.contains("station") || s.contains("museum") || s.contains("library")
                || s.contains("fire_station") || s.contains("police"))
            return CIVIC;

        if (s.contains("retail") || s.contains("commercial") || s.contains("office")
                || s.contains("shop") || s.contains("supermarket") || s.contains("hotel")
                || s.contains("kiosk") || s.contains("mall"))
            return COMMERCIAL;

        if (s.contains("industrial") || s.contains("factory") || s.contains("warehouse")
                || s.contains("works") || s.contains("manufacture"))
            return INDUSTRIAL;

        if (s.equals("yes") || s.equals("house") || s.equals("residential")
                || s.equals("apartments") || s.equals("detached") || s.equals("terrace")
                || s.equals("semidetached_house") || s.equals("bungalow") || s.equals("dormitory")
                || s.equals("houseboat") || s.equals("cabin") || s.equals("farm"))
            return RESIDENTIAL;

        return OTHER;
    }

    public static String name(int cls) {
        switch (cls) {
            case RESIDENTIAL: return "residential";
            case RELIGIOUS:   return "religious";
            case CIVIC:       return "civic";
            case COMMERCIAL:  return "commercial";
            case INDUSTRIAL:  return "industrial";
            default:          return "other";
        }
    }
}
