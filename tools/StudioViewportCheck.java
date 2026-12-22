package net.buildtheearth.terraplusplus.client;
public class StudioViewportCheck {
    static int n;
    static void check(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        var m=new StudioMap();m.resize(700,400);check(!m.detail());m.zoomAt(350,200,4096);check(m.detail());m.reset();check(!m.detail());
        for(double lat:new double[]{-89,0,28.63,51.5,89})for(double lon:new double[]{-179.999,77,179.999}){
            var c=new StudioCamera(new StudioMap.Point(lat,lon));var v=StudioViewport.of(c,700,400);
            check(v.south()<=lat&&v.north()>=lat&&v.west()<=lon&&v.east()>=lon);
            check(v.covers(v));check(v.west()>=-180&&v.east()<=180);
            c.scale=2;check(v.covers(StudioViewport.of(c,700,400)));
            c.move(0,4000);check(!v.covers(StudioViewport.of(c,700,400)));
            c.pitch=Math.toRadians(89);c.yaw=.51;var r=StudioViewport.of(c,700,400);
            check(r.north()-r.south()<=.016001&&r.east()-r.west()<=.016001);
        }
        var ring=new StudioCamera.XY[]{new StudioCamera.XY(0,0),new StudioCamera.XY(10,0),new StudioCamera.XY(10,10),new StudioCamera.XY(0,10)};
        check(StudioViewport.contains(ring,5,5));check(!StudioViewport.contains(ring,11,5));check(!StudioViewport.contains(ring,5,-1));
        System.out.println(n+" viewport checks passed");
    }
}
