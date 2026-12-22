package net.buildtheearth.terraplusplus.generator.osm;
import java.util.Map;

/** An explicitly inclined flight is one structure, not two horizontal tunnels. */
record UndergroundSteps(double startBand,double endBand){
    static boolean needsStaticTreads(Map<String,String> tags,boolean hasPlannedFlight){
        if(tags==null || !"steps".equals(tags.get("highway")) || hasPlannedFlight || parse(tags)!=null)
            return false;
        // A multi-floor tag span needs an endpoint-aware flight, never a fake flat stair strip.
        String level=tags.get("level");
        return level==null || !level.contains(";");
    }
    static boolean uphillFollowsWay(Map<String,String> tags){
        String incline=tags==null?"":tags.getOrDefault("incline","").trim();
        if("down".equalsIgnoreCase(incline))return false;
        if("up".equalsIgnoreCase(incline))return true;
        try {
            double percent=Double.parseDouble(incline.replace("%","").trim());
            if(Double.isFinite(percent) && percent!=0)return percent>0;
        } catch(NumberFormatException ignored) {}
        return true; // With no direction tag, retain the OSM way order.
    }
    static UndergroundSteps parse(Map<String,String> tags){
        if(!"steps".equals(tags.get("highway")))return null;
        String[] pair=tags.getOrDefault("level","").split(";",-1);
        if(pair.length!=2)return null;
        double a=-UndergroundPlan.level(pair[0]),b=-UndergroundPlan.level(pair[1]);
        // Level 0 is a real surface landing. A level 0;-1 flight connects the
        // outdoor walk surface to the first underground storey; do not discard it.
        if(a<0 || b<0 || a==b)return null;
        double deep=Math.max(a,b), shallow=Math.min(a,b);
        String incline=tags.getOrDefault("incline","").trim();
        if("up".equalsIgnoreCase(incline))return new UndergroundSteps(deep,shallow);
        if("down".equalsIgnoreCase(incline))return new UndergroundSteps(shallow,deep);
        return null; // conveying direction alone does not prove which endpoint is higher
    }
    static final class Landing {
        double band; int ground; boolean conflict;
        void add(double b,int g){
            if(!(b>0))return;
            if(band>0 && (band!=b || ground!=g))conflict=true;
            band=b;ground=g;
        }
    }
    static UndergroundSteps connected(Map<String,String> tags,Landing a,Landing b){
        if(!"steps".equals(tags.get("highway")) || a.conflict || b.conflict)return null;
        var explicit=parse(tags);
        if(explicit!=null)return (a.band==0 || a.band==explicit.startBand)
                && (b.band==0 || b.band==explicit.endBand)?explicit:null;
        if(a.band==0 || b.band==0 || a.band==b.band)return null;
        String incline=tags.getOrDefault("incline","").trim();
        if(!incline.isEmpty() && !incline.equalsIgnoreCase(a.band>b.band?"up":"down"))return null;
        String[] levels=tags.getOrDefault("level","").split(";",-1);
        if(levels.length>2)return null;
        double first=-UndergroundPlan.level(levels[0]);
        if(first!=a.band && first!=b.band)return null;
        if(levels.length==2){
            double second=-UndergroundPlan.level(levels[1]);
            if(second==first || (second!=a.band && second!=b.band))return null;
        }
        return new UndergroundSteps(a.band,b.band);
    }
    record Flight(int first,int last,double length,double landing,double shift,
            boolean startSurface,boolean endSurface){
        Flight raised(double extra){
            if(extra<0 || length-2*landing-extra<Math.abs(last-first))return null;
            return new Flight(first,last,length,landing,extra,startSurface,endSurface);
        }
        int floor(double along){
            double t=Math.max(0,Math.min(1,(along-landing-(up()?0:shift))/(length-2*landing-shift)));
            return (int)Math.round(first+(last-first)*t);
        }
        boolean up(){return last>first;}
        boolean hasSurfaceEndpoint(){return startSurface||endSurface;}
    }
    Flight plan(int firstGround,int lastGround,double length){
        boolean startSurface=startBand==0,endSurface=endBand==0;
        int first=startSurface?firstGround+1:UndergroundPlan.floor(firstGround,startBand);
        int last=endSurface?lastGround+1:UndergroundPlan.floor(lastGround,endBand);
        int rise=Math.abs(last-first);
        if(!Double.isFinite(length) || rise==0 || length<rise || (last>first)!=(startBand>endBand))return null;
        return new Flight(first,last,length,Math.min(1.5,(length-rise)/2),0,startSurface,endSurface);
    }
}
