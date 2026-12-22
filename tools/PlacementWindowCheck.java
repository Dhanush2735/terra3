package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;
public class PlacementWindowCheck {
    static int checks;
    static void check(boolean ok){if(!ok)throw new AssertionError(checks);checks++;}
    public static void main(String[] args){
        var source=new ArrayList<Integer>();
        for(int i=0;i<300;i++)source.add(i);
        // Route 0 and parent 299 in separate write slices.
        check(!source.subList(0,128).contains(299));
        for(int seed=0;seed<3;seed++){
            Collections.shuffle(source,new Random(seed));
            var plan=new PlacementWindow<Integer>(source,Collections::sort);
            var written=new ArrayList<Integer>();
            for(int i=0;i<300;i+=128){
                var batch=plan.writes(i,128);
                check(batch.size()<=128 && plan.context().contains(299));
                check(plan.writes(i,128).equals(batch));
                written.addAll(batch);
            }
            check(written.equals(plan.context()) && written.get(0)==0 && written.get(299)==299);
            check(plan.writes(300,128).isEmpty());
            source.clear();check(plan.context().size()==300);source.addAll(written);
        }
        System.out.println(checks+" placement checks passed");
    }
}
