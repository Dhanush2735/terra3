package net.buildtheearth.terraplusplus.client;
import java.util.*;
import net.buildtheearth.terraplusplus.client.StudioCamera.XY;
import net.buildtheearth.terraplusplus.generator.osm.StudioDepth;

/** Preview-only open sections. A cut hides shallower floors, not deeper ones. */
record StudioPassage(List<Span> spans,double low,double high,double wall,boolean rail){
    static int slider(double fraction){return -1-(int)Math.round(95*Math.max(0,Math.min(1,fraction)));}
    static int preset(int index){return index==0?-1:StudioDepth.floor(index)+5;}
    record Span(XY a,XY b,double start,double end,double nx,double ny){
        Span visible(int cut,int layer){
            if(layer==0)return clip(cut);
            if(start==end)return Math.max(1,(int)Math.floor(-start/8))==layer?clip(cut):null;
            Span upper=clip(layer==1?cut:Math.min(cut,-8*layer));
            if(upper==null)return null;
            double low=-8*(layer+1);
            if(Math.max(upper.start,upper.end)<=low)return null;
            if(Math.min(upper.start,upper.end)>=low)return upper;
            double t=(low-upper.start)/(upper.end-upper.start);
            var p=new XY(upper.a.x()+(upper.b.x()-upper.a.x())*t,upper.a.y()+(upper.b.y()-upper.a.y())*t);
            return upper.start<low?new Span(p,upper.b,low,upper.end,nx,ny):new Span(upper.a,p,upper.start,low,nx,ny);
        }
        Span clip(int cut){
            if(Math.max(start,end)<=cut)return this;
            if(Math.min(start,end)>=cut)return null;
            double t=(cut-start)/(end-start);
            var p=new XY(a.x()+(b.x()-a.x())*t,a.y()+(b.y()-a.y())*t);
            return start>cut?new Span(p,b,cut,end,nx,ny):new Span(a,p,start,cut,nx,ny);
        }
        XY side(XY p,double factor){return new XY(p.x()+nx*factor,p.y()+ny*factor);}
    }
    static StudioPassage make(XY[] points,double width,double floor,String type,Map<String,String> tags){
        double[] flight=StudioDepth.flight(tags);
        double a=flight==null?floor:flight[0],b=flight==null?floor:flight[1];
        double wall=switch(type){case "ROAD","RAILWAY"->5;case "PLATFORM"->.5;case "BURIED_WATERWAY"->2;default->3;};
        double[] length=new double[points.length];
        for(int i=1;i<points.length;i++)length[i]=length[i-1]+Math.hypot(points[i].x()-points[i-1].x(),points[i].y()-points[i-1].y());
        var spans=new ArrayList<Span>();double total=length[length.length-1];
        for(int i=1;i<points.length;i++){
            var p=points[i-1];var q=points[i];double len=length[i]-length[i-1];if(len<1e-6)continue;
            double r=width*.5/len;
            spans.add(new Span(p,q,a+(b-a)*length[i-1]/total,a+(b-a)*length[i]/total,(p.y()-q.y())*r,(q.x()-p.x())*r));
        }
        return new StudioPassage(List.copyOf(spans),Math.min(a,b),Math.max(a,b)+wall,wall,"RAILWAY".equals(type));
    }
}
