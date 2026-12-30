package net.buildtheearth.terraplusplus.generator.osm;
import java.util.Arrays;
public class UndergroundJunctionCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        int[] g={100,100,100}; double[] y={0,0,0},x={0,15./111320,30./111320};
        var j=new UndergroundLinks.Junctions(g);j.anchor(0,96);
        int[] a=j.resolve(g,y,x);check(a[0]==96 && a[1]==100 && a[2]==100);check(g[0]==100);
        int last=84;
        for(int i=0;i<=15;i++){
            var h=UndergroundRoute.nearest(y,x,a,0,i/111320.);
            int floor=UndergroundPlan.floor(h.ground(),1);
            check(floor>=last && floor-last<=1);last=floor;
        }
        check(last==88);
        for(int v:new int[]{96,97}){j=new UndergroundLinks.Junctions(g);j.anchor(1,v);j.anchor(1,193-v);check(Arrays.equals(j.resolve(g,y,x),g));}
        j=new UndergroundLinks.Junctions(g);j.anchor(2,90);check(Arrays.equals(j.resolve(g,y,x),g));
        j=new UndergroundLinks.Junctions(g);j.anchor(1,98);check(Arrays.equals(j.resolve(g,y,x),new int[]{100,98,100}));
        System.out.println(n+" junction checks passed");
    }
}
