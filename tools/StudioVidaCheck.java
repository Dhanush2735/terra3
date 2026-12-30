package net.buildtheearth.terraplusplus.generator.osm;
public class StudioVidaCheck {
    public static void main(String[] args){
        int pending=0,issued=0;
        for(int i=0;i<9;i++)if(VidaPreviewPolicy.admit(pending)){pending++;issued++;}
        if(issued!=2||VidaPreviewPolicy.admit(9))throw new AssertionError();
        int ticks=0;
        for(int i=0;i<48;i++){
            int delay=VidaPreviewPolicy.nextDelay(i);
            if(delay<=0||delay>80)throw new AssertionError(i);
            ticks+=delay;
        }
        if(ticks!=3280||VidaPreviewPolicy.nextDelay(48)!=0)throw new AssertionError(ticks);
        if(!"5/9".equals(VidaPreviewPolicy.progress(5,9,false))||!"0/9!".equals(VidaPreviewPolicy.progress(0,9,true)))throw new AssertionError();
        System.out.println("VIDA preview admission, backoff and status passed");
    }
}
