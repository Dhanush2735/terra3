package net.buildtheearth.terraplusplus.generator.osm;

public class UndergroundClearanceCheck {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("clearance check " + (checks + 1));
        checks++;
    }

    public static void main(String[] args) {
        check(UndergroundClearance.insideCore(0, 1.5));
        check(UndergroundClearance.insideCore(1.5, 1.5));
        check(!UndergroundClearance.insideCore(1.51, 1.5));
        check(!UndergroundClearance.insideCore(-0.1, 1.5));
        check(!UndergroundClearance.insideCore(Double.NaN, 1.5));
        check(!UndergroundClearance.insideCore(0, Double.POSITIVE_INFINITY));
        check(UndergroundClearance.insideAreaCore(true, 1.0));
        check(!UndergroundClearance.insideAreaCore(false, 4.0));
        check(!UndergroundClearance.insideAreaCore(true, 0.99));
        check(UndergroundClearance.archRoofDrop(0.7,1.0,4,true)==0);
        check(UndergroundClearance.archRoofDrop(0.8,1.0,4,true)==1);
        check(UndergroundClearance.archRoofDrop(0.95,1.0,4,true)==1);
        check(UndergroundClearance.archRoofDrop(0.95,1.0,5,true)==2);
        check(UndergroundClearance.archRoofDrop(1.1,1.0,4,true)==0);
        check(UndergroundClearance.archRoofDrop(0.95,1.0,3,true)==0);
        check(UndergroundClearance.hasWalkableHeadroom(52,55));
        check(!UndergroundClearance.hasWalkableHeadroom(52,54));
        check(!UndergroundClearance.hasWalkableHeadroom(53,55)); // flight tread needs two clear blocks above it
        check(UndergroundClearance.hasWalkableHeadroom(53,56));
        check(UndergroundClearance.opensSurfacePortal(true,278,278));
        check(UndergroundClearance.opensSurfacePortal(true,279,278));
        check(!UndergroundClearance.opensSurfacePortal(true,277,278));
        check(!UndergroundClearance.opensSurfacePortal(false,279,278));
        for(int height=4;height<=6;height++){
            for(double distance:new double[]{0.78,0.8,0.92,0.95,1.0}){
                int drop=UndergroundClearance.archRoofDrop(distance,1.0,height,true);
                check(height-drop-1>=2);
            }
        }
        check(UndergroundClearance.firstInteriorY(52) == 53);
        check(UndergroundClearance.lastInteriorY(56) == 55);
        System.out.println(checks + " route-core clearance checks passed");
    }
}
