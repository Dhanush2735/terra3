package net.buildtheearth.terraplusplus.generator.osm;

import java.util.*;
import java.util.function.Consumer;

/** Freeze the complete logical placement order once. Only the write list is sliced. */
final class PlacementWindow<T> {
    private final List<T> context;
    PlacementWindow(List<T> source,Consumer<List<T>> order){
        var copy=new ArrayList<>(source);
        order.accept(copy);
        context=List.copyOf(copy);
    }
    List<T> context(){return context;}
    List<T> writes(int start,int limit){
        if(limit<=0 || start<0 || start>context.size())throw new IllegalArgumentException();
        return context.subList(start,start+Math.min(limit,context.size()-start));
    }
}
