package net.buildtheearth.terraplusplus.generator.osm;

/** Limits speculative work from Studio only. Generation never waits on this policy. */
public final class VidaPreviewPolicy {
    private VidaPreviewPolicy() {}
    static boolean admit(int pending){return pending < 2;}
    public static int nextDelay(int stalled){
        return stalled>=48?0:stalled<4?20:stalled<12?40:80;
    }
    public static String progress(int ready,int total,boolean stopped){
        return ready+"/"+total+(stopped?"!":"");
    }
}
