package net.buildtheearth.terraplusplus.client;
import java.util.*;
public class StudioAtlasCheck {
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        var m=new StudioMap();m.resize(720,360);var atlas=new StudioAtlas();
        var world=atlas.layout(m,s->s.length()*6);check(!world.isEmpty()&&world.stream().allMatch(StudioAtlas.Label::country));
        m.zoomAt(360,180,64);m.center(28.6,77.2);check(!m.detail());
        var city=atlas.layout(m,s->s.length()*6);check(city.stream().anyMatch(l->l.name().endsWith("Delhi")));
        for(var a:city)for(var b:city)if(a!=b)check(Math.abs(a.y()-b.y())>=15||2*Math.abs(a.x()-b.x())>=a.width()+b.width()+6);
        var c=new StudioCamera(m.at(360,180));var grids=new StudioGrids();var t=new StudioTerrain(48,0,0,800,800,(x,y)->15);
        grids.remember(c,t);c.cx=50;check(grids.find(c,800,800)==t);c.cx=200;check(grids.find(c,800,800)==null);
        grids.remember(c,new StudioTerrain(48,200,0,800,800,(x,y)->Double.NaN));check(grids.find(c,800,800)==null);
        var cache=new StudioTiles.Cache<Integer>();var k=new StudioTiles.Key(0,new StudioTiles.Tile(0,0));cache.put(k,List.of(1));
        for(int i=0;i<60;i++)cache.put(new StudioTiles.Key(2,new StudioTiles.Tile(i,1)),List.of(i));check(cache.get(k)!=null);
        System.out.println("World and Delhi labels, spacing, grid reuse and OSM retention passed");
    }
}
