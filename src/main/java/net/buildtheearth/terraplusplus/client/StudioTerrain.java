package net.buildtheearth.terraplusplus.client;

import java.util.function.DoubleBinaryOperator;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;

/** Immutable local metre grid. Missing samples never become measured altitudes. */
final class StudioTerrain {
    final boolean complete;final int n;final double x0,y0,dx,dy,base,min,max;
    private final double[] samples;
    StudioTerrain(int n,double cx,double cy,double width,double height,DoubleBinaryOperator read){
        this.n=n;x0=cx-width*.5;y0=cy-height*.5;dx=width/n;dy=height/n;
        samples=new double[(n+1)*(n+1)];boolean valid=true;double lo=Double.POSITIVE_INFINITY,hi=Double.NEGATIVE_INFINITY;
        for(int j=0;j<=n;j++)for(int i=0;i<=n;i++){
            double z=read.applyAsDouble(x0+dx*i,y0+dy*j);samples[j*(n+1)+i]=z;
            if(Double.isFinite(z)){lo=Math.min(lo,z);hi=Math.max(hi,z);}else valid=false;
        }
        complete=valid;min=lo;max=hi;double mid=samples[samples.length/2];base=Double.isFinite(mid)?mid:(lo+hi)*.5;
    }
    double at(XY p){
        double u=(p.x()-x0)/dx,v=(p.y()-y0)/dy;
        if(!(u>=0&&u<=n&&v>=0&&v<=n))return Double.NaN;
        int i=Math.min(n-1,(int)u),j=Math.min(n-1,(int)v),a=j*(n+1)+i,b=a+n+1;
        u-=i;v-=j;
        return blend(blend(samples[a],samples[a+1],u),blend(samples[b],samples[b+1],u),v);
    }
    private static double blend(double a,double b,double t){return t==0?a:t==1?b:a+(b-a)*t;}
    double offset(XY p){double z=at(p);return Double.isFinite(z)?z-base:0;}
    XY ground(StudioCamera c,double x,double y){
        if(c.pitch==0||!Double.isFinite(base))return c.inverse(x,y);
        double amp=c.scale*Math.sin(c.pitch),high=max-base+1,low=min-base-1,prev=high;
        for(int i=0;i<=128;i++){
            double z=high+(low-high)*i/128;XY p=c.inverse(x,y+amp*z);
            double alt=at(p);
            if(Double.isFinite(alt)&&alt-base>=z){
                for(int j=0;j<15;j++){
                    double mid=(prev+z)*.5;
                    if(at(c.inverse(x,y+amp*mid))-base>=mid)z=mid;else prev=mid;
                }
                return c.inverse(x,y+amp*z);
            }
            prev=z;
        }
        return c.inverse(x,y);
    }
}
