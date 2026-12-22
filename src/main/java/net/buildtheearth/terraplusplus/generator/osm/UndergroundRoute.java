package net.buildtheearth.terraplusplus.generator.osm;

import java.util.Map;
import java.util.Set;

/** Stateless policy and metric centreline projection shared by both placement paths. */
final class UndergroundRoute {
    enum Kind {
        ROAD(5,3.5), PATH(4,1.5), RAIL(5,2.5), PLATFORM(5,2.5), WATER(6,2);
        final int height;
        final double radius;
        Kind(int height,double radius){this.height=height;this.radius=radius;}
    }
    private static final Set<String> WATERWAYS=Set.of("river","stream","drain","ditch","canal","pressurised","tidal_channel");
    static boolean waterway(String value){return value!=null && WATERWAYS.contains(value);}
    static double band(Map<String,String> tags){
        if(tags==null)return 0;
        String tunnel=tags.getOrDefault("tunnel","no"), location=tags.getOrDefault("location","");
        if(!"no".equals(tags.getOrDefault("bridge","no")) || "overground".equals(location)
                || "overhead".equals(location) || "yes".equals(tags.get("cutting")))return 0;
        boolean buried="underground".equals(location)||"underwater".equals(location);
        if(!buried && switch(tunnel){
            case "building_passage","arcade","colonnade","avalanche_protector","rock_shelter","passage" -> true;
            default -> false;
        })return 0;
        int layer=UndergroundPlan.layerNumber(tags.get("layer"));
        if(layer>0 || layer < -128)return 0;
        double level=UndergroundPlan.deepestNegativeLevel(tags.get("level"));
        var steps=UndergroundSteps.parse(tags);
        if(steps!=null)return steps.startBand();
        double selected=UndergroundPlan.resolve(tags,layer,level,false);
        if(selected>0)return selected;
        if(level>0)return 0;
        return buried || switch(tunnel){
            case "yes","true","1","culvert","flooded","canal","pipe","subway" -> true;
            default -> false;
        } ? 1 : 0;
    }
    // Route depth is layer-first: a valid negative layer wins. With layer absent,
    // zero, or unparsable, negative level is the fallback; positive/invalid layers
    // do not turn an otherwise surface feature into a buried route.
    static double mappedBand(Map<String,String> tags){
        if(tags==null)return 0;
        int layer=UndergroundPlan.layerNumber(tags.get("layer"));
        if(layer<0)return layer>=-128 ? -layer : 0;
        if(layer>0)return 0;
        double value=UndergroundPlan.deepestNegativeLevel(tags.get("level"));
        return value<0 ? -value : 0;
    }
    // Require the entire centreline, not just endpoints, to stay within one
    // footprint. A narrow stroke detects concave exits and courtyard crossings.
    static boolean associated(Kind kind,Map<String,String> tags,String building,
            double[] lat,double[] lon,java.awt.geom.Area parent){
        if(lat.length<2 || (mappedBand(tags)==0 && UndergroundSteps.parse(tags)==null) || band(tags)==0)return false;
        boolean station="train_station".equals(building)||"transportation".equals(building)
                || "station".equals(building);
        boolean indoor="yes".equals(tags.get("indoor")) || "corridor".equals(tags.get("highway"));
        boolean compatible=switch(kind){
            case PATH -> indoor || station || "parking".equals(building) || !tags.containsKey("tunnel");
            case PLATFORM,RAIL -> station || indoor;
            case ROAD -> indoor || "parking".equals(building) || "garage".equals(building);
            case WATER -> indoor;
        };
        if(!compatible)return false;
        var line=new java.awt.geom.Path2D.Double();
        line.moveTo(lon[0],lat[0]);
        for(int i=1;i<lat.length;i++)line.lineTo(lon[i],lat[i]);
        var strip=new java.awt.BasicStroke(1e-9f,java.awt.BasicStroke.CAP_BUTT,
                java.awt.BasicStroke.JOIN_BEVEL).createStrokedShape(line);
        return UndergroundPlan.inside(new java.awt.geom.Area(strip),parent);
    }
    static boolean sharedInterior(Kind kind,double routeBand,double[] roomBands,int floor,int ground){
        if(kind!=Kind.PLATFORM && kind!=Kind.PATH && kind!=Kind.RAIL)return false;
        for(double band:roomBands)if(band==routeBand && UndergroundPlan.floor(ground,band)==floor)return true;
        return false;
    }
    record Hit(double distance,int ground,boolean eastWest,double along,double length,int segment){}
    static Hit nearest(double[] lat,double[] lon,int[] ground,double y,double x){
        double scale=111320*Math.cos(Math.toRadians(y)), best=Double.POSITIVE_INFINITY;
        int ref=0,segment=1; boolean east=false; double along=0,length=0;
        for(int i=1;i<lat.length;i++){
            double ax=(lon[i-1]-x)*scale,az=(lat[i-1]-y)*111320;
            double dx=(lon[i]-lon[i-1])*scale,dz=(lat[i]-lat[i-1])*111320;
            double len=dx*dx+dz*dz;
            if(len==0)continue;
            double t=Math.max(0,Math.min(1,-(ax*dx+az*dz)/len));
            double px=ax+t*dx,pz=az+t*dz,dist=px*px+pz*pz;
            double metres=UndergroundLinks.metres(lat[i-1],lon[i-1],lat[i],lon[i]);
            if(dist<best){segment=i;along=length+t*metres;best=dist;east=Math.abs(dx)>Math.abs(dz);
                ref=(int)Math.round(ground[i-1]+t*(ground[i]-ground[i-1]));}
            length+=metres;
        }
        return new Hit(Math.sqrt(best),ref,east,along,length,segment);
    }
}
