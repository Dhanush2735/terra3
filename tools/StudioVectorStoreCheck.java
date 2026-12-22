package net.buildtheearth.terraplusplus.client;
import java.nio.file.*;import java.util.*;
public class StudioVectorStoreCheck{
 static int tests;static void check(boolean v){if(!v)throw new AssertionError(tests);tests++;}
 public static void main(String[]a)throws Exception{
  Path p=Files.createTempDirectory("terra3-vector-check");var s=new StudioVectorStore(p);
  byte[] one={0,1,2,3,4},two={9,8,7};
  check(s.get("https://tiles.test/1/2/3") ==null);
  s.put("https://tiles.test/1/2/3",one);check(Arrays.equals(one,s.get("https://tiles.test/1/2/3")));
  check(!Arrays.equals(one,s.get("https://tiles.test/1/2/4")));
  var restarted=new StudioVectorStore(p);check(Arrays.equals(one,restarted.get("https://tiles.test/1/2/3")));
  restarted.put("https://tiles.test/1/2/3",two);check(Arrays.equals(two,s.get("https://tiles.test/1/2/3")));
  s.put("https://tiles.test/bad",new byte[StudioVectorStore.MAX_TILE+1]);check(s.get("https://tiles.test/bad")==null);
  // Locate the exact damaged record via a freshly written key and validate CRC rejection.
  s.put("crc-key",one);byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest("crc-key".getBytes(java.nio.charset.StandardCharsets.UTF_8));Path q=p.resolve(java.util.HexFormat.of().formatHex(digest)+".pbf");
  byte[] damaged=Files.readAllBytes(q);damaged[damaged.length-1]^=1;Files.write(q,damaged);check(s.get("crc-key")==null);
  for(int i=0;i<StudioVectorStore.MAX_FILES+12;i++)s.put("evict-"+i,one);
  try(var files=Files.list(p)){check(files.filter(x->x.toString().endsWith(".pbf")).count()<=StudioVectorStore.MAX_FILES);}
  for(Path x:Files.list(p).toList())Files.deleteIfExists(x);Files.deleteIfExists(p);
  System.out.println(tests+" vector disk cache, restart, key isolation, corruption and eviction checks passed");
 }
}
