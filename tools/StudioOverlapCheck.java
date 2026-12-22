package net.buildtheearth.terraplusplus.client;
import java.util.*;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;
public class StudioOverlapCheck {
    static int n;
    static XY[] box(double x,double y,double w,double h){return new XY[]{new XY(x,y),new XY(x+w,y),new XY(x+w,y+h),new XY(x,y+h)};}
    static StudioRoof rect(double x,double w){return new StudioRoof(Collections.singletonList(box(x,0,w,10)));}
    static void test(List<StudioRoof> o,List<StudioRoof> m,List<StudioRoof> v,StudioRoof... hidden){
        if(!StudioOverlap.resolve(List.of(o,m,v)).equals(Set.of(hidden)))throw new AssertionError(n);n++;
    }
    public static void main(String[] args){
        var o=rect(0,10);var m=rect(0,10);var v=rect(0,10);List<StudioRoof> none=List.of();
        test(List.of(o),List.of(m),List.of(v),m,v);test(none,List.of(m),List.of(v),m);test(none,List.of(m),none);
        test(List.of(o),List.of(rect(10,10),rect(9,10),rect(4.1,10)),none);
        test(List.of(rect(0,3),rect(7,3)),List.of(m),none,m);
        test(List.of(rect(0,4),rect(0,4)),List.of(m),none);
        test(List.of(o,m,v),none,none);
        var court=new StudioRoof(List.of(box(-5,-5,20,20),box(-1,-1,12,12)));test(List.of(court),List.of(m),none);
        test(List.of(rect(-2000,4000)),List.of(m),none,m);
        test(List.of(o),List.of(rect(-2000,4000)),none);
        test(List.of(rect(0,6)),List.of(rect(6,4)),List.of(v),v);
        for(int i=-100;i<=100;i++){var a=rect(i*7,10);var b=rect(i*7+3,10);test(List.of(a),List.of(b),none,b);}
        System.out.println(n+" overlap checks passed");
    }
}
