package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;
import java.awt.geom.*;
public class UndergroundPlanCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n); n++;}
    static void test(Map<String,String> t,boolean matched,double... want){check(Arrays.equals(UndergroundPlan.bands(t,matched),want));}
    public static void main(String[] args){
        test(Map.of("level","-2","building:levels:underground","3"),true,2);
        test(Map.of("layer","-3","building:levels:underground","3"),false,3,4,5);
        for(String key:List.of("building","building:part","amenity","highway","railway","waterway")){
            var tags=Map.of(key,"example","layer","-4","level","-1.5");
            test(tags,true,4);test(tags,false,4);
            check(UndergroundRoute.band(tags)==4);
            var indoor=new HashMap<>(tags);indoor.put("indoor","yes");
            test(indoor,false,4);check(UndergroundRoute.band(indoor)==4);
        }
        var conflict=Map.of("layer","-1","level","-2");
        test(conflict,true,1); test(conflict,false,1);
        test(Map.of("layer","-2"),true,2); test(Map.of("level","-3"),false,3);
        test(Map.of("layer","-1.5"),false,2);
        test(Map.of("layer","bad;-1.5"),false,2);
        test(Map.of("layer","-99"),false,99);
        test(Map.of("layer","+1.2"),false);
        test(Map.of("amenity","parking","parking","underground","level","-1"),true,1);
        test(Map.of("level","-2;-1"),true,2,1);
        test(Map.of("level","-1;0"),false);
        test(Map.of("building:levels","5","building:levels:underground","2","layer","-1"),false);
        test(Map.of("building:levels","0","building:levels:underground","2"),false,1,2);
        test(Map.of("building:levels","0.0","building:levels:underground","2"),false,1,2);
        test(Map.of("building","underground"),false,1);
        test(Map.of("building","tunnel"),false,1);
        test(Map.of("building:part","underground"),false,1);
        test(Map.of("location","underwater"),false,1);
        check(UndergroundPlan.explicitlyNoAboveGroundLevels(Map.of("building:levels","0")));
        check(UndergroundPlan.explicitlyNoAboveGroundLevels(Map.of("building:levels","0.0")));
        check(!UndergroundPlan.explicitlyNoAboveGroundLevels(Map.of("building:levels","0.5")));
        check(!UndergroundPlan.explicitlyNoAboveGroundLevels(Map.of("building:levels","3")));
        // Mixed buildings must retain their surface shell while applying negative level IDs downstairs.
        test(Map.of("building:levels","3","level","-2;0"),false);
        check(Arrays.equals(UndergroundPlan.basementBands(Map.of("building:levels","3","level","-2;0")),new double[]{2}));
        check(Arrays.equals(UndergroundPlan.basementBands(Map.of("building:levels","3","level","-2;-1;0")),new double[]{2,1}));
        test(Map.of("building:part","office","min_level","-2","max_level","-1"),false,2,1);
        check(Arrays.equals(UndergroundPlan.basementBands(Map.of("building:levels","3","min_level","-1","max_level","0")),new double[]{1}));
        test(Map.of("building:levels","3.5","building:levels:underground","1.5","level","-1;0"),false);
        check(Arrays.equals(UndergroundPlan.basementBands(Map.of("building:levels","3.5","building:levels:underground","1.5","level","-1;0")),new double[]{1}));
        test(Map.of("building:part","office","level","-3","min_level","-2","max_level","-1"),false,3);
        test(Map.of("building:part","office","min_level","-1"),false);
        test(Map.of("highway","footway","min_level","-2","max_level","-1"),false);
        test(Map.of("tourism","museum"),true);
        Area a=new Area(new Rectangle2D.Double(0,0,10,10));
        check(UndergroundPlan.inside(a,a));
        check(UndergroundPlan.inside(new Area(new Rectangle2D.Double(1,1,2,2)),a));
        check(!UndergroundPlan.inside(new Area(new Rectangle2D.Double(9,9,2,2)),a));
        for(int i=1;i<=4;i++)check(UndergroundPlan.floor(64,i)==new int[]{0,52,44,36,28}[i]);
        test(Map.of("layer","-2","building:levels","0","building:levels:underground","2"),false,2,3);
        test(Map.of("level","-2","layer","-2"),false,2);
        test(Map.of("layer","-4","building:levels:underground","2"),false,4,5);
        check(UndergroundPlan.sharesFloor(new double[]{1,2},new double[]{2}));
        check(!UndergroundPlan.sharesFloor(new double[]{1,2},new double[]{3}));
        check(UndergroundPlan.coverage(a,new Area(new Rectangle2D.Double(0,0,9.93,10)))>=0.95);
        check(UndergroundPlan.coverage(a,new Area(new Rectangle2D.Double(0,0,9,10)))<0.95);
        var mixed=new HashMap<>(Map.of("building:levels","3","building:levels:underground","2"));
        test(mixed,false);
        check(Arrays.equals(UndergroundPlan.basementBands(mixed),new double[]{1,2}));
        mixed.put("layer","-3");
        check(Arrays.equals(UndergroundPlan.basementBands(mixed),new double[]{3,4}));
        mixed.put("level","-2;-1;0;1;-1");
        check(Arrays.equals(UndergroundPlan.basementBands(mixed),new double[]{2,1}));
        check(UndergroundPlan.basementBands(Map.of("building:levels","4")).length==0);
        check(Arrays.equals(UndergroundPlan.basementBands(Map.of("building:levels","0","building:levels:underground","2")),new double[]{1,2}));
        check(UndergroundPlan.intersects(263,265,5));
        check(UndergroundPlan.intersects(260,265,5));
        check(!UndergroundPlan.intersects(255,265,5));
        test(Map.of("building","underground","building:levels:underground","2.5"),false,1,2,3);
        test(Map.of("building","underground","layer","-2","building:levels:underground","2"),false,2,3);
        check(UndergroundPlan.bands(Map.of("building","underground","building:levels:underground","99"),false).length==16);
        System.out.println(n+" checks passed");
    }
}
