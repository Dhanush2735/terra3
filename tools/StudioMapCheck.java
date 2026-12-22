package net.buildtheearth.terraplusplus.client;
public class StudioMapCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    static void close(double a,double b){check(Math.abs(a-b)<1e-7);}
    public static void main(String[] args){
        var m=new StudioMap();m.resize(720,360);
        for(String s:new String[]{"", "12", "NaN 10", "91 10", "0 -181", "2 3 4", "1,", "Infinity 0"})check(StudioMap.Point.parse(s)==null);
        check(StudioMap.Point.parse("-90, 180").lon()==180);
        var p=StudioMap.Point.parse("28.632893 77.219703");
        for(int i=0;i<16;i++){
            double x=m.x(p.lon()),y=m.y(p.lat());m.zoomAt(x,y,1.25);
            close(m.at(x,y).lat(),p.lat());close(m.at(x,y).lon(),p.lon());
        }
        m.center(0,179);m.pan(-2*m.scale(),0);close(m.at(360,180).lon(),-179);
        m.center(90,0);close(m.at(360,0).lat(),90);m.reset();close(m.at(360,180).lon(),0);
        System.out.println(n+" map checks passed");
    }
}
