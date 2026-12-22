package net.buildtheearth.terraplusplus.generator.osm;
public class UndergroundCrossingCheck {
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        var p=new UndergroundCrossing(100);
        for(int i=43;i<=57;i++)p.reserve(i,60,60);
        check(p.finish());check(p.offset(0)==0 && p.offset(100)==0);
        for(int i=43;i<=57;i++)check(60+p.offset(i)==67);
        for(int i=1;i<=100;i++)check(Math.abs(p.offset(i)-p.offset(i-1))<=1);
        var shortPath=new UndergroundCrossing(20);shortPath.reserve(10,60,60);check(!shortPath.finish());
        var above=new UndergroundCrossing(80);above.reserve(40,65,60);check(above.finish() && above.offset(40)==2);
        var safe=new UndergroundCrossing(80);safe.reserve(40,52,60);check(safe.finish() && safe.offset(40)==0);
        check(p.validate(0,0,0,100./111320,2.5,60,(y,x,f)->true));
        check(!p.validate(0,0,0,100./111320,2.5,60,(y,x,f)->y*111320<2.4));
        check(!p.validate(0,0,0,100./111320,2.5,60,(y,x,f)->y*111320> -2.4));
        check(!p.validate(0,0,0,100./111320,2.5,60,(y,x,f)->f!=62));
        check(UndergroundCrossing.separate(67,60,5));
        check(!UndergroundCrossing.separate(67,60,6));
        check(!UndergroundCrossing.separate(67,72,5));
        check(UndergroundCrossing.separate(67,73,5));
        System.out.println("128 overpass assertions passed");
    }
}
