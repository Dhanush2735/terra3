package net.buildtheearth.terraplusplus.client;

/** Unified screen projection for Web Mercator tile vertices and label anchors. */
final class StudioProjection {
    private final StudioMap m;
    private final StudioCamera c;
    final double u,v,size;
    final int z,n;
    StudioProjection(StudioMap map,StudioCamera camera){
        m=map;c=camera;
        var p=c==null?m.at(m.width*.5,m.height*.5):c.geo(0,0);
        double horizontal=c==null?m.horizontal():c.scale*c.east;
        double stretch=c==null?1:Math.sqrt(Math.max(.12,Math.cos(c.pitch)));
        double target=Math.max(168,Math.sqrt(m.width*(double)m.height/10));
        z=Math.max(6,Math.min(14,(int)Math.round(Math.log(360*horizontal*stretch/target)/Math.log(2))));
        n=1<<z;size=360*horizontal/n;
        u=(p.lon()+180)*n/360;
        v=(1-Math.log(Math.tan(Math.PI/4+Math.toRadians(p.lat())*.5))/Math.PI)*n*.5;
    }
    StudioCamera.XY point(double x,double y){
        double lat=Math.toDegrees(Math.atan(Math.sinh(Math.PI*(1-2*y/n))));
        if(c==null)return new StudioCamera.XY(m.width*.5+(x-u)*size,m.y(lat));
        var p=c.local(lat,x*360/n-180);var q=c.project(p,c.relief(p));
        return new StudioCamera.XY(m.width*.5+q.x(),m.height*.5+q.y());
    }
    int subdivisions(){return c!=null&&c.terrain!=null?16:2;}
    boolean visible(int x,int y){
        double left=Double.POSITIVE_INFINITY,top=left,right=-left,bottom=-left;
        for(int i=0;i<4;i++){
            var p=point(x+(i&1),y+(i>>1));left=Math.min(left,p.x());right=Math.max(right,p.x());
            top=Math.min(top,p.y());bottom=Math.max(bottom,p.y());
        }
        double pad=c!=null&&c.terrain!=null?(c.terrain.max-c.terrain.min)*c.scale:0;
        return left<m.width+pad&&right>-pad&&top<m.height+pad&&bottom>-pad;
    }
    static int parentOffset(int index,int distance){return index*(256>>distance)&255;}
    static boolean publish(int ready,int total){return ready<total&&(ready==1||ready==3||ready==6);}
}
