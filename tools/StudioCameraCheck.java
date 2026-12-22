package net.buildtheearth.terraplusplus.client;
public class StudioCameraCheck {
    static int n;
    static void close(double a,double b){if(Math.abs(a-b)>1e-6)throw new AssertionError(a+" != "+b);n++;}
    public static void main(String[] args){
        for(double lat:new double[]{0,28.63,51.5,-42}){
            var c=new StudioCamera(new StudioMap.Point(lat,179.999));
            var p=c.local(lat+.0005,-179.999);
            for(double dy:new double[]{-40,-140,-200,80}){
                var pivot=c.inverse(50,30);c.orbit(50,30,133,dy,1.5);
                var v=c.project(pivot,0);close(v.x(),50);close(v.y(),30);
                var click=c.project(p,0);var a=c.geo(click.x(),click.y());close(a.lat(),lat+.0005);close(a.lon(),-179.999);
                c.move(13,7);var moved=c.project(p,0);close(moved.x(),click.x()+13);close(moved.y(),click.y()+7);
            }
            c.orbit(0,0,0,-999,1);close(Math.toDegrees(c.pitch),89);
            double x=c.cx,y=c.cy,z=c.scale,heading=c.yaw;
            for(int angle:new int[]{65,89,0}){
                c.setTilt(angle);close(Math.toDegrees(c.pitch),angle);
                close(c.cx,x);close(c.cy,y);close(c.scale,z);close(c.yaw,heading);
            }
            var roof=c.project(p,-12);var floor=c.project(p,-36);
            close(roof.x(),floor.x());close(roof.y(),floor.y());
        }
        System.out.println(n+" camera checks passed");
    }
}
