package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.generator.osm.VidaPreviewPolicy;
/** Client thread only; one independent timer per optional provider. */
final class StudioProgress {
    int mask,seen,wait,stalled;
    void reset(){mask=seen=wait=stalled=0;}
    boolean tick(){return wait>0&&--wait==0;}
    String update(int ready,int total){
        stalled=(ready&~seen)!=0?0:stalled+1;
        mask=ready;seen|=ready;
        int count=Integer.bitCount(ready);
        wait=count==total?0:VidaPreviewPolicy.nextDelay(stalled);
        return VidaPreviewPolicy.progress(count,total,count!=total&&wait==0);
    }
}
