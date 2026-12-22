package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;

/** Resolve complete vertical intervals before writing any room in this column. */
final class UndergroundRooms {
    record Claim(long family,double band,int floor,boolean explicit){}
    record Detail(long family,double band,int x,int y,int z){}
    static Set<Claim> select(List<Claim> candidates,int height){
        candidates.sort(Comparator.comparing(Claim::explicit).reversed()
                .thenComparingLong(Claim::family).thenComparingDouble(Claim::band)
                .thenComparingInt(Claim::floor));
        var accepted=new LinkedHashSet<Claim>();
        outer: for(var c:candidates){
            for(var a:accepted){
                if(!UndergroundPlan.intersects(c.floor,a.floor,height))continue;
                if(c.family==a.family && c.band==a.band && c.floor==a.floor)continue;
                continue outer;
            }
            accepted.add(c);
        }
        return accepted;
    }
}
