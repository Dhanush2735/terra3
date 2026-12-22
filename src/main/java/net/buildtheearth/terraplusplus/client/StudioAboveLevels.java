package net.buildtheearth.terraplusplus.client;

/** Paginated surface-level filters. Four positive OSM layers per page. */
final class StudioAboveLevels {
    static final int MAX=60, PER_PAGE=4, PAGE_COUNT=(MAX+PER_PAGE-1)/PER_PAGE;
    private StudioAboveLevels(){}
    static int page(int current,int delta){return Math.max(0,Math.min(PAGE_COUNT-1,current+delta));}
    static int value(int page,int slot){
        if(slot==0)return 0;
        if(slot<1||slot>PER_PAGE)return 0;
        int value=Math.max(0,Math.min(PAGE_COUNT-1,page))*PER_PAGE+slot;
        return value<=MAX?value:0;
    }
    static boolean includes(double floor,int selected){
        return selected==0||selected>0&&selected<=MAX&&Math.abs(floor-8.0*selected)<1e-6;
    }
}
