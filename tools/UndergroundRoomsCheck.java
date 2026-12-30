package net.buildtheearth.terraplusplus.generator.osm;
import java.util.*;
import net.buildtheearth.terraplusplus.generator.osm.UndergroundRooms.*;
public class UndergroundRoomsCheck {
    static int n;
    static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
    static void test(Set<Claim> expected,Claim... claims){
        var list=new ArrayList<>(List.of(claims));
        check(UndergroundRooms.select(list,5).equals(expected));
        Collections.reverse(list);check(UndergroundRooms.select(list,5).equals(expected));
    }
    public static void main(String[] args){
        var a=new Claim(10,2,255,true);var b=new Claim(20,1,260,true);
        var c=new Claim(30,1,265,true);var d=new Claim(1,1,257,false);
        test(Set.of(a),a,b);test(Set.of(a,c),a,b,c);test(Set.of(a),a,d);
        test(Set.of(a,c),a,c);test(Set.of(a),a,a);test(Set.of(a),a,new Claim(15,2,255,true));
        var upper=new Claim(10,1,263,true);test(Set.of(a,upper),a,upper);
        var key=new Detail(10,2,1,255,3);
        check(!key.equals(new Detail(20,2,1,255,3)));check(!key.equals(new Detail(10,1,1,255,3)));
        System.out.println(n+" room checks passed");
    }
}
