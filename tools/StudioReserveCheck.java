package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.config.*;
import com.mojang.serialization.JsonOps;
public class StudioReserveCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    static double[][] box(double x,double y,double size){return new double[][]{{y,x},{y,x+size},{y+size,x+size},{y+size,x},{y,x}};}
    public static void main(String[] args){
        for(int i=0;i<50;i++){
            double x=77+i*.1,y=28+i*.1;var e=new StudioEdits();e.exclude(55,true);e.reserve(55,box(x,y,.001));
            var p=WorldWayPatch.parse(e.exportJson());var ops=JsonOps.INSTANCE;
            var q=WorldWayPatch.CODEC.parse(ops,WorldWayPatch.CODEC.encodeStart(ops,p).result().orElseThrow()).result().orElseThrow();
            check(q.hasReserve(55));check(q.replaces(box(x,y,.001)));check(q.replaces(box(x+.0003,y,.001)));
            check(!q.replaces(box(x+.0005,y,.001)));check(!q.replaces(box(x+.001,y,.001)));check(!q.replaces(box(x,y,.01)));
            check(!WorldWayPatch.EMPTY.replaces(box(x,y,.001)));e.exclude(55,false);check(e.isEmpty());e.exclude(55,true);check(!WorldWayPatch.parse(e.exportJson()).hasReserve(55));
            e.reserve(55,box(x,y,.001));e.reset(55);check(e.isEmpty());
        }
        System.out.println(n+" replacement guard checks passed");
    }
}
