package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;
public class UndergroundGeneralCheck {
    static int cases;
    static void check(boolean ok,Object input){if(!ok)throw new AssertionError(input);}
    public static void main(String[] args){
        for(String type:List.of("building=retail","building:part=office","amenity=parking","highway=footway","highway=cycleway","highway=primary","railway=subway","railway=platform","waterway=canal")){
            String[] kv=type.split("=");boolean room=type.startsWith("building")||type.startsWith("amenity");
            for(int layer:new int[]{0,1,2,4,6})for(double level:new double[]{0,1,1.5,2,3,4,5.7,6})for(boolean indoor:new boolean[]{false,true}){
                if(layer==0 && level==0)continue;
                Map<String,String> tags=new HashMap<>();tags.put(kv[0],kv[1]);
                if(layer!=0)tags.put("layer",String.valueOf(-layer));
                if(level!=0)tags.put("level",String.valueOf(-level));
                if(indoor)tags.put("indoor","yes");
                var t=Map.copyOf(tags);
                double expected=layer==0?level:layer;
                if(room){
                    check(Arrays.equals(UndergroundPlan.bands(t,false),new double[]{expected}),t);
                    check(Arrays.equals(UndergroundPlan.bands(t,true),new double[]{expected}),t);
                }else check(UndergroundRoute.band(t)==expected,t);
                check(UndergroundPlan.floor(100,expected)==96-Math.round(8*expected),t);cases++;
            }
        }
        System.out.println(cases+" scalar tag cases");
        int flights=0;
        for(int length=20;length<=40;length++)for(int delta=-2;delta<=2;delta++){
            var a=new UndergroundSteps(1,3).plan(100,100+delta,length);
            var b=new UndergroundSteps(3,1).plan(100+delta,100,length);
            for(int i=0;i<=length*2;i++)check(a.floor(i*.5)==b.floor(length-i*.5),length+"/"+delta+"/"+i);
            flights++;
        }
        System.out.println(flights+" reversed flights");
        for(int i=0;i<6;i++){
            var e=new UndergroundLinks.FloorEvidence(1);int[] levels={1,2,3};
            for(int j=0;j<3;j++)e.observe(5,5,Map.of("indoor","yes","level","-"+levels[(i+(i<3?j:3-j))%3]),true,false);
            check(!e.supports(),i);
        }
        System.out.println("6 conflicting input orders");
    }
}
