package net.buildtheearth.terraplusplus.generator.osm;

/** Travel distances start at the original way's first vertex, never at a chunk edge. */
final class UndergroundGrade {
    interface Bed { int at(double lat,double lon,int reference); }
    private final double[] distance,limit;
    private UndergroundGrade(double[] d,double[] ceilings){
        distance=d; limit=ceilings;
        for(int i=1;i<d.length;i++)lower(i,i-1);
        for(int i=d.length-2;i>=0;i--)lower(i,i+1);
    }
    private void lower(int i,int j){
        limit[i]=Math.min(limit[i],limit[j]+Math.abs(distance[i]-distance[j])/6.0);
    }
    int reference(double along){
        int i=java.util.Arrays.binarySearch(distance,along);
        if(i>=0)return (int)Math.floor(limit[i]);
        i=-i-1;
        if(i==0 || i==distance.length)return (int)Math.floor(limit[i==0?0:i-1]);
        double f=(along-distance[i-1])/(distance[i]-distance[i-1]);
        return (int)Math.floor(limit[i-1]+f*(limit[i]-limit[i-1]));
    }
    static UndergroundGrade sample(double[] lat,double[] lon,int[] ground,double radius,Bed bed){
        int n=lat.length;
        double[] lengths=new double[n];double total=0;
        for(int i=1;i<n;i++){
            lengths[i]=UndergroundLinks.metres(lat[i-1],lon[i-1],lat[i],lon[i]);
            total+=lengths[i];
        }
        if(!(total>0) || !Double.isFinite(total))return null;
        int steps=(int)Math.min(4096,Math.ceil(total/4));
        double[] d=new double[steps+1],cap=new double[steps+1];
        boolean river=false;int i=1;double start=0;
        for(int k=0;k<=steps;k++){
            double at=d[k]=total*k/steps;
            while(i<n-1 && (lengths[i]==0 || start+lengths[i]<at))start+=lengths[i++];
            double t=lengths[i]==0?0:Math.min(1,(at-start)/lengths[i]);
            double y=lat[i-1]+t*(lat[i]-lat[i-1]),x=lon[i-1]+t*(lon[i]-lon[i-1]);
            double scale=111320*Math.max(.01,Math.cos(Math.toRadians(y)));
            double offset=(radius+1)/Math.max(.001,lengths[i]);
            double dy=(lon[i]-lon[i-1])*scale*offset/111320;
            double dx=-(lat[i]-lat[i-1])*111320*offset/scale;
            int base=(int)Math.round(ground[i-1]+t*(ground[i]-ground[i-1]));
            int low=base;
            for(int side=-1;side<=1;side++)low=Math.min(low,bed.at(y+side*dy,x+side*dx,base));
            river|=low<base;cap[k]=low;
        }
        return river?new UndergroundGrade(d,cap):null;
    }
    static int cover(int floor,int bed,int height,double band){
        return Math.min(floor,bed-height-3-Math.max(0,(int)Math.round(8*band)-8));
    }
}
