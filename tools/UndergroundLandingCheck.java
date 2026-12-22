package net.buildtheearth.terraplusplus.generator.osm;
import java.util.Map;
public class UndergroundLandingCheck {
 static int n;
 static void check(boolean ok){if(!ok)throw new AssertionError(n);n++;}
 public static void main(String[] args){
  var a=new UndergroundSteps.Landing();var b=new UndergroundSteps.Landing();
  var one=Map.of("highway","steps","level","-1");
  var two=Map.of("highway","steps","level","-2;-1");
  a.add(1,96);check(UndergroundSteps.connected(one,a,b)==null);
  b.add(2,98);var down=UndergroundSteps.connected(one,a,b);
  check(down.equals(new UndergroundSteps(1,2)));check(UndergroundSteps.connected(two,a,b).equals(down));
  check(UndergroundSteps.connected(two,b,a).equals(new UndergroundSteps(2,1)));
  var f=down.plan(a.ground,b.ground,18);check(f.floor(0)==84 && f.floor(18)==78);
  check(down.plan(96,98,5)==null);check(UndergroundSteps.connected(one,a,a)==null);
  check(UndergroundSteps.connected(Map.of("highway","steps","level","-1;-2","incline","up"),a,b)==null);
  check(UndergroundSteps.connected(Map.of("highway","steps","level","-3"),a,b)==null);
  a.add(1,96);check(UndergroundSteps.connected(one,a,b)!=null);
  a.add(1,97);check(UndergroundSteps.connected(one,a,b)==null);
  b.add(3,98);check(b.conflict);System.out.println(n+" landing checks passed");
 }
}
