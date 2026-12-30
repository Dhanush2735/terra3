package net.buildtheearth.terraplusplus.client;
public class StudioPickCheck {
 public static void main(String[] args){
    var c=new StudioCamera(new StudioMap.Point(0,0));
    for(int i=0;i<8;i++){
        c.orbit(0,0,100,-26,1.1);
        var a=c.project(new StudioCamera.XY(3,4),-20);var b=c.project(new StudioCamera.XY(30,50),-20);
        if(StudioCamera.distance((a.x()+b.x())/2,(a.y()+b.y())/2,a,b)>1e-6)throw new AssertionError();
        if(Math.abs(StudioCamera.distance(a.x()+3,a.y()+4,a,a)-5)>1e-6)throw new AssertionError();
        if(StudioCamera.distance(1000,1000,a,b)<5)throw new AssertionError();
    }System.out.println("24 projected edge checks passed");
 }
}
