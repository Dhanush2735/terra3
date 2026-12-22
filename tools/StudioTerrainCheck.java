package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;
public class StudioTerrainCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        var c=new StudioCamera(new StudioMap.Point(28,77));
        var t=new StudioTerrain(48,0,0,1200,1200,(x,y)->-50+.1*x+.05*y);
        c.terrain=t;check(t.base==-50);check(t.at(new XY(500,0))==0);check(Double.isNaN(t.at(new XY(601,0))));
        for(int i=-20;i<=20;i++){
            var p=new XY(i*13.4,i*8.5);check(Math.abs(t.at(p)-(-50+.1*p.x()+.05*p.y()))<1e-6);
            for(int pitch:new int[]{0,20,45,65}){
                c.setTilt(pitch);c.yaw=.81;c.scale=.44;
                var q=c.project(p,c.relief(p));var hit=c.ground(q.x(),q.y());
                check(Math.hypot(hit.x()-p.x(),hit.y()-p.y())<.002);
            }
        }
        var missing=new StudioTerrain(4,0,0,100,100,(x,y)->Double.NaN);check(Double.isNaN(missing.base));
        c.terrain=null;check(c.relief(new XY(10,10))==0);
        System.out.println(n+" terrain checks passed");
    }
}
