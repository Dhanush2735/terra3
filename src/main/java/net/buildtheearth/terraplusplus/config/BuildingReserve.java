package net.buildtheearth.terraplusplus.config;
import java.awt.geom.*;
import java.util.*;

/** Local replacement mask, not a general structure deletion zone. Coordinates are [lat,lon]. */
public final class BuildingReserve {
    private final Path2D.Double path;
    private final Rectangle2D bounds;
    public BuildingReserve(double[][] points){
        if(points==null||points.length<3||points.length>4096)throw new IllegalArgumentException();
        path=new Path2D.Double(Path2D.WIND_EVEN_ODD);
        for(int i=0;i<points.length;i++){
            var p=points[i];
            if(p==null||p.length!=2||!(Math.abs(p[0])<=90&&Math.abs(p[1])<=180))throw new IllegalArgumentException();
            if(i==0)path.moveTo(p[1],p[0]);else path.lineTo(p[1],p[0]);
        }
        path.closePath();bounds=path.getBounds2D();
        if(bounds.getWidth()>.25||bounds.getHeight()>.25||bounds.isEmpty())throw new IllegalArgumentException();
    }
    public boolean nearby(double south,double north,double west,double east){return bounds.intersects(west,south,east-west,north-south);}
    private static double area(Area a){
        double x=0,y=0,ox=0,oy=0,sum=0;double[] v=new double[6];
        for(var it=a.getPathIterator(null);!it.isDone();it.next()){
            int op=it.currentSegment(v);
            if(op==PathIterator.SEG_MOVETO){ox=v[0];oy=v[1];x=y=0;continue;}
            if(op==PathIterator.SEG_CLOSE)continue;
            double u=v[0]-ox,w=v[1]-oy;sum+=x*w-u*y;x=u;y=w;
        }
        return Math.abs(sum)*.5;
    }
    public boolean replaces(double[][] candidate){
        BuildingReserve other;
        try{other=new BuildingReserve(candidate);}catch(IllegalArgumentException invalid){return false;}
        if(!bounds.intersects(other.bounds))return false;
        var common=new Area(other.path);double total=area(common);
        if(total<=1e-16)return false;
        common.intersect(new Area(path));return area(common)>=total*.6;
    }
}
