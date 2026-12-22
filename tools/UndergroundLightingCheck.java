package net.buildtheearth.terraplusplus.generator.osm;
import static net.buildtheearth.terraplusplus.generator.osm.UndergroundRoute.Kind.*;
public class UndergroundLightingCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        check(UndergroundLighting.room(-6,12,false));
        check(!UndergroundLighting.room(16,16,false));
        check(UndergroundLighting.room(15,-15,true));
        check(UndergroundLighting.room(18,12,false));
        check(UndergroundLighting.fixture(ROAD,false,12,2,3.5));
        check(!UndergroundLighting.fixture(ROAD,false,12,0,3.5));
        check(UndergroundLighting.fixture(RAIL,false,16,0,2.5));
        check(!UndergroundLighting.fixture(RAIL,false,12,0,2.5));
        check(UndergroundLighting.fixture(WATER,false,20,0,2));
        check(UndergroundLighting.fixture(PATH,true,12,0,1.5));
        check(UndergroundLighting.fixture(PLATFORM,false,15,0,2.5));
        check(!UndergroundLighting.needsFill(5,5));
        check(UndergroundLighting.needsFill(6,5));
        check(UndergroundLighting.needsFill(99,4));
        var hit=UndergroundRoute.nearest(new double[]{0,0,0},new double[]{0,10./111320,20./111320},new int[]{50,50,50},0,16./111320);
        check(Math.abs(hit.along()-16)<0.001);
        check(Math.abs(hit.length()-20)<0.001);
        check(UndergroundLighting.fixture(RAIL,false,hit.along(),hit.distance(),2.5));
        System.out.println(n+" lighting checks passed");
    }
}
