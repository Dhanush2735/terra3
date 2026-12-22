package net.buildtheearth.terraplusplus.client;

/** A bounded request window, never a restriction on how far the user can pan. */
record StudioViewport(double south,double north,double west,double east) {
    static StudioViewport of(StudioCamera c,int width,int height) {
        var p=c.geo(0,0);
        double dx=0,dy=0;
        for(int x:new int[]{-width,width})for(int y:new int[]{-height,height}){
            var corner=c.inverse(x*.5,y*.5);
            dx=Math.max(dx,Math.abs(corner.x()-c.cx));dy=Math.max(dy,Math.abs(corner.y()-c.cy));
        }
        double a=Math.min(.008,Math.max(.0005,dy*1.25/111320));
        double b=Math.min(.008,Math.max(.0005,dx*1.25/c.east));
        return new StudioViewport(Math.max(-89.999999,p.lat()-a),Math.min(89.999999,p.lat()+a),
            Math.max(-179.999999,p.lon()-b),Math.min(179.999999,p.lon()+b));
    }
    boolean covers(StudioViewport v){
        double a=(v.north-v.south)*.09,b=(v.east-v.west)*.09;
        return south<=v.south+a&&north>=v.north-a&&west<=v.west+b&&east>=v.east-b;
    }
    static boolean contains(StudioCamera.XY[] ring,double x,double y){
        boolean inside=false;
        for(int i=0,j=ring.length-1;i<ring.length;j=i++){
            var a=ring[i];var b=ring[j];
            if((a.y()>y)!=(b.y()>y)&&x<(b.x()-a.x())*(y-a.y())/(b.y()-a.y())+a.x())inside=!inside;
        }
        return inside;
    }
}
