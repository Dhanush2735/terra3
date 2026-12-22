package net.buildtheearth.terraplusplus.client;

/** Shared screen-depth mapping for extruded buildings and surface linework. */
final class StudioDepthOrder {
    private StudioDepthOrder(){}
    static float z(StudioCamera camera,StudioCamera.XY point,double height){
        double unit=180.0/(2200.0+Math.hypot(camera.cx,camera.cy));
        return (float)Math.max(1,Math.min(399,200+unit*StudioRoof.depth(camera,point,height)));
    }
}
