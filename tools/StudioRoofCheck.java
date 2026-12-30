package net.buildtheearth.terraplusplus.client;
import java.util.*;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;
public class StudioRoofCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    static void area(StudioRoof mesh,double expected){double sum=0;for(var q:mesh.roof)sum+=(q.b().x()-q.a().x()+q.c().x()-q.d().x())*(q.c().y()-q.a().y())*.5;check(Math.abs(sum-expected)<1e-6);}
    public static void main(String[] args){
        XY[] outer={new XY(0,0),new XY(10,0),new XY(10,10),new XY(0,10),new XY(0,0)};
        XY[] hole={new XY(2,2),new XY(5,2),new XY(5,6),new XY(2,6)};
        var m=new StudioRoof(List.of(outer,hole));area(m,88);check(!m.contains(3,4));check(m.contains(8,4));
        Collections.reverse(Arrays.asList(outer));area(new StudioRoof(List.of(outer,hole)),88);
        area(new StudioRoof(Collections.singletonList(new XY[]{new XY(0,0),new XY(8,0),new XY(8,8),new XY(4,4),new XY(0,8)})),48);
        area(new StudioRoof(Collections.singletonList(new XY[]{new XY(0,0),new XY(4,0),new XY(0,4)})),8);
        var cam=new StudioCamera(new StudioMap.Point(0,0));
        for(int a=0;a<90;a++){cam.setTilt(a);check(StudioRoof.depth(cam,outer[0],10)>StudioRoof.depth(cam,outer[0],0));}
        System.out.println(n+" roof checks passed");
    }
}
