package net.buildtheearth.terraplusplus.generator.osm;
import java.nio.file.*;
import java.util.*;
public class UndergroundGradeCheck {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception {
        int[] bed=Arrays.stream(Files.readString(Path.of("tools/NW81_bed_profile.txt")).trim().split(" +")).mapToInt(Integer::parseInt).toArray();
        check(bed.length==317);
        double[] lat={0,0},lon={0,516./111320};int[] ground={68,68};
        check(UndergroundGrade.sample(lat,lon,ground,3.5,(y,x,b)->b)==null);
        check(UndergroundGrade.cover(56,53,5,1)==45);
        check(UndergroundGrade.cover(48,53,5,2)==37);
        var profile=UndergroundGrade.sample(lat,lon,ground,3.5,(y,x,b)->{
            int i=(int)Math.round(x*111320)-100;return i<0||i>=bed.length?b:bed[i];});
        int prev=56,old=0,gaps=0,maxStep=0,minCover=999;
        for(int m=0;m<=516;m++){
            int top=m>=100&&m<417?bed[m-100]:68;
            if(56+5>=top)old++;
            int floor=UndergroundGrade.cover(UndergroundPlan.floor(profile.reference(m),1),top,5,1);
            minCover=Math.min(minCover,top-floor-5);
            if(floor+5>=top)gaps++;
            maxStep=Math.max(maxStep,Math.abs(floor-prev));prev=floor;
        }
        System.out.printf("NW81 bed replay: old skips %d; new skips %d; max step %d; minimum cover %d%n",old,gaps,maxStep,minCover);
        check(old==317 && gaps==0 && minCover>=3 && maxStep<=1);
    }
}
