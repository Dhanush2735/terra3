package net.buildtheearth.terraplusplus.client;
import java.util.*;
public class StudioWarmCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        for(double lat:new double[]{17.36427,28.63,-45,0,70})for(double lon:new double[]{78.41992,-179.999,179.999}){
            var p=new StudioMap.Point(lat,lon);var tile=StudioTiles.focus(p);var v=tile.bounds();
            check(lat>=v.south()&&lat<v.north()&&lon>=v.west()&&lon<v.east());
            var m=new StudioMap();m.resize(414,186);m.anchor(p,21,85,1600);
            for(int i=0;i<5;i++){m.zoomAt(21,85,1.25);check(StudioTiles.focus(m.at(21,85)).equals(tile));}
            var c=m.enter();var plan=StudioTiles.prioritize(StudioTiles.plan(c,414,186),tile);
            check(plan.size()<=9&&plan.get(0).equals(tile)&&new HashSet<>(plan).size()==plan.size());
            var q=c.local(lat,lon);var before=c.project(q,0);c.move(38,-19);var after=c.project(q,0);
            check(Math.abs(after.x()-before.x()-38)<1e-6&&Math.abs(after.y()-before.y()+19)<1e-6);
        }
        check(StudioTiles.blend(0,900000000)==0);check(StudioTiles.blend(1,225000001)==.5);check(StudioTiles.blend(1,450000001)==1);
        System.out.println(n+" cursor priority, pan and loading fade checks passed");
    }
}
