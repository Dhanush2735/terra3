package net.buildtheearth.terraplusplus.client;

/** Equirectangular overview. Never use display coordinates as Minecraft block coordinates. */
final class StudioMap {
    record Point(double lat,double lon) {
        static Point parse(String text){
            String[] v=text.trim().split("(?:\\s*,\\s*|\\s+)",-1);
            if(v.length!=2)return null;
            try {
                double a=Double.parseDouble(v[0]),b=Double.parseDouble(v[1]);
                return Math.abs(a)<=90 && Math.abs(b)<=180 ? new Point(a,b):null;
            } catch(NumberFormatException e){return null;}
        }
    }
    private double lat,lon,zoom=1;
    int width=2,height=1;
    void resize(int w,int h){width=Math.max(1,w);height=Math.max(1,h);center(lat,lon);}
    double scale(){return Math.max(width/360.,height/180.)*zoom;}
    double horizontal(){
        double blend=Math.min(1,Math.max(0,(zoom-40)/88));
        return Math.max(width/360.,scale()*(1-blend+blend*Math.max(.001,Math.cos(Math.toRadians(lat)))));
    }
    private static double wrap(double a){return a-360*Math.floor((a+180)/360);}
    void center(double a,double b){double bound=Math.max(0,90-height/(2*scale()));lat=Math.max(-bound,Math.min(a,bound));lon=wrap(b);}
    Point at(double x,double y){return new Point(Math.max(-90,Math.min(90,lat+(height*.5-y)/scale())),wrap(lon+(x-width*.5)/horizontal()));}
    double x(double longitude){return width*.5+wrap(longitude-lon)*horizontal();}
    double y(double latitude){return height*.5+(lat-latitude)*scale();}
    void pan(double dx,double dy){center(lat+dy/scale(),lon-dx/horizontal());}
    void zoomAt(double x,double y,double factor){anchor(at(x,y),x,y,scale()*factor);}
    void anchor(Point p,double x,double y,double pixelsPerDegree){
        zoom=Math.max(1,Math.min(100000,pixelsPerDegree/Math.max(width/360.,height/180.)));
        center(p.lat+(y-height*.5)/scale(),p.lon);
        center(lat,p.lon-(x-width*.5)/horizontal());
    }
    double zoom(){return zoom;}
    boolean detail(){return scale()>=111320*.04;}
    StudioCamera enter(){
        var c=new StudioCamera(at(width*.5,height*.5));c.scale=Math.min(16,scale()/111320);return c;
    }
    void reset(){zoom=1;center(0,0);}
}
