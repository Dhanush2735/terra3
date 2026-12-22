package net.buildtheearth.terraplusplus.client;
public class StudioZoomCheck {
    static int checks;
    static void close(double x,double y){if(Math.abs(x-y)>1e-6)throw new AssertionError(x+" vs "+y);checks++;}
    public static void main(String[] args){
        var m=new StudioMap();m.resize(414,186);
        for(double lat:new double[]{17.36427,28.63,-45,70})for(double lon:new double[]{78.41992,179.999,-179.999})for(int x:new int[]{3,200,408}){
            var p=new StudioMap.Point(lat,lon);double y=126;
            m.anchor(p,x,y,4200);if(m.detail())throw new AssertionError();m.zoomAt(x,y,1.1);
            var c=m.enter();var q=c.project(c.local(lat,lon),0);close(q.x(),x-207);close(q.y(),y-93);close(c.scale*111320,4620);
            m.anchor(c.geo(x-207,y-93),x,y,c.scale*111320/1.1);close(m.x(lon),x);close(m.y(lat),y);close(m.scale(),4200);
        }
        m.anchor(new StudioMap.Point(17.4,78.45),207,93,150);StudioRegion.DATA.join();int[] count={0,0};StudioRegion.visit(m,(k,x,y,u,v)->count[k]++);
        if(count[1]==0)throw new AssertionError();System.out.println(checks+" bidirectional zoom checks. Hyderabad roads: "+count[1]+", river segments: "+count[0]);
    }
}
