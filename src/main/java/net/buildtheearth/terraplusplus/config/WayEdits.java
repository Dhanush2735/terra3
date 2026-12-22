package net.buildtheearth.terraplusplus.config;

import com.google.gson.*;
import java.util.*;
import java.nio.file.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Version 4 way patches. The map cache remains read-only. */
public class WayEdits {
    private record Change(String before,String after){}
    private final Map<Long,Map<String,Change>> changes=new TreeMap<>();
    private final Set<Long> excluded=new TreeSet<>();
    private final Map<Long,double[][]> reserves=new TreeMap<>();
    public void reserve(long id,double[][] points){
        if(!excluded(id))throw new IllegalArgumentException();
        new BuildingReserve(points);reserves.put(id,Arrays.stream(points).map(double[]::clone).toArray(double[][]::new));
    }
    Map<Long,BuildingReserve> footprints(){var result=new HashMap<Long,BuildingReserve>();reserves.forEach((id,p)->result.put(id,new BuildingReserve(p)));return Map.copyOf(result);}
    private static final int LIMIT=4_000_000;
    private static final Gson JSON=new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    public boolean isEmpty(){return changes.isEmpty()&&excluded.isEmpty();}
    public Set<Long> ids(){var ids=new TreeSet<>(changes.keySet());ids.addAll(excluded);return ids;}
    public boolean excluded(long id){return excluded.contains(id);}
    public boolean modified(long id){return changes.containsKey(id)||excluded(id);}
    public boolean hasTagOverride(long id,String key){return changes.getOrDefault(id,Map.of()).containsKey(key);}
    /** Value saved by Studio for one tag; null means removal or no edit (check hasTagOverride first). */
    public String tagOverrideValue(long id,String key){
        Change change=changes.getOrDefault(id,Map.of()).get(key);
        return change==null?null:change.after;
    }
    public void exclude(long id,boolean hide){if(hide)excluded.add(id);else {excluded.remove(id);reserves.remove(id);}}
    public void reset(long id){changes.remove(id);exclude(id,false);}
    /** True only when every edited tag still has the source value Studio recorded. */
    public boolean matches(long id,Map<String,String> base){
        for(var e:changes.getOrDefault(id,Map.of()).entrySet())
            if(!Objects.equals(e.getValue().before,base.get(e.getKey())))return false;
        return true;
    }
    /** At least one individual edited tag still matches its own recorded source value. */
    public boolean hasMatchingTagOverride(long id,Map<String,String> base){
        for(var e:changes.getOrDefault(id,Map.of()).entrySet())
            if(Objects.equals(e.getValue().before,base.get(e.getKey())))return true;
        return false;
    }
    /** Apply matching edits independently; a stale tag never blocks another tag's edit. */
    public Map<String,String> resolve(long id,Map<String,String> base){
        var changesForWay=changes.get(id);
        if(changesForWay==null||changesForWay.isEmpty())return base;
        var effective=new TreeMap<>(base);
        boolean changed=false;
        for(var e:changesForWay.entrySet()){
            String key=e.getKey();Change value=e.getValue();
            if(!Objects.equals(value.before,base.get(key)))continue;
            if(value.after==null)effective.remove(key);else effective.put(key,value.after);
            changed=true;
        }
        return changed?effective:base;
    }
    private boolean matchesKey(long id,Map<String,String> base,String key){var old=changes.getOrDefault(id,Map.of()).get(key);return old==null||Objects.equals(old.before,base.get(key));}
    public void edit(long id,Map<String,String> base,String key,String value){
        if(id<=0||key.isBlank()||key.length()>255||!matchesKey(id,base,key)||value!=null&&(value.isBlank()||value.length()>255))throw new IllegalArgumentException();
        var tags=changes.computeIfAbsent(id,k->new TreeMap<>());
        String original=base.get(key);
        if(Objects.equals(original,value))tags.remove(key);else tags.put(key,new Change(original,value));
        if(tags.isEmpty())changes.remove(id);
    }
    public String exportJson(){
        var root=new JsonObject();root.addProperty("version",4);var ways=new JsonObject();root.add("ways",ways);
        for(long id:ids()){
            var way=new JsonObject();ways.add(Long.toString(id),way);
            if(reserves.containsKey(id))way.add("surfaceFootprint",JSON.toJsonTree(reserves.get(id)));
            if(excluded(id))way.addProperty("excluded",true);
            if(changes.containsKey(id))way.add("tags",JSON.toJsonTree(changes.get(id)));
        }
        return JSON.toJson(root);
    }
    private static String string(JsonElement v){
        if(v!=null&&v.isJsonNull())return null;
        if(v==null||!v.isJsonPrimitive()||!v.getAsJsonPrimitive().isString()||v.getAsString().length()>255)throw new IllegalArgumentException();
        return v.getAsString();
    }
    public void importJson(String data){
        if(data.length()>LIMIT||data.getBytes(StandardCharsets.UTF_8).length>LIMIT)throw new IllegalArgumentException();
        var root=JsonParser.parseString(data).getAsJsonObject();
        if(!Set.of("version","ways","projection").containsAll(root.keySet())||!new JsonPrimitive(4).equals(root.get("version")))throw new IllegalArgumentException();
        var patch=new WayEdits();
        for(var e:root.getAsJsonObject("ways").entrySet()){
            long id=Long.parseLong(e.getKey());var way=e.getValue().getAsJsonObject();
            if(id<=0||!Long.toString(id).equals(e.getKey())||!Set.of("tags","excluded","surfaceFootprint").containsAll(way.keySet()))throw new IllegalArgumentException();
            if(way.has("excluded")){
                if(!way.getAsJsonPrimitive("excluded").isBoolean())throw new IllegalArgumentException();
                patch.exclude(id,way.get("excluded").getAsBoolean());
            }
            if(way.has("surfaceFootprint"))patch.reserve(id,JSON.fromJson(way.get("surfaceFootprint"),double[][].class));
            if(way.has("tags"))for(var tag:way.getAsJsonObject("tags").entrySet()){
                var diff=tag.getValue().getAsJsonObject();String k=tag.getKey();
                if(!diff.keySet().equals(Set.of("before","after")))throw new IllegalArgumentException();
                String before=string(diff.get("before")),after=string(diff.get("after"));
                if(Objects.equals(before,after))throw new IllegalArgumentException();
                patch.edit(id,before==null?Map.of():Map.of(k,before),k,after);
            }
        }
        if(patch.ids().isEmpty())throw new IllegalArgumentException();
        for(long id:patch.ids())for(var entry:patch.changes.getOrDefault(id,Map.of()).entrySet()){
            var old=changes.getOrDefault(id,Map.of()).get(entry.getKey());
            if(old!=null&&!old.equals(entry.getValue()))throw new IllegalArgumentException("Conflicting edits");
        }
        patch.changes.forEach((id,t)->changes.computeIfAbsent(id,k->new TreeMap<>()).putAll(t));excluded.addAll(patch.excluded);reserves.putAll(patch.reserves);
    }
    public void read(Path path)throws IOException{
        if(!Files.isRegularFile(path)||Files.size(path)>LIMIT)throw new IOException();
        importJson(Files.readString(path));
    }
    public Path write(Path directory)throws IOException{
        byte[] data=exportJson().getBytes(StandardCharsets.UTF_8);
        if(data.length>LIMIT||ids().isEmpty())throw new IOException();
        Files.createDirectories(directory);
        return Files.write(directory.resolve("changes-"+System.currentTimeMillis()+".json"),data,StandardOpenOption.CREATE_NEW);
    }
}
