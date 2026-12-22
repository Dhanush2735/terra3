package net.buildtheearth.terraplusplus.client;
import java.util.*;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;

/** Even-odd horizontal strips. Each interval between successive vertex heights
 * has linear left and right boundaries. Reused across camera changes. */
final class StudioRoof {
    record Quad(XY a,XY b,XY c,XY d) {}
    private record Edge(XY a,XY b){
        double x(double y){return a.x()+(y-a.y())*(b.x()-a.x())/(b.y()-a.y());}
    }
    final List<Quad> roof=new ArrayList<>();
    final List<XY[]> rings;
    StudioRoof(List<XY[]> rings){
        this.rings=rings;
        TreeSet<Double> levels=new TreeSet<>();List<Edge> edges=new ArrayList<>();
        for(XY[] ring:rings)for(int i=0;i<ring.length;i++){
            XY a=ring[i],b=ring[(i+1)%ring.length];
            if(a.y()==b.y())continue;
            levels.add(a.y());edges.add(a.y()<b.y()?new Edge(a,b):new Edge(b,a));
        }
        for(Edge e:edges)levels.add(e.b.y());
        if(edges.isEmpty()||edges.size()>4096)return;
        edges.sort(Comparator.comparingDouble(e->e.a.y()));
        var active=new ArrayList<Edge>();int next=0;double lo=levels.first();
        for(double hi:levels){
            if(hi==lo)continue;
            double mid=(lo+hi)*.5;
            active.removeIf(e->e.b.y()<=mid);
            while(next<edges.size()&&edges.get(next).a.y()<=mid)active.add(edges.get(next++));
            active.sort(Comparator.comparingDouble(e->e.x(mid)));
            if(active.size()%2!=0||roof.size()>16384){roof.clear();return;}
            for(int i=0;i<active.size();i+=2){Edge l=active.get(i),r=active.get(i+1);
                if(r.x(mid)-l.x(mid)>1e-9)roof.add(new Quad(new XY(l.x(lo),lo),new XY(r.x(lo),lo),new XY(r.x(hi),hi),new XY(l.x(hi),hi)));
            }
            lo=hi;
        }
    }
    boolean contains(double x,double y){boolean in=false;for(var ring:rings)if(StudioViewport.contains(ring,x,y))in=!in;return in;}
    static double depth(StudioCamera cam,XY p,double h){
        double south=(p.x()-cam.cx)*Math.sin(cam.yaw)+(p.y()-cam.cy)*Math.cos(cam.yaw);
        return south*Math.sin(cam.pitch)+h*Math.cos(cam.pitch);
    }
}
