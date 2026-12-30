package net.buildtheearth.terraplusplus.generator.osm;

/** Global grid for rooms; distance from the first mapped node for linear routes. */
final class UndergroundLighting {
    static boolean room(int x,int z,boolean station){
        int period=station?5:6;
        return Math.floorMod(x,period)==0 && Math.floorMod(z,period)==0;
    }
    static int period(UndergroundRoute.Kind kind,boolean steps){
        if(steps)return 4;
        return switch(kind){case RAIL->8; case WATER->10; case ROAD->6; default->5;};
    }
    static boolean fixture(UndergroundRoute.Kind kind,boolean steps,double along,double lateral,double radius){
        int interval=period(kind,steps);
        double row=kind==UndergroundRoute.Kind.ROAD && radius>=3?radius*.55:0;
        return Math.abs(lateral-row)<=.66 && Math.abs(Math.IEEEremainder(along,interval))<=.6;
    }
    // Conservative geometric estimate, not a light-engine reading.
    static boolean needsFill(int distance,int height){return 15-distance-(height-1)<6;}
}
