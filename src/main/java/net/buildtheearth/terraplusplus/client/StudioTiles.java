package net.buildtheearth.terraplusplus.client;

import java.util.*;

/** Screen-local tile planning, independent of generation's provider caches. */
final class StudioTiles {
    record Tile(int lat,int lon){
        StudioViewport bounds(){
            return new StudioViewport(Math.max(-89.999999,lat/100.),Math.min(89.999999,(lat+1)/100.),
                Math.max(-179.999999,lon/100.),Math.min(179.999999,(lon+1)/100.));
        }
    }
    static List<Tile> plan(StudioCamera c,int w,int h){
        var p=c.geo(0,0);double a=p.lat()*100,b=p.lon()*100;
        double rx=.08,ry=.08;
        for(int x:new int[]{-w,w})for(int y:new int[]{-h,h}){
            var q=c.inverse(x*.5,y*.5);
            rx=Math.max(rx,Math.min(.9,Math.abs(q.x()-c.cx)*130/c.east));
            ry=Math.max(ry,Math.min(.9,Math.abs(q.y()-c.cy)*130/111320));
        }
        List<Tile> result=new ArrayList<>();
        for(int i=Math.max(-9000,(int)Math.floor(a-ry));i<=Math.min(8999,(int)Math.floor(a+ry));i++)
            for(int j=(int)Math.floor(b-rx);j<=Math.floor(b+rx);j++)result.add(new Tile(i,Math.floorMod(j+18000,36000)-18000));
        result.sort(Comparator.comparingDouble(t->Math.hypot(t.lat+.5-a,Math.IEEEremainder(t.lon+.5-b,36000))));
        return List.copyOf(result);
    }
    /** Small, center-first viewport batch to prewarm before entering detailed camera mode. */
    static List<Tile> prewarm(StudioCamera camera,int width,int height,Tile focus,int limit){
        var plan=prioritize(plan(camera,width,height),focus);
        if(plan.size()<=limit)return plan;
        return List.copyOf(plan.subList(0,Math.max(0,limit)));
    }
    static Tile focus(StudioMap.Point p){
        return new Tile(Math.max(-9000,Math.min(8999,(int)Math.floor(p.lat()*100))),Math.floorMod((int)Math.floor(p.lon()*100)+18000,36000)-18000);
    }
    static List<Tile> prioritize(List<Tile> plan,Tile focus){
        if(focus==null||plan.get(0).equals(focus))return plan;
        var next=new ArrayList<>(plan);next.remove(focus);next.add(0,focus);
        if(next.size()>9)next.remove(next.size()-1);
        return List.copyOf(next);
    }
    static double blend(long start,long now){
        if(start==0)return 0;
        double t=Math.max(0,Math.min(1,(now-start)/450000000.));return t*t*(3-2*t);
    }
    record Key(int provider,Tile tile){}
    static final class Cache<T>{
        private final LinkedHashMap<Key,List<T>> saved=new LinkedHashMap<>(16,.75f,true);
        private final java.util.function.ToLongFunction<T> weight;
        private long vertices;
        private int rows;
        Cache(){this(v->1);}
        Cache(java.util.function.ToLongFunction<T> weight){this.weight=weight;}
        private long size(List<T> data){long total=0;for(T row:data)total+=weight.applyAsLong(row);return total;}
        synchronized List<T> get(Key key){return saved.get(key);}
        synchronized void clear(){saved.clear();rows=0;vertices=0;}
        synchronized void put(Key key,List<T> data){
            if(data.isEmpty()||data.size()>30000)return;
            long cost=size(data);if(cost>400000)return;
            var old=saved.put(key,List.copyOf(data));rows+=data.size()-(old==null?0:old.size());
            vertices+=cost-(old==null?0:size(old));
            while(saved.size()>36||rows>60000||vertices>400000){
                var oldest=saved.keySet().iterator().next();
                // Protect up to nine recent OSM tiles without increasing the total budget.
                if(key.provider()!=0&&oldest.provider()==0&&saved.entrySet().stream().filter(e->e.getKey().provider()==0).mapToInt(e->e.getValue().size()).sum()<=15000&&saved.keySet().stream().filter(k->k.provider()==0).count()<=9){
                    for(var k:saved.keySet())if(k.provider()!=0&&!k.equals(key)){oldest=k;break;}
                }
                var removed=saved.remove(oldest);rows-=removed.size();vertices-=size(removed);
            }
        }
    }
}
