package net.buildtheearth.terraplusplus.client;
import java.util.*;
/** Reuse only complete grids with matching local origin and sufficient resolution. */
final class StudioGrids {
    private record Entry(StudioMap.Point origin,StudioTerrain grid){}
    private final ArrayDeque<Entry> saved=new ArrayDeque<>();
    void remember(StudioCamera c,StudioTerrain grid){
        if(!grid.complete)return;
        saved.addFirst(new Entry(c.origin,grid));if(saved.size()>8)saved.removeLast();
    }
    StudioTerrain find(StudioCamera c,double w,double h){
        for(var e:saved){
            if(!e.origin.equals(c.origin))continue;
            var t=e.grid;double a=t.dx*t.n,b=t.dy*t.n;
            if(a>w*1.25||b>h*1.25||a<w||b<h)continue;
            if(Math.abs(c.cx-t.x0-a*.5)<=a*.15&&Math.abs(c.cy-t.y0-b*.5)<=b*.15)return t;
        }
        return null;
    }
}
