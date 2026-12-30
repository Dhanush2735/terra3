package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;
public class UndergroundDecimalCheck {
    static int count;
    static void check(boolean ok){if(!ok)throw new AssertionError(count);count++;}
    public static void main(String[] args){
        for(var e:Map.of("-4.7",42,"-5",44,"-5.3",46,"-5.5",48,"-5.7",50,"-6",52).entrySet()){
            var tags=Map.of("highway","footway","indoor","yes","tunnel","yes","layer","-6","level",e.getKey());
            double b=UndergroundRoute.band(tags);
            check(b==6 && UndergroundPlan.floor(80,b)==28);
            check(b==UndergroundRoute.mappedBand(tags));
            double levelFallback=UndergroundRoute.band(Map.of("level",e.getKey()));
            check(UndergroundPlan.floor(80,levelFallback)==80-e.getValue());
            check(UndergroundRoute.band(Map.of("layer","-6","level",e.getKey()))==6);
        }
        for(String raw:new String[]{"NaN","Infinity","-129","-6;-4","-1e2","","-5..5"})check(UndergroundPlan.level(raw)==0);
        check(UndergroundRoute.band(Map.of("level"," -2.5 "))==2.5);
        check(UndergroundRoute.band(Map.of("bridge","yes","indoor","yes","level","-1.5"))==0);
        check(Arrays.equals(UndergroundPlan.bands(Map.of("level","-1.5"),false),new double[]{1.5}));
        check(Arrays.equals(UndergroundPlan.basementBands(Map.of("level","-1.5;0","building:levels","3","building:levels:underground","1")),new double[]{1.5}));
        check(UndergroundGrade.cover(90,53,5,.5)==45);
        System.out.println(count+" decimal checks passed");
    }
}
