package net.buildtheearth.terraplusplus.generator.osm;

import java.util.Map;
import java.awt.geom.Area;

/** Positive band numbers denote depth, not OSM storey counts. */
final class UndergroundPlan {
    static int layerNumber(String raw) {
        if(raw==null || raw.isBlank())return 0;
        for(String part:raw.split("[;,]")){
            String value=part.trim();
            if(value.startsWith("+"))value=value.substring(1).trim();
            if(value.isEmpty())continue;
            try {
                double parsed=Double.parseDouble(value);
                if(!Double.isFinite(parsed))continue;
                double rounded=parsed>0?Math.ceil(parsed):parsed<0?Math.floor(parsed):0;
                return (int)Math.max(Integer.MIN_VALUE,Math.min(Integer.MAX_VALUE,rounded));
            } catch(NumberFormatException ignored) {}
        }
        return 0;
    }
    private static boolean positiveCount(String raw) {
        return storeyCount(raw)>0;
    }
    private static int storeyCount(String raw) {
        if(raw==null || raw.length()>32)return 0;
        try {
            double value=Double.parseDouble(raw.trim());
            if(!Double.isFinite(value) || value<=0 || value>128)return 0;
            return Math.min(16,(int)Math.ceil(value));
        } catch(RuntimeException ignored) { return 0; }
    }
    private static double[] countBands(int layer,int count) {
        int first=layer<0?-layer:1;
        var bands=new java.util.ArrayList<Double>();
        for(int i=0;i<count && first+i<=128;i++)bands.add((double)(first+i));
        return bands.stream().mapToDouble(Double::doubleValue).toArray();
    }
    private static String floorLevels(Map<String,String> tags) {
        String level=tags.get("level");
        if(level!=null && !level.isBlank())return level;
        if(!tags.containsKey("building") && !tags.containsKey("building:part")
                && !tags.containsKey("building:levels")
                && !tags.containsKey("building:levels:underground"))return null;
        // OSM's building-level fallback: max_level is required; min_level alone
        // does not define the vertical span. A single max level is a single floor.
        String max=tags.get("max_level");
        if(max==null || max.isBlank())return null;
        String min=tags.get("min_level");
        if(min==null || min.isBlank())min=max;
        return min.trim()+";"+max.trim();
    }
    private static boolean hasNegativeLevel(String raw) {
        if(raw==null || raw.isBlank())return false;
        for(String part:raw.split(";",-1))if(level(part)<0)return true;
        return false;
    }
    static boolean explicitlyNoAboveGroundLevels(Map<String,String> tags) {
        if(tags==null)return false;
        String raw=tags.get("building:levels");
        if(raw==null || raw.length()>32)return false;
        try { return Double.parseDouble(raw.trim())==0.0; }
        catch(RuntimeException ignored) { return false; }
    }
    private static final java.util.regex.Pattern SCALAR=java.util.regex.Pattern.compile("[+-]?(?:[0-9]+(?:[.][0-9]+)?|[.][0-9]+)");
    // Never round the level itself. Convert to blocks only at final placement.
    static double level(String raw){
        if(raw==null || raw.length()>32)return 0;
        String value=raw.trim();
        if(!SCALAR.matcher(value).matches())return 0;
        double level=Double.parseDouble(value);
        return Math.abs(level)<=128 ? level : 0;
    }
    static double deepestNegativeLevel(String raw){
        if(raw==null || raw.length()>128)return 0;
        double deepest=0;
        for(String part:raw.split("[;,]")){
            double value=level(part);
            if(value<deepest)deepest=value;
        }
        return deepest;
    }
    private static boolean isUndergroundBuildingValue(String value){
        return "underground".equalsIgnoreCase(value) || "tunnel".equalsIgnoreCase(value);
    }
    // Resolve a single underground band. A valid negative layer wins; level is the fallback.
    static double resolve(Map<String,String> tags,int layer,double level,boolean associated){
        if(layer<0)return layer>=-128 ? -layer : 0;
        boolean indoor="yes".equalsIgnoreCase(tags.get("indoor")) || "corridor".equals(tags.get("highway"));
        if(level<0 && (associated || indoor || layer>=0))return -level;
        return 0;
    }
    static double[] bands(Map<String,String> tags, boolean associated) {
        int layer=layerNumber(tags.get("layer"));
        String levels=floorLevels(tags);
        boolean aboveLevels=positiveCount(tags.get("building:levels"));
        boolean undergroundLevels=positiveCount(tags.get("building:levels:underground"));
        boolean mappedBasement=hasNegativeLevel(levels);
        // A building with both above-ground levels and mapped basement floors is mixed:
        // keep its surface shell and let basementBands() place only the negative floors.
        if(aboveLevels && (undergroundLevels || mappedBasement)) return new double[0];
        String location=tags.get("location");
        String building=tags.get("building");
        String part=tags.get("building:part");
        boolean explicit="underground".equalsIgnoreCase(location)
                || "underwater".equalsIgnoreCase(location)
                || "underground".equalsIgnoreCase(tags.get("parking"))
                || isUndergroundBuildingValue(building)
                || isUndergroundBuildingValue(part)
                || (explicitlyNoAboveGroundLevels(tags) && undergroundLevels);
        if (levels!=null && !levels.isBlank()) {
            double[] floors=java.util.Arrays.stream(levels.split(";",-1)).mapToDouble(UndergroundPlan::level).distinct().sorted().toArray();
            if(floors.length==0 || floors[0]<-128 || floors[floors.length-1]>=0) return new double[0];
            if(floors.length>1)
                return java.util.Arrays.stream(floors).map(v->-v).toArray();
            double selected=resolve(tags,layer,floors[0],associated);
            return selected>0?new double[]{selected}:new double[0];
        }
        if(layer < -128) return new double[0];
        if(layer>=0 && !explicit) return new double[0];
        int count=storeyCount(tags.get("building:levels:underground"));
        if(count>0)return countBands(layer,count);
        return new double[]{layer<0 ? -layer : 1};
    }
    // A mixed building stays in the surface pass. Only its mapped basement bands use this plan.
    static double[] basementBands(Map<String,String> tags) {
        String levels=floorLevels(tags);
        if(levels!=null){
            double[] mapped=java.util.Arrays.stream(levels.split(";",-1)).mapToDouble(UndergroundPlan::level)
                .filter(n->n<0 && n>=-128).distinct().sorted().map(n->-n).toArray();
            if(mapped.length>0)return mapped;
        }
        // Without explicit floor IDs, synthesize one depth band per underground storey,
        // starting at the negative layer when supplied or at band 1 otherwise.
        int count=storeyCount(tags.get("building:levels:underground"));
        if(count==0)return new double[0];
        int layer=layerNumber(tags.get("layer"));
        if(layer < -128)return new double[0];
        return countBands(layer,count);
    }
    static boolean intersects(int floorA,int floorB,int height) {
        return Math.abs((long)floorA-floorB)<=height;
    }
    static int floor(int ground,double band) { return ground-4-(int)Math.round(8*band); }
    static boolean inside(Area child, Area parent) {
        if(child.isEmpty())return false;
        Area rest=new Area(child);
        rest.subtract(parent);
        return rest.isEmpty();
    }

    // Area normalizes polygon ring directions, so holes subtract automatically.
    private static double size(Area polygon) {
        double x=0,y=0,ox=0,oy=0,sum=0;
        double[] point=new double[6];
        for(var path=polygon.getPathIterator(null);!path.isDone();path.next()) {
            int type=path.currentSegment(point);
            if(type==java.awt.geom.PathIterator.SEG_MOVETO){
                ox=point[0]; oy=point[1]; x=y=0;
            } else if(type==java.awt.geom.PathIterator.SEG_LINETO){
                double nx=point[0]-ox,ny=point[1]-oy;
                sum+=x*ny-y*nx; x=nx; y=ny;
            }
        }
        return Math.abs(sum)*0.5;
    }
    static double coverage(Area child, Area parent) {
        double total=size(child);
        if(total==0)return 0;
        Area overlap=new Area(child);
        overlap.intersect(parent);
        return size(overlap)/total;
    }
    static boolean sharesFloor(double[] parent,double[] part) {
        for(double a:parent)for(double b:part)if(a==b)return true;
        return false;
    }
}
