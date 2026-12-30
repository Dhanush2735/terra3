package net.buildtheearth.terraplusplus.generator.osm;
import java.nio.file.*;
// OSM contributors, ODbL: relation 8104234 outer, ways 150893513 and 42366122.
public class UndergroundBankCheck {
    static double[][] read(String line){
        String[] points=line.split(" ");double[][] a=new double[2][points.length];
        for(int i=0;i<points.length;i++)for(int j=0;j<2;j++)a[j][i]=Double.parseDouble(points[i].split(",")[j]);
        return a;
    }
    public static void main(String[] args)throws Exception{
        var lines=Files.readAllLines(Path.of("tools/bank_tracks.txt"));var p=read(lines.get(0));int[] pg=new int[p[0].length];
        for(int side=1;side<=2;side++){
            var a=read(lines.get(side));int[] g=new int[a[0].length];
            if(!UndergroundLinks.adjacent(a[0],a[1],g,p[0],p[1],pg))throw new AssertionError();
            int samples=0;
            for(int i=1;i<g.length;i++){
                int n=(int)Math.ceil(UndergroundLinks.metres(a[0][i-1],a[1][i-1],a[0][i],a[1][i]));
                for(int k=0;k<n;k++){
                    double t=(double)k/n;
                    double d=UndergroundRoute.nearest(p[0],p[1],pg,a[0][i-1]*(1-t)+a[0][i]*t,a[1][i-1]*(1-t)+a[1][i]*t).distance();
                    if(d>10)continue;
                    if(UndergroundLinks.transition(60,52,d,10,16)!=52)throw new AssertionError();samples++;
                }
            }
            if(samples<50)throw new AssertionError();System.out.println((side==1?"east":"west")+" matched samples "+samples);
        }
    }
}
