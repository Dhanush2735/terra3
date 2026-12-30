package net.buildtheearth.terraplusplus.client;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.*;

final class StudioTags extends Screen {
    private final WorldStudioScreen parent;
    private final StudioEdits edits;
    private final Map<String,String> base;
    private final long id;
    private final OsmStructure source;
    private EditBox key,value;
    private Button hide;
    private int offset;
    private String status="Click a tag or enter a new key and value.";
    StudioTags(WorldStudioScreen parent,OsmStructure feature){
        super(Component.literal("Local tags | way "+feature.osmId));this.parent=parent;this.id=feature.osmId;this.source=feature;
        this.edits=parent.edits;this.base=feature.rawTags==null?Map.of():feature.rawTags;
    }
    private int capacity(){return Math.max(1,(height-133)/14);}
    private List<String> keys(){var all=new TreeSet<>(base.keySet());all.addAll(edits.resolve(id,base).keySet());return new ArrayList<>(all);}
    void heightChanged(String message){status=message;}
    private boolean isBuilding(){return source.type==net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType.BUILDING
            ||source.type==net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType.BUILDING_PART;}
    private void edit(boolean remove){
        try{if(!edits.matches(id,base))throw new IllegalArgumentException();
            edits.edit(id,base,key.getValue().trim(),remove?null:value.getValue().trim());parent.refreshEditedPreview();status="Draft updated; map preview refreshed. Apply in Studio to save.";
        }catch(IllegalArgumentException ex){status="Check values or restore conflicting source tags.";}
    }
    @Override protected void init(){
        int x=width/2-149,y=height-82;
        key=new EditBox(font,x,y,140,20,Component.literal("Key"));value=new EditBox(font,x+145,y,153,20,Component.literal("Value"));
        key.setMaxLength(255);value.setMaxLength(255);key.setHint(Component.literal("Key"));value.setHint(Component.literal("Value"));
        addRenderableWidget(key);addRenderableWidget(value);
        addRenderableWidget(Button.builder(Component.literal("Set tag"),b->edit(false)).bounds(x,y+25,58,20).build());
        addRenderableWidget(Button.builder(Component.literal("Delete"),b->edit(true)).bounds(x+60,y+25,64,20).build());
        hide=addRenderableWidget(Button.builder(Component.literal(edits.excluded(id)?"Include":"Exclude"),b->{
            edits.exclude(id,!edits.excluded(id));b.setMessage(Component.literal(edits.excluded(id)?"Include":"Exclude"));
            status=edits.excluded(id)?"Excluded OSM way only.":"Included in preview.";parent.refreshEditedPreview();
            if(edits.excluded(id)&&!source.underground&&source.isArea&&source.type.name().equals("BUILDING")
                    &&(source.innerRings==null||source.innerRings.length==0)){
                try{
                    edits.reserve(id,Arrays.stream(source.nodes).map(n->new double[]{n.lat,n.lon}).toArray(double[][]::new));
                    status="Excluded; surface replacement guard saved.";
                }catch(IllegalArgumentException invalid){status="Way excluded, no valid replacement mask.";}
            }
        }).bounds(x+126,y+25,60,20).build());
        addRenderableWidget(Button.builder(Component.literal("Restore"),b->{edits.reset(id);hide.setMessage(Component.literal("Exclude"));parent.refreshEditedPreview();status="Original tags restored; map preview refreshed.";}).bounds(x+188,y+25,62,20).build());
        if(isBuilding()&&"way".equals(source.osmElementType))
            addRenderableWidget(Button.builder(Component.literal("Height"),b->minecraft.setScreen(new StudioBuildingHeight(this,parent,source)))
                    .bounds(x+252,y+25,46,20).build());
        addRenderableWidget(Button.builder(Component.literal("Back to map"),b->onClose()).bounds(x+94,height-29,110,20).build());
    }
    @Override public boolean mouseScrolled(double x,double y,double delta){offset=Math.max(0,Math.min(keys().size()-capacity(),offset-(int)Math.signum(delta)*2));return true;}
    @Override public boolean mouseClicked(double x,double y,int b){
        var list=keys();int i=(int)((y-45)/14)+offset;
        if(b==0&&y>=45&&y<45+14*capacity()&&i<list.size()){
            String k=list.get(i);key.setValue(k);value.setValue(edits.resolve(id,base).getOrDefault(k,""));return true;
        }return super.mouseClicked(x,y,b);
    }
    @Override public void render(GuiGraphics g,int mx,int my,float tick){
        g.fill(0,0,width,height,0xFF142126);g.drawCenteredString(font,title,width/2,5,0xFFA6ED91);
        g.drawCenteredString(font,font.plainSubstrByWidth(edits.matches(id,base)?status:"Source conflict: restore before editing",width-12),width/2,18,0xFFFFCC82);
        var list=keys();var current=edits.resolve(id,base);offset=Math.max(0,Math.min(offset,list.size()-capacity()));
        int w=(width-20)/3;
        for(int i=-1;i<capacity()&&i+offset<list.size();i++){
            String k=i<0?"":list.get(i+offset);String[] columns=i<0?new String[]{"Tag","Original","Local"}:new String[]{k,base.getOrDefault(k,"-"),current.getOrDefault(k,"-")};
            for(int j=0;j<3;j++)g.drawString(font,font.plainSubstrByWidth(columns[j],w-4),10+j*w,46+14*i,j==2?0xFFA6ED91:0xFFDBE6E9,false);
        }
        super.render(g,mx,my,tick);
    }
    @Override public void tick(){key.tick();value.tick();}
    @Override public void onClose(){minecraft.setScreen(parent);}
}
