package net.buildtheearth.terraplusplus.client;

/** Orthographic local tangent plane. x east, y south, altitude positive up. */
final class StudioCamera {
    record XY(double x,double y) {}
    final StudioMap.Point origin;
    final double east;
    StudioTerrain terrain;
    int above;
    double coverScale(int width,int height){return Math.max(.04,Math.min(16,Math.max(width/(east*.0178),height/(111320*.0178))));}
    double northX(){return Math.sin(yaw);}
    double northY(){return -Math.cos(yaw);}
    int layer; // zero shows every floor below the cut
    double spacing=1;
    boolean includes(double floor){return floor>=0?(StudioAboveLevels.includes(floor,above)):layer==0||Math.max(1,(int)Math.floor(-floor/8))==layer;}
    double depth(double floor){return floor>=0?floor:floor+Math.min(0,floor+12)*(spacing-1);}
    double shift(double floor){return depth(floor)-floor;}

    double relief(XY p){return terrain==null?0:terrain.offset(p);}
    double foundation(XY[] ring,boolean buried){
        if(terrain==null)return 0;
        double base=buried?Double.POSITIVE_INFINITY:Double.NEGATIVE_INFINITY;
        for(var p:ring){double z=terrain.at(p);if(Double.isFinite(z))base=buried?Math.min(z,base):Math.max(z,base);}
        return Double.isFinite(base)?base-terrain.base:0;
    }
    XY atHeight(double x,double y,double h){return inverse(x,y+scale*h*Math.sin(pitch));}
    XY ground(double x,double y){return terrain==null?inverse(x,y):terrain.ground(this,x,y);}
    StudioMap.Point location(XY p){return new StudioMap.Point(Math.min(90,Math.max(-90,origin.lat()-p.y/111320)),wrap(origin.lon()+p.x/east));}
    double cx,cy,scale=1,yaw,pitch;
    StudioCamera(StudioMap.Point origin){
        this.origin=origin;
        east=111320*Math.max(.001,Math.cos(Math.toRadians(origin.lat())));
    }
    private static double wrap(double a){return a-360*Math.floor((a+180)/360);}
    XY local(double lat,double lon){return new XY(wrap(lon-origin.lon())*east,(origin.lat()-lat)*111320);}
    StudioMap.Point geo(double x,double y){XY p=inverse(x,y);return new StudioMap.Point(
        Math.min(90,Math.max(-90,origin.lat()-p.y/111320)),wrap(origin.lon()+p.x/east));}
    XY project(XY p,double height){
        double u=p.x-cx,v=p.y-cy;
        return new XY(scale*(u*Math.cos(yaw)-v*Math.sin(yaw)),scale*((u*Math.sin(yaw)+v*Math.cos(yaw))*Math.cos(pitch)-height*Math.sin(pitch)));
    }
    static double distance(double x,double y,XY a,XY b){
        double dx=b.x-a.x,dy=b.y-a.y,len=dx*dx+dy*dy;
        double t=len==0?0:Math.max(0,Math.min(1,((x-a.x)*dx+(y-a.y)*dy)/len));
        return Math.hypot(x-a.x-t*dx,y-a.y-t*dy);
    }
    boolean northUp(double tolerance){
        return Math.abs(pitch)<=tolerance&&Math.abs(Math.IEEEremainder(yaw,2*Math.PI))<=tolerance;
    }
    XY inverse(double x,double y){
        double u=x/scale,v=y/scale/Math.cos(pitch);
        return new XY(cx+u*Math.cos(yaw)+v*Math.sin(yaw),cy-u*Math.sin(yaw)+v*Math.cos(yaw));
    }
    // Changing presets must not move the map or reset heading and zoom.
    void setTilt(double degrees){pitch=Math.toRadians(Math.max(0,Math.min(89,degrees)));}
    void move(double dx,double dy){XY p=inverse(-dx,-dy);cx=p.x;cy=p.y;}
    void orbit(double x,double y,double dx,double dy,double factor){
        XY before=ground(x,y);double anchor=relief(before);
        yaw=Math.IEEEremainder(yaw-Math.toRadians(dx*.45),2*Math.PI);
        pitch=Math.max(0,Math.min(Math.toRadians(89),pitch-Math.toRadians(dy*.38)));
        scale=Math.max(.008,Math.min(16,scale*factor));
        XY after=atHeight(x,y,anchor);cx+=before.x-after.x;cy+=before.y-after.y;
    }
}
