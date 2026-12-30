package net.buildtheearth.terraplusplus.client;

import java.awt.geom.*;
import java.util.*;

/** Surface preview only. Input order matches the toolbar: OSM, Microsoft, VIDA. */
final class StudioOverlap {
    private record Foot(StudioRoof mesh,Area shape,Rectangle2D bounds){}
    private final Map<Long,List<Foot>> cells=new HashMap<>();
    private final List<Foot> large=new ArrayList<>(),all=new ArrayList<>();
    private static int cell(double p){return (int)Math.floor(p/64);}
    private static boolean huge(Rectangle2D r){return r.getWidth()>1024||r.getHeight()>1024;}
    private static void keys(Rectangle2D r,java.util.function.LongConsumer use){
        for(int x=cell(r.getMinX());x<=cell(r.getMaxX());x++)for(int y=cell(r.getMinY());y<=cell(r.getMaxY());y++)
            use.accept(((long)x<<32)^(y&0xffffffffL));
    }
    private void index(Foot f){
        all.add(f);
        if(huge(f.bounds))large.add(f);
        else keys(f.bounds,k->cells.computeIfAbsent(k,j->new ArrayList<>()).add(f));
    }
    private static double size(Area a){
        double[] v=new double[6];double x=0,y=0,u=0,w=0,sum=0;
        for(var it=a.getPathIterator(null);!it.isDone();it.next()){
            int op=it.currentSegment(v);
            if(op==PathIterator.SEG_MOVETO){x=u=v[0];y=w=v[1];continue;}
            if(op==PathIterator.SEG_CLOSE){v[0]=u;v[1]=w;}
            sum+=x*v[1]-y*v[0];x=v[0];y=v[1];
        }
        return Math.abs(sum)*.5;
    }
    private boolean covered(Foot f){
        if(all.isEmpty())return false;
        Set<Foot> near=Collections.newSetFromMap(new IdentityHashMap<>());
        if(huge(f.bounds))near.addAll(all);
        else {near.addAll(large);keys(f.bounds,k->{var bucket=cells.get(k);if(bucket!=null)near.addAll(bucket);});}
        Area left=null;
        for(var other:near)if(other.bounds.intersects(f.bounds)){
            if(left==null)left=new Area(f.shape);
            left.subtract(other.shape);
            if(left.isEmpty())return true;
        }
        return left!=null&&size(left)<=.4*size(f.shape);
    }
    static Set<StudioRoof> resolve(List<List<StudioRoof>> layers){
        return resolve(layers,()->true);
    }
    static Set<StudioRoof> resolve(List<List<StudioRoof>> layers,java.util.function.BooleanSupplier current){
        var grid=new StudioOverlap();Set<StudioRoof> hidden=new HashSet<>();
        for(int i:new int[]{0,2,1}){
            List<Foot> accepted=new ArrayList<>();
            for(var mesh:layers.get(i)){
                if(!current.getAsBoolean())return Set.of();
                if(mesh.roof.isEmpty())continue;
                var path=new Path2D.Double(Path2D.WIND_EVEN_ODD);
                for(var ring:mesh.rings)if(ring.length>=3){path.moveTo(ring[0].x(),ring[0].y());
                    for(int j=1;j<ring.length;j++)path.lineTo(ring[j].x(),ring[j].y());path.closePath();}
                var shape=new Area(path);if(shape.isEmpty())continue;
                var f=new Foot(mesh,shape,shape.getBounds2D());
                if(grid.covered(f))hidden.add(mesh);else accepted.add(f);
            }
            // Never let a provider hide its own building parts.
            if(i!=1)accepted.forEach(grid::index);
        }
        return Set.copyOf(hidden);
    }
}
