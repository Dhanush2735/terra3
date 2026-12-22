package net.buildtheearth.terraplusplus.generator.osm;

import java.awt.geom.Area;
import java.util.Map;

/** Client preview adapter to the same stateless rules used by generation. */
public final class StudioDepth {
    private StudioDepth(){}
    public static int floor(double band){return band>0?UndergroundPlan.floor(0,band):0;}
    public static double[] rooms(Map<String,String> tags){return UndergroundPlan.bands(tags,false);}
    public static double[] basements(Map<String,String> tags){return UndergroundPlan.basementBands(tags);}
    public static double band(Map<String,String> tags){return UndergroundRoute.band(tags);}
    public static double[] flight(Map<String,String> tags){
        var step=UndergroundSteps.parse(tags);
        return step==null?null:new double[]{floor(step.startBand()),floor(step.endBand())};
    }
    public static double mapped(Map<String,String> tags){return UndergroundSteps.parse(tags)==null?UndergroundRoute.mappedBand(tags):0;}
    public static boolean inside(String type,Map<String,String> tags,String host,double[] lat,double[] lon,Area footprint){
        var kind=switch(type){
            case "FOOTWAY","CYCLEWAY" -> UndergroundRoute.Kind.PATH;
            case "RAILWAY" -> UndergroundRoute.Kind.RAIL;
            case "PLATFORM" -> UndergroundRoute.Kind.PLATFORM;
            case "ROAD" -> UndergroundRoute.Kind.ROAD;
            case "BURIED_WATERWAY" -> UndergroundRoute.Kind.WATER;
            default -> null;
        };
        return kind!=null&&UndergroundRoute.associated(kind,tags,host,lat,lon,footprint);
    }
}
