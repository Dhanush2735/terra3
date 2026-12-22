package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.generator.osm.StudioDepth;
import java.awt.geom.*;
import java.nio.file.*;
import java.util.*;
public class StudioDepthCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    static void close(double a,double b){check(Math.abs(a-b)<1e-5);}
    public static void main(String[] args)throws Exception{
        var c=new StudioCamera(new StudioMap.Point(28,77));
        c.terrain=new StudioTerrain(48,0,0,1200,1200,(x,y)->200+x*.1+y*.05);
        var pts=new StudioCamera.XY[]{new StudioCamera.XY(-100,0),new StudioCamera.XY(100,100),new StudioCamera.XY(0,0)};
        close(c.foundation(pts,false),15);close(c.foundation(pts,true),-10);
        for(int a=0;a<=89;a++){
            c.cx=c.cy=0;c.yaw=.12;c.scale=.7;c.setTilt(a);
            var pivot=c.ground(10,1);var z=c.relief(pivot);c.orbit(10,1,15,-4,1.12);
            var q=c.project(pivot,z);close(q.x(),10);close(q.y(),1);
            for(var p:pts){var v=c.project(p,22);var hit=c.atHeight(v.x(),v.y(),22);close(hit.x(),p.x());close(hit.y(),p.y());}
        }
        check(Arrays.equals(StudioDepth.rooms(Map.of("layer","-2","building:levels:underground","2")),new double[]{2}));
        check(Arrays.equals(StudioDepth.rooms(Map.of("level","-1;-2")),new double[]{2,1}));
        check(Arrays.equals(StudioDepth.basements(Map.of("building:levels","3","building:levels:underground","2")),new double[]{1}));
        var polygon=new Path2D.Double();
        for(String line:Files.readAllLines(Path.of("tools/rajiv_chowk_osm.txt"))){
            String[] row=line.split(" ");double[] x=new double[row.length-1],y=x.clone();
            for(int i=1;i<row.length;i++){String[] xy=row[i].split(",");x[i-1]=Double.parseDouble(xy[0]);y[i-1]=Double.parseDouble(xy[1]);}
            if(row[0].equals("1158884368")){polygon.moveTo(x[0],y[0]);for(int i=1;i<x.length;i++)polygon.lineTo(x[i],y[i]);polygon.closePath();continue;}
            boolean platform=row[0].equals("660097249");var tags=Map.of("layer","-4","level",platform?"-2":"-1");
            check(StudioDepth.inside(platform?"PLATFORM":"FOOTWAY",tags,"train_station",y,x,new Area(polygon)));
            close(StudioDepth.floor(StudioDepth.band(tags)),-36);close(StudioDepth.floor(StudioDepth.mapped(tags)),platform?-20:-12);
        }
        System.out.println(n+" foundation, projection and preview depth checks passed");
    }
}
