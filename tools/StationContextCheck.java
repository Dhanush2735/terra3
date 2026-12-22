package net.buildtheearth.terraplusplus.generator.osm;
import java.awt.geom.*;
import java.util.*;
import java.nio.file.*;
public class StationContextCheck {
    static int checks;
    static void check(boolean ok){if(!ok)throw new AssertionError(checks);checks++;}
    static boolean match(UndergroundRoute.Kind k,String type,double[] lat,double[] lon,Area a){
        return UndergroundRoute.associated(k,Map.of("layer","-4","level","-1"),type,lat,lon,a);
    }
    public static void main(String[] args)throws Exception{
        var path=UndergroundRoute.Kind.PATH;
        Area a=new Area(new Rectangle2D.Double(0,0,10,10));
        double[] lat={5,5},lon={1,9};
        check(match(path,"train_station",lat,lon,a));
        check(!match(path,"train_station",lat,new double[]{-1,11},a));
        check(!match(UndergroundRoute.Kind.WATER,"train_station",lat,lon,a));
        check(!match(UndergroundRoute.Kind.ROAD,"train_station",lat,lon,a));
        check(match(UndergroundRoute.Kind.RAIL,"train_station",lat,lon,a));
        check(match(UndergroundRoute.Kind.PLATFORM,"train_station",lat,lon,a));
        check(match(UndergroundRoute.Kind.ROAD,"parking",lat,lon,a));
        a.subtract(new Area(new Rectangle2D.Double(4,4,2,2)));
        check(!match(path,"train_station",lat,lon,a));
        var tags=Map.of("layer","-4","level","-1");
        check(UndergroundRoute.band(tags)==4);check(UndergroundRoute.mappedBand(tags)==4);
        check(UndergroundRoute.mappedBand(Map.of("level","-1;-2"))==2);
        double[] room={2};
        check(UndergroundRoute.sharedInterior(UndergroundRoute.Kind.PLATFORM,2,room,255,275));
        check(!UndergroundRoute.sharedInterior(path,1,room,263,275));
        check(!UndergroundRoute.sharedInterior(UndergroundRoute.Kind.WATER,2,room,255,275));
        check(!UndergroundRoute.sharedInterior(UndergroundRoute.Kind.PLATFORM,2,room,256,275));
        check(UndergroundRoute.sharedInterior(UndergroundRoute.Kind.RAIL,2,room,255,275));
        if(args.length==1){
            var polygon=new Path2D.Double();
            for(String line:Files.readAllLines(Path.of(args[0]))){
                String[] row=line.split(" ");double[] x=new double[row.length-1],y=x.clone();
                for(int i=1;i<row.length;i++){String[] xy=row[i].split(",");x[i-1]=Double.parseDouble(xy[0]);y[i-1]=Double.parseDouble(xy[1]);}
                if(row[0].equals("1158884368")){polygon.moveTo(x[0],y[0]);for(int i=1;i<x.length;i++)polygon.lineTo(x[i],y[i]);polygon.closePath();}
                else {check(match(row[0].equals("660097249")?UndergroundRoute.Kind.PLATFORM:path,"train_station",y,x,new Area(polygon)));System.out.println(row[0]+" contained");}
            }
        }
        System.out.println(checks+" station checks passed");
    }
}
