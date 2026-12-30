package net.buildtheearth.terraplusplus.client;
import java.util.Map;
public class StudioAboveCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        for(double lat:new double[]{17.446013,28.63,-45,70}){
            var c=new StudioCamera(new StudioMap.Point(lat,78.545158));c.scale=c.coverScale(414,186);
            var plan=StudioTiles.plan(c,414,186);
            for(int x=-207;x<=207;x+=9)for(int y=-93;y<=93;y+=6)check(plan.contains(StudioTiles.focus(c.geo(x,y))));
            for(int a=0;a<360;a+=15){c.yaw=Math.toRadians(a);var p=c.project(new StudioCamera.XY(0,-1),0);
                check(Math.abs(p.x()-c.scale*c.northX())<1e-7&&Math.abs(p.y()-c.scale*c.northY())<1e-7);}
            for(int i=1;i<=3;i++){c.above=i;check(c.includes(i*8)&&!c.includes(0)&&!c.includes(i*8+8));}
        }
        check(StudioStyle.elevated("ROAD",Map.of("bridge","yes"),0)==8);
        check(StudioStyle.elevated("RAILWAY",Map.of("layer","3"),0)==24);
        var base=Map.<String,String>of("highway","rail","layer","1");var edits=new StudioEdits();
        edits.edit(91,base,"layer","4");var changed=edits.resolve(91,base);
        check(StudioStyle.elevated("RAILWAY",changed,1)==32);
        check(StudioAboveLevels.includes(32,4)&&!StudioAboveLevels.includes(8,4));
        check(StudioStyle.elevated("BRIDGE",Map.of(),2)==16);
        check(StudioStyle.elevated("BUILDING",Map.of("layer","2"),0)==16);
        check(StudioStyle.elevated("BUILDING_PART",Map.of("layer","3"),0)==24);
        check(StudioStyle.elevated("BUILDING",Map.of("layer","-1"),0)==0);
        var buildingTags=Map.<String,String>of("building","transportation","layer","1");
        edits.edit(92,buildingTags,"layer","2");
        check(StudioStyle.elevated("BUILDING",edits.resolve(92,buildingTags),0)==16);
        for(int page=0;page<StudioAboveLevels.PAGE_COUNT;page++){
            check(StudioAboveLevels.value(page,0)==0);
            for(int slot=1;slot<=StudioAboveLevels.PER_PAGE;slot++){
                int level=StudioAboveLevels.value(page,slot);check(level==page*4+slot&&level<=StudioAboveLevels.MAX);
                check(StudioAboveLevels.includes(level*8,level));
                if(level>1)check(!StudioAboveLevels.includes(level*8,level-1));
            }
        }
        check(StudioAboveLevels.value(0,1)==1&&StudioAboveLevels.value(0,4)==4);
        check(StudioAboveLevels.value(StudioAboveLevels.PAGE_COUNT-1,4)==60);
        check(StudioAboveLevels.page(0,-1)==0&&StudioAboveLevels.page(0,1)==1);
        check(StudioAboveLevels.page(StudioAboveLevels.PAGE_COUNT-1,1)==StudioAboveLevels.PAGE_COUNT-1);
        var nav=new StudioCamera(new StudioMap.Point(17.4,78.5));
        check(nav.northUp(Math.toRadians(3)));
        nav.yaw=Math.toRadians(90);check(!nav.northUp(Math.toRadians(3)));
        nav.yaw=0;nav.setTilt(65);check(!nav.northUp(Math.toRadians(3)));
        nav.scale=.05;nav.orbit(0,0,0,0,.1);check(Math.abs(nav.scale-.008)<1e-9);
        System.out.println(n+" viewport coverage, north, positive layers and zoom-transition guard checks passed");
    }
}
