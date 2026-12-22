package net.buildtheearth.terraplusplus.client;
public class StudioProjectionCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        var m=new StudioMap();m.resize(414,186);
        for(double lat:new double[]{-70,0,17.446,28.633,70})for(double lon:new double[]{-179.999,77.22,179.999}){
            m.anchor(new StudioMap.Point(lat,lon),207,93,32000);
            var c=m.enter();var p=new StudioProjection(m,null);
            check(Math.hypot(p.point(p.u,p.v).x()-207,p.point(p.u,p.v).y()-93)<.0001);
            c.terrain=new StudioTerrain(48,0,0,2000,2000,(x,y)->200+x*.1-y*.2);
            for(int tilt:new int[]{0,30,65,89})for(int yaw=0;yaw<360;yaw+=30){
                c.setTilt(tilt);c.yaw=Math.toRadians(yaw);var pr=new StudioProjection(m,c);
                for(int x:new int[]{-100,0,200})for(int y:new int[]{-50,50}){
                    var local=new StudioCamera.XY(x,y);var geo=c.location(local);
                    double u=pr.u+x/c.east*pr.n/360,v=(1-Math.log(Math.tan(Math.PI/4+Math.toRadians(geo.lat())*.5))/Math.PI)*pr.n*.5;
                    var got=pr.point(u,v);var ref=c.project(local,c.relief(local));
                    check(Math.hypot(got.x()-207-ref.x(),got.y()-93-ref.y())<1e-5);
                }
            }
        }
        for(int i=1;i<=2;i++)for(int x=0;x<64;x++)check(StudioProjection.parentOffset(x,i)==(x%(1<<i))*(256>>i));
        for(int i=1;i<=9;i++)check(StudioProjection.publish(i,9)==(i==1||i==3||i==6));
        System.out.println(n+" projection, rotation, relief, tile crop and preview stage checks passed");
    }
}
