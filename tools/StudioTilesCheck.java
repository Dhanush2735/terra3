package net.buildtheearth.terraplusplus.client;
import java.util.*;
public class StudioTilesCheck {
    static int n;
    static void test(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        for(double lat:new double[]{-90,-45,0,28.63,75,90})for(double lon:new double[]{-179.999,-1,0,77.219,179.999}){
            var c=new StudioCamera(new StudioMap.Point(lat,lon));
            for(double scale:new double[]{.04,.5,16}){
                c.scale=scale;c.pitch=.95;c.yaw=1.3;
                var tiles=StudioTiles.plan(c,500,300);
                test(tiles.size()<=9&&!tiles.isEmpty());test(new HashSet<>(tiles).size()==tiles.size());
                for(var t:tiles){var v=t.bounds();test(v.south()<v.north()&&v.west()<v.east()&&v.west()>=-180&&v.east()<=180);}
                if(Math.abs(lon)>179&&scale==.04)test(tiles.stream().anyMatch(t->t.lon()==-18000)&&tiles.stream().anyMatch(t->t.lon()==17999));
            }
        }
        var cache=new StudioTiles.Cache<Integer>();var tile=new StudioTiles.Tile(0,0);var k=new StudioTiles.Key(0,tile);
        cache.put(k,List.of(1));test(cache.get(k).equals(List.of(1)));test(cache.get(new StudioTiles.Key(2,tile))==null);
        for(int i=1;i<=36;i++)cache.put(new StudioTiles.Key(0,new StudioTiles.Tile(i,0)),List.of(i));test(cache.get(k)==null);
        cache.clear();cache.put(k,Collections.nCopies(30000,1));cache.put(new StudioTiles.Key(1,tile),Collections.nCopies(30000,1));cache.put(new StudioTiles.Key(2,tile),List.of(1));test(cache.get(k)==null);
        var c=new StudioCamera(new StudioMap.Point(28.632907,77.219418));c.scale=.3;var first=StudioTiles.plan(c,500,300);c.move(-150,0);var second=StudioTiles.plan(c,500,300);test(first.stream().anyMatch(second::contains));test(!first.equals(second));
        c.scale=.0135;var focus=StudioTiles.focus(new StudioMap.Point(28.632907,77.219418));
        var warm=StudioTiles.prewarm(c,500,300,focus,9);test(warm.size()<=9&&!warm.isEmpty());test(warm.get(0).equals(focus));
        test(new HashSet<>(warm).size()==warm.size());
        var weighted=new StudioTiles.Cache<Integer>(Integer::longValue);
        weighted.put(k,List.of(400001));test(weighted.get(k)==null);
        weighted.put(k,List.of(390000));weighted.put(k,List.of(10));
        weighted.put(new StudioTiles.Key(1,tile),List.of(399990));test(weighted.get(k)!=null);
        weighted.put(new StudioTiles.Key(2,tile),List.of(1));test(weighted.get(new StudioTiles.Key(1,tile))==null);
        weighted.clear();weighted.put(k,List.of(400000));test(weighted.get(k)!=null);
        System.out.println(n+" tile checks passed");
    }
}
