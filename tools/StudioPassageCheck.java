package net.buildtheearth.terraplusplus.client;
import java.util.Map;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;
public class StudioPassageCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        XY[] points={new XY(0,0),new XY(0,3),new XY(4,3),new XY(4,3)};
        for(String direction:new String[]{"up","down"}){
            var path=StudioPassage.make(points,2,-12,"FOOTWAY",Map.of("highway","steps","level","-1;-2","incline",direction));
            check(path.spans().size()==2);check(path.low()==-20&&path.high()==-9);
            var first=path.spans().get(0);check(first.start()==(direction.equals("up")?-20:-12));
            check(first.end()==path.spans().get(1).start());check(first.nx()==-1&&first.ny()==0);
            for(int cut=-1;cut>=-96;cut--){
                double length=0;
                for(var s:path.spans()){
                    var t=s.clip(cut);if(t==null)continue;
                    check(t.start()<=cut&&t.end()<=cut);
                    length+=Math.hypot(t.a().x()-t.b().x(),t.a().y()-t.b().y());
                }
                check(Math.abs(length-7*Math.min(1,Math.max(0,(cut+20)/8.)))<1e-8);
            }
        }
        for(int i=0;i<96;i++)check(StudioPassage.slider(i/95.)==-i-1);
        check(StudioPassage.slider(-1)==-1&&StudioPassage.slider(2)==-96);
        for(int i=1;i<=4;i++)check(StudioPassage.preset(i)==1-8*i);
        var rail=StudioPassage.make(points,4,-20,"RAILWAY",Map.of());
        check(rail.rail()&&rail.wall()==5);check(rail.spans().get(0).clip(-21)==null);
        check(rail.spans().get(0).clip(-20)!=null);
        System.out.println(n+" underground passage and slider checks passed");
    }
}
