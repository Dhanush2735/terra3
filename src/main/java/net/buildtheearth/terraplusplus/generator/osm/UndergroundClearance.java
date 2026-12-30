package net.buildtheearth.terraplusplus.generator.osm;

/** Geometry policy for keeping underground route cores unobstructed. */
final class UndergroundClearance {
    static final double AREA_WALL_METRES = 1.0;
    private UndergroundClearance() {}

    static boolean insideCore(double distance, double radius) {
        return Double.isFinite(distance) && Double.isFinite(radius)
                && distance >= 0 && radius > 0 && distance <= radius;
    }

    static boolean insideAreaCore(boolean inside, double edgeDistance) {
        return inside && Double.isFinite(edgeDistance) && edgeDistance >= AREA_WALL_METRES;
    }

    static int archRoofDrop(double distance,double radius,int height,boolean arched) {
        if(!arched || height<4 || !Double.isFinite(distance) || !Double.isFinite(radius)
                || distance<0 || radius<=0 || distance<radius*0.78 || distance>radius)return 0;
        // Keep at least two clear blocks above the floor throughout the walkable core.
        return Math.min(height-3,distance>radius*0.92?2:1);
    }

    static boolean hasWalkableHeadroom(int floor,int roof) {
        return (long)roof-floor-1>=2;
    }

    static boolean opensSurfacePortal(boolean surfaceEndpoint,int roof,int surface) {
        return surfaceEndpoint && roof>=surface;
    }

    static int firstInteriorY(int floor) {
        return floor + 1;
    }

    static int lastInteriorY(int roof) {
        return roof - 1;
    }
}
