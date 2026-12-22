package net.buildtheearth.terraplusplus.client;
public class StudioGapCheck {
    static int count;
    static void test(boolean b){if(!b)throw new AssertionError(count);count++;}
    public static void main(String[] args){
        var c=new StudioCamera(new StudioMap.Point(17,78));c.orbit(0,0,10,0,1);test(c.yaw<0);
        for(int i=0;i<=16;i++){
            c.spacing=1+i*.25;test(c.depth(-12)==-12&&c.depth(0)==0);
            for(int j=1;j<=12;j++){
                c.layer=j;int y=-4-j*8;test(c.includes(y)&&!c.includes(y-8));test(c.depth(y)-c.depth(y-8)==8*c.spacing);
            }
        }
        var p=new StudioCamera.XY(0,0);var q=new StudioCamera.XY(10,0);
        for(int dir:new int[]{1,-1}){
            var s=new StudioPassage.Span(p,q,-16+dir*4,-16-dir*4,0,1);
            test(s.visible(-1,3)==null);test(s.visible(-1,1).b().x()==5||s.visible(-1,1).a().x()==5);
            test(s.visible(-1,2).b().x()==5||s.visible(-1,2).a().x()==5);
        }
        System.out.println(count+" spacing, isolation, staircase and rotation checks passed");
    }
}
