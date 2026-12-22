package net.buildtheearth.terraplusplus.client;
public class StudioDepthOrderCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        var c=new StudioCamera(new StudioMap.Point(28.6329,77.2196));
        for(double yaw=0;yaw<Math.PI*2;yaw+=Math.PI/8)for(double pitch:new double[]{0,.35,1.06}){
            c.yaw=yaw;c.pitch=pitch;c.cx=200;c.cy=-90;
            for(var p:new StudioCamera.XY[]{new StudioCamera.XY(0,0),new StudioCamera.XY(45,-80),new StudioCamera.XY(-220,140)}){
                for(double h:new double[]{-16,0,8,24,60}){
                    double unit=180.0/(2200.0+Math.hypot(c.cx,c.cy));
                    float expected=(float)Math.max(1,Math.min(399,200+unit*StudioRoof.depth(c,p,h)));
                    check(Math.abs(StudioDepthOrder.z(c,p,h)-expected)<1e-6);
                }
            }
        }
        System.out.println(n+" terrain, yaw, tilt and elevation depth-order checks passed");
    }
}
