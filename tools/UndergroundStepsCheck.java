package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;
public class UndergroundStepsCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    static void bank(String direction,double y,double x,double y2,double x2,int start,int end){
        var t=Map.of("highway","steps","level","-6;-4","incline",direction,"layer","-6","indoor","yes","conveying","yes");
        var a=UndergroundSteps.parse(t);
        double length=UndergroundLinks.metres(y,x,y2,x2);
        var f=a.plan(80,80,length);
        check(f!=null); check(f.first()==start && f.last()==end);
        check(f.up()==direction.equals("up"));
        check(f.floor(1)==start && f.floor(length-1)==end);
        check(UndergroundRoute.band(t)==a.startBand());
        int changes=0,largest=0,prev=start;
        for(int i=1;i<=Math.ceil(length);i++){
            int value=f.floor(i);int step=Math.abs(value-prev);changes+=step;largest=Math.max(step,largest);prev=value;
        }
        check(changes==16 && largest==1);
        check(a.plan(80,80,12)==null);
        System.out.printf("%s %.2fm Y%d -> %d; summed rise/fall %d, max step %d%n",direction,length,start,end,changes,largest);
    }
    public static void main(String[] args){
        check(UndergroundSteps.uphillFollowsWay(Map.of("incline","up")));
        check(!UndergroundSteps.uphillFollowsWay(Map.of("incline","down")));
        check(UndergroundSteps.uphillFollowsWay(Map.of("incline","12%")));
        check(!UndergroundSteps.uphillFollowsWay(Map.of("incline","-12%")));
        check(UndergroundSteps.uphillFollowsWay(Map.of()));
        var surfaceUp=UndergroundSteps.parse(Map.of("highway","steps","level","0;-1","layer","-1","incline","up","tunnel","yes"));
        check(surfaceUp!=null && surfaceUp.startBand()==1 && surfaceUp.endBand()==0);
        var surfaceFlight=surfaceUp.plan(278,278,30);
        check(surfaceFlight!=null && surfaceFlight.first()==266 && surfaceFlight.last()==279);
        check(!surfaceFlight.startSurface() && surfaceFlight.endSurface() && surfaceFlight.hasSurfaceEndpoint());
        check(surfaceFlight.floor(0)==266 && surfaceFlight.floor(30)==279 && surfaceFlight.up());
        check(!UndergroundClearance.opensSurfacePortal(surfaceFlight.hasSurfaceEndpoint(),surfaceFlight.floor(0)+5,278));
        check(UndergroundClearance.opensSurfacePortal(surfaceFlight.hasSurfaceEndpoint(),surfaceFlight.floor(30)+5,278));
        var surfaceDown=UndergroundSteps.parse(Map.of("highway","steps","level","0;-1","layer","-1","incline","down"));
        var downFlight=surfaceDown.plan(278,278,30);
        check(downFlight!=null && downFlight.startSurface() && !downFlight.endSurface());
        check(downFlight.first()==279 && downFlight.last()==266 && !downFlight.up());
        check(!UndergroundSteps.needsStaticTreads(Map.of("highway","steps","level","0;-1","incline","up"),false));
        check(UndergroundSteps.needsStaticTreads(Map.of("highway","steps","level","0;-1","incline","up"),true)==false);
        check(UndergroundSteps.needsStaticTreads(Map.of("highway","steps","level","-1","layer","-4","incline","up"),false));
        check(!UndergroundSteps.needsStaticTreads(Map.of("highway","steps","level","-2;-1","incline","up"),false));
        check(!UndergroundSteps.needsStaticTreads(Map.of("highway","steps","level","-2;0","incline","down"),false));
        check(!UndergroundSteps.needsStaticTreads(Map.of("highway","footway","level","-1"),false));
        check(!UndergroundSteps.needsStaticTreads(Map.of("highway","steps","level","-1"),true));
        bank("down",51.5125381,-.0885219,51.5123396,-.0883538,44,28);
        bank("up",51.5123507,-.0883201,51.5125491,-.0884881,28,44);
        check(UndergroundSteps.parse(Map.of("highway","steps","level","-2;-1"))==null);
        check(UndergroundSteps.parse(Map.of("highway","footway","level","-2;-1","incline","up"))==null);
        check(UndergroundSteps.parse(Map.of("highway","steps","level","-1;0","incline","up"))!=null);
        check(UndergroundSteps.parse(Map.of("highway","steps","level","-1.5;-3","incline","up")).startBand()==3);
        check(UndergroundSteps.parse(Map.of("highway","steps","level","-2;-2","incline","down"))==null);
        System.out.println(n+" step checks passed");
    }
}
