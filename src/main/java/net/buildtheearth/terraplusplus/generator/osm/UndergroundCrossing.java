package net.buildtheearth.terraplusplus.generator.osm;

/** Whole-span clearance envelope for an independent straight pedestrian bore. */
final class UndergroundCrossing {
    private final double length;
    private final int[] rise;
    private boolean blocked;
    UndergroundCrossing(double length){
        this.length=length;
        rise=new int[(int)Math.ceil(length)+1];
    }
    int size(){return rise.length;}
    double fraction(int i){return (double)i/(rise.length-1);}
    void reserve(int i,int path,int rail){
        if(path+4<rail)return; // already separate below
        if(path<rail){blocked=true;return;} // preserve lower mapped passage
        int need=rail+5+2-path; // railway roof plus solid separator
        if(need<=0)return;
        rise[i]=Math.max(rise[i],need);
    }
    boolean finish(){
        double spacing=length/(rise.length-1);
        int[] required=rise.clone();
        for(int i=0;i<required.length;i++)if(required[i]>0){
            int run=(int)Math.ceil(required[i]*3/spacing);
            for(int j=Math.max(0,i-run);j<=Math.min(rise.length-1,i+run);j++)
                rise[j]=Math.max(rise[j],required[i]-(int)(Math.abs(i-j)*spacing/3));
        }
        return !blocked && rise[0]==0 && rise[rise.length-1]==0;
    }
    interface Probe { boolean clear(double lat,double lon,int floor); }
    static boolean separate(int floor,int other,int height){
        return separate(floor,4,other,height);
    }
    static boolean separate(int floor,int own,int other,int height){
        return floor>=other+height+2 || other>=floor+own+2;
    }
    boolean validate(double y,double x,double endY,double endX,double width,int base,Probe probe){
        double scale=111320*Math.cos(Math.toRadians((y+endY)/2));
        if(scale<1)return false;
        double east=(endX-x)*scale/length,north=(endY-y)*111320/length;
        int half=(int)Math.ceil(width);
        for(int i=0;i<size();i++){
            if(rise[i]==0)continue;
            double t=fraction(i);
            for(int j=-half;j<=half;j++){
                double lateral=width*j/half;
                if(!probe.clear(y+t*(endY-y)+east*lateral/111320,
                        x+t*(endX-x)-north*lateral/scale,base+rise[i]))return false;
            }
        }
        return true;
    }
    int offset(double along){return rise[(int)Math.round(Math.max(0,Math.min(1,along/length))*(rise.length-1))];}
}
