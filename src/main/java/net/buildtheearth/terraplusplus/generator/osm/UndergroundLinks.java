package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;

/** Corrections are local to a route profile, never mutations of cached OSM data. */
final class UndergroundLinks {
    // Direct evidence only: never propagate inferred choices through a whole network.
    static final class FloorEvidence {
        private final double mapped;
        private boolean match,conflict;
        FloorEvidence(double mapped){this.mapped=mapped;}
        void observe(long node,long peer,Map<String,String> tags,boolean first,boolean last){
            if(node<=0 || node!=peer || tags==null)return;
            double band;
            if("steps".equals(tags.get("highway"))){
                var flight=UndergroundSteps.parse(tags);
                if(flight==null || first==last)return;
                band=first?flight.startBand():flight.endBand();
            }else{
                // At a directly shared OSM node, use the peer's effective mapped
                // depth. mappedBand applies layer=* first and level=* only as fallback.
                String highway=tags.get("highway");
                boolean pedestrian="corridor".equals(highway) || "footway".equals(highway)
                        || "cycleway".equals(highway);
                if(!"yes".equalsIgnoreCase(tags.get("indoor")) && !pedestrian)return;
                band=UndergroundRoute.mappedBand(tags);
                if(band==0)return;
            }
            if(band==mapped)match=true;else conflict=true;
        }
        boolean supports(){return mapped>0 && match && !conflict;}
    }
    static final class Junctions {
        final int[] target;
        final boolean[] fixed,conflict;
        Junctions(int[] ground){target=ground.clone();fixed=new boolean[target.length];conflict=new boolean[target.length];}
        void anchor(int i,int ground){
            if(fixed[i] && target[i]!=ground)conflict[i]=true;
            fixed[i]=true;target[i]=ground;
        }
        int[] resolve(int[] original,double[] lat,double[] lon){
            for(int i=0;i<target.length;i++)if(conflict[i])target[i]=original[i];
            for(int i=1;i<target.length;i++){
                if(original[i]==target[i] && original[i-1]==target[i-1])continue;
                double run=metres(lat[i-1],lon[i-1],lat[i],lon[i]);
                if(3.0*Math.abs(target[i]-target[i-1])>run)return original;
            }
            return target;
        }
    }
    static boolean sameLine(Map<String,String> rail,Map<String,String> platform){
        double level=UndergroundRoute.mappedBand(rail);
        if(level==0 || level!=UndergroundRoute.mappedBand(platform))return false;
        String line=rail.getOrDefault("line","").trim().toLowerCase(Locale.ROOT);
        if(line.isEmpty())return false;
        String name=platform.getOrDefault("name","").toLowerCase(Locale.ROOT);
        return line.equalsIgnoreCase(platform.get("line")) || name.contains("("+line+" line)")
            || name.equals(line+" line");
    }
    static boolean adjacent(double[] y,double[] x,int[] g,double[] py,double[] px,int[] pg){
        for(int i=0;i<py.length;i++)if(UndergroundRoute.nearest(y,x,g,py[i],px[i]).distance()<=10)return true;
        for(int i=0;i<y.length;i++)if(UndergroundRoute.nearest(py,px,pg,y[i],x[i]).distance()<=10)return true;
        return false;
    }
    static double metres(double y,double x,double lat,double lon){
        return 111320*Math.hypot(lat-y,(lon-x)*Math.cos(Math.toRadians(y)));
    }
    // Move toward the matched floor gradually, leaving distant sections alone.
    static int transition(int original,int target,double distance,double flat,double run){
        double change=Math.max(0,Math.abs(original-target)-Math.max(0,distance-flat)/run);
        return original+(int)Math.round(Math.copySign(change,target-original));
    }
    static boolean opens(long node,double distance,double reach,int floor,int otherFloor,
                         double otherDistance,double radius){
        return node>0 && distance<=reach && floor==otherFloor && otherDistance<=radius;
    }
}
