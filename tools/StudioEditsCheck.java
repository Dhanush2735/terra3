package net.buildtheearth.terraplusplus.client;
import java.util.*;
import java.nio.file.*;
public class StudioEditsCheck {
 static void check(boolean b){if(!b)throw new AssertionError();}
 public static void main(String[] args)throws Exception{
  var base=Map.of("layer","-4","surface","stone","name","original");var a=new StudioEdits();
  a.edit(42,base,"layer","-2");a.edit(42,base,"surface",null);a.edit(42,base,"level","-1");a.exclude(99,true);
  Path dir=Files.createTempDirectory("studio");Path file=a.write(dir);
  var b=new StudioEdits();b.read(file);Files.delete(file);Files.delete(dir);
  check(b.exportJson().equals(a.exportJson()));check(b.excluded(99));check(!b.exportJson().contains("original"));
  check(b.resolve(42,base).equals(Map.of("layer","-2","level","-1","name","original")));
  var oneTagWentStale=Map.of("layer","-4","surface","asphalt","name","original");
  var merged=b.resolve(42,oneTagWentStale);
  check(merged.get("layer").equals("-2"));check(merged.get("surface").equals("asphalt"));
  check(merged.get("level").equals("-1"));check(merged.get("name").equals("original"));
  b.edit(42,base,"layer","-3");b.edit(100,base,"name","Second");
  var c=new StudioEdits();c.importJson(b.exportJson());check(c.ids().size()==3);check(c.resolve(42,base).get("layer").equals("-3"));
  check(!c.matches(42,Map.of()));String before=c.exportJson();
  for(String bad:List.of(a.exportJson(),"{}","{\"version\":4,\"ways\":{\"55\":{\"vertices\":{}}}}")){
   try{c.importJson(bad);throw new AssertionError();}catch(RuntimeException expected){check(before.equals(c.exportJson()));}}
  c.edit(42,base,"layer","-4");check(!c.exportJson().contains("layer"));c.reset(42);check(!c.modified(42));
  Path overrides=Files.createTempDirectory("studio-overrides");
  Path old=overrides.resolve("changes-1.json"),latest=overrides.resolve("changes-2.json");
  Files.writeString(old,a.exportJson());Files.writeString(latest,b.exportJson());
  Files.setLastModifiedTime(old,java.nio.file.attribute.FileTime.fromMillis(1_000));
  Files.setLastModifiedTime(latest,java.nio.file.attribute.FileTime.fromMillis(2_000));
  check(StudioEdits.latestFile(overrides).equals(latest));
  var loaded=new StudioEdits();loaded.read(StudioEdits.latestFile(overrides));check(loaded.exportJson().equals(b.exportJson()));
  Files.delete(old);Files.delete(latest);Files.delete(overrides);
  System.out.println("Studio edit pack, per-tag merge, and latest-override checks passed");
 }
}
