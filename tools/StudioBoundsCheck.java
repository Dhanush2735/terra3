package net.buildtheearth.terraplusplus.client;
import java.util.*;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;
public class StudioBoundsCheck {
    public static void main(String[] args){
        var c=new StudioCamera(new StudioMap.Point(28,77));var rnd=new Random(451);
        var grid=new StudioTerrain(8,0,0,4000,4000,(x,y)->x*.13-y*.08);
        int visible=0,skipped=0;
        for(int i=0;i<20000;i++){
            c.terrain=i%2==0?grid:null;c.setTilt(i%90);c.yaw=rnd.nextDouble()*6.28;c.scale=.04+6*rnd.nextDouble();
            c.cx=rnd.nextDouble()*100;c.cy=rnd.nextDouble()*100;
            var v=StudioBounds.View.of(c,428,184);double x=rnd.nextDouble()*2000-1000,y=rnd.nextDouble()*2000-1000;
            double floor=i%3==0?-120:0,top=floor+rnd.nextDouble()*220;
            var points=new XY[]{new XY(x,y),new XY(x+80,y+20),new XY(x-30,y+140)};
            boolean render=v.visible(StudioBounds.of(points),floor,top);if(!render)skipped++;
            for(var p:points)for(double h:new double[]{floor,(floor+top)/2,top}){
                var q=c.project(p,c.relief(p)+h);
                if(Math.abs(q.x())<=214&&Math.abs(q.y())<=92){visible++;if(!render)throw new AssertionError(i);}
            }
        }
        if(visible==0||skipped==0)throw new AssertionError();
        var roof=new StudioRoof(Collections.singletonList(new XY[]{new XY(0,0),new XY(1,0),new XY(0,1)}));
        if(!StudioOverlap.resolve(List.of(List.of(roof),List.of(roof),List.of()),()->false).isEmpty())throw new AssertionError();
        System.out.println("20000 synthetic bounds cases: "+visible+" visible probes retained, "+skipped+" offscreen candidates culled; cancelled overlap passed");
    }
}
