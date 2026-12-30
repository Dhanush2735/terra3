package net.buildtheearth.terraplusplus.generator.osm;
import java.util.Map;
public class UndergroundLinksCheck {
    static int count;
    static void check(boolean b){if(!b)throw new AssertionError(count);count++;}
    public static void main(String[] args){
        var track=Map.of("line","Central","layer","-2","level","-3");
        var platform=Map.of("name","Bank (Central line)","layer","-3","level","-3");
        check(!UndergroundLinks.sameLine(track,platform)); // explicit layers differ, despite matching level
        check(UndergroundLinks.sameLine(track,Map.of("name","Bank (Central line)","layer","-2","level","-1")));
        check(!UndergroundLinks.sameLine(track,Map.of("name","Bank (Central line)","level","-3")));
        check(UndergroundLinks.transition(58,50,8,10,16)==50);
        check(UndergroundLinks.transition(58,50,74,10,16)==54);
        check(UndergroundLinks.transition(58,50,150,10,16)==58);
        check(UndergroundLinks.transition(239,263,0,0,3)==263);
        check(UndergroundLinks.transition(239,263,36,0,3)==251);
        check(UndergroundLinks.transition(239,263,72,0,3)==239);
        check(UndergroundLinks.opens(123,2,5,50,50,1,1.5));
        check(!UndergroundLinks.opens(0,2,5,50,50,1,1.5));
        check(!UndergroundLinks.opens(123,2,5,50,42,1,1.5));
        check(!UndergroundLinks.opens(123,8,5,50,50,1,1.5));
        check(!UndergroundLinks.opens(123,2,5,50,50,2,1.5));
        System.out.println(count+" link checks passed");
    }
}
