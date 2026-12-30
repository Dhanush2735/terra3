package net.buildtheearth.terraplusplus.client;

/** Conservative projection of a local bounding box. Include the entire relief
 * range and maximum stroke radius, so clipping cannot cut an approaching roof. */
record StudioBounds(double x,double y,double rx,double ry){
    static StudioBounds of(StudioCamera.XY[] points){
        double l=Double.POSITIVE_INFINITY,r=-l,t=l,b=-l;
        for(var p:points){l=Math.min(l,p.x());r=Math.max(r,p.x());t=Math.min(t,p.y());b=Math.max(b,p.y());}
        return new StudioBounds((l+r)*.5,(t+b)*.5,(r-l)*.5,(b-t)*.5);
    }
    // Orthographic camera: use screen extent, not distance to the centre.
    boolean tiny(double scale,double rise){
        return (2*Math.hypot(rx,ry)+rise)*scale<.65;
    }
    static boolean drawWalls(double scale,double pitch,double height){
        return height*scale*Math.sin(pitch)>=.35;
    }
    record View(double cx,double cy,double cos,double sin,double tilt,double rise,double w,double h,double low,double high){
        static View of(StudioCamera camera,int width,int height){
            var g=camera.terrain;
            boolean relief=g!=null&&Double.isFinite(g.base);
            return new View(camera.cx,camera.cy,Math.cos(camera.yaw),Math.sin(camera.yaw),Math.cos(camera.pitch),Math.sin(camera.pitch),
                (width*.5+63)/camera.scale,(height*.5+63)/camera.scale,relief?g.min-g.base:0,relief?g.max-g.base:0);
        }
        boolean visible(StudioBounds b,double floor,double top){
            double x=b.x-cx,y=b.y-cy;
            if(Math.abs(x*cos-y*sin)>w+Math.abs(cos)*b.rx+Math.abs(sin)*b.ry)return false;
            double mid=(x*sin+y*cos)*tilt,half=(Math.abs(sin)*b.rx+Math.abs(cos)*b.ry)*tilt;
            return mid-half-(top+high)*rise<=h&&mid+half-(floor+low)*rise>=-h;
        }
    }
}
