package net.buildtheearth.terraplusplus.generator.osm;
import java.util.Map;
public class UndergroundRouteCheck {
    static int count;
    static void check(boolean value){if(!value)throw new AssertionError("case "+(count+1));count++;}
    public static void main(String[] args){
        for(String key:new String[]{"highway","railway","waterway"}){
            check(UndergroundRoute.band(Map.of(key,"test","tunnel","yes"))==1);
            check(UndergroundRoute.band(Map.of(key,"test","layer","-2","level","-1"))==2);
            check(UndergroundRoute.band(Map.of(key,"test","level","-3"))==3);
            check(UndergroundRoute.band(Map.of(key,"test"))==0);
        }
        check(UndergroundRoute.band(Map.of("bridge","yes","layer","-1"))==0);
        check(UndergroundRoute.band(Map.of("tunnel","building_passage","layer","-1"))==0);
        check(UndergroundRoute.band(Map.of("tunnel","culvert"))==1);
        check(UndergroundRoute.band(Map.of("tunnel","yes","layer","-1.5"))==2);
        check(UndergroundRoute.band(Map.of("level","-2;-1"))==2);
        check(UndergroundRoute.mappedBand(Map.of("level","-2;-1"))==2);
        check(UndergroundRoute.mappedBand(Map.of("layer","-2","level","-1"))==2);
        check(UndergroundRoute.band(Map.of("indoor","yes","layer","-2","level","-1"))==2);
        check(UndergroundRoute.band(Map.of("level","-1"))==1);
        check(UndergroundRoute.band(Map.of("location","underground"))==1);
        check(UndergroundRoute.waterway("canal"));check(!UndergroundRoute.waterway("dam"));
        var h=UndergroundRoute.nearest(new double[]{0,0},new double[]{0,.002},new int[]{60,70},0,.001);
        check(h.eastWest() && h.ground()==65 && h.distance()<0.001);
        var v=UndergroundRoute.nearest(new double[]{0,.002},new double[]{0,0},new int[]{60,70},.002,0);
        check(!v.eastWest() && v.ground()==70);
        for(var k:UndergroundRoute.Kind.values()){
            int floor=UndergroundPlan.floor(64,1);
            check(floor==52 && floor+k.height==switch(k){case PATH->56;case WATER->58;default->57;});
        }
        System.out.println(count+" route checks passed");
    }
}
