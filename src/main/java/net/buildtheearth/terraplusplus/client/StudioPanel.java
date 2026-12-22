package net.buildtheearth.terraplusplus.client;

import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.*;
import java.util.function.Consumer;

/** Modal editor for draft source switches, or a read-only inspector for a picked OSM outline. */
final class StudioPanel extends Screen {
    private final Screen parent;
    private final Consumer<TerraWorldConfig> save;
    private TerraWorldConfig config;
    private final OsmStructure feature;
    private final List<String> rows=new ArrayList<>();
    private int offset;
    StudioPanel(Screen parent,TerraWorldConfig config,Consumer<TerraWorldConfig> save,OsmStructure feature){
        super(Component.literal(feature==null?"Building sources":"OSM feature inspector"));
        this.parent=parent;this.config=config;this.save=save;this.feature=feature;
        if(feature!=null){
            Map<String,String> tags=feature.rawTags==null?Map.of():feature.rawTags;
            if(parent instanceof WorldStudioScreen studio&&"way".equals(feature.osmElementType)&&studio.edits.modified(feature.osmId)){
                boolean matches=studio.edits.matches(feature.osmId,tags);
                rows.add(!matches?"Conflict | original tags shown":studio.edits.excluded(feature.osmId)?"Excluded from OSM generation":"Local draft | Apply to save");
                tags=studio.edits.resolve(feature.osmId,tags);
            }
            rows.add("Layer: "+tags.getOrDefault("layer","-")+"    Level: "+tags.getOrDefault("level","-"));
            rows.add("Nodes: "+feature.nodes.length+"    Source type: "+feature.type);
            new TreeMap<>(tags).forEach((k,v)->rows.add(k+" = "+v));
        }
    }
    private void toggle(int y,String label,boolean value,Consumer<Boolean> update){
        addRenderableWidget(CycleButton.onOffBuilder(value).create(width/2-115,y,230,20,
                Component.literal(label),(btn,v)->update.accept(v)));
    }
    @Override protected void init(){
        if(feature==null){
            toggle(48,"OSM buildings",config.buildings,v->config=config.withBuildings(v));
            toggle(73,"VIDA buildings",config.vidaBuildings,v->config=config.withVidaBuildings(v));
            toggle(98,"Microsoft buildings",config.overtureBuildings,v->config=config.withMicrosoftBuildings(v));
        }
        if(feature!=null && feature.osmId>0 && "way".equals(feature.osmElementType) && parent instanceof WorldStudioScreen studio)
            addRenderableWidget(Button.builder(Component.literal("Edit tags"),b->minecraft.setScreen(new StudioTags(studio,feature)))
                    .bounds(width/2-50,height-68,100,20).build());
        addRenderableWidget(Button.builder(Component.literal(feature==null?"Keep settings":"Copy OSM ID"),b->{
            if(feature==null){save.accept(config);onClose();}
            else minecraft.keyboardHandler.setClipboard(Long.toString(feature.osmId));
        }).bounds(width/2-115,height-30,112,20).build());
        addRenderableWidget(Button.builder(Component.literal(feature==null?"Cancel":"Back"),b->onClose())
                .bounds(width/2+3,height-30,112,20).build());
    }
    private int capacity(){return Math.max(1,(height-132)/14);}
    @Override public boolean mouseScrolled(double x,double y,double amount){
        if(feature==null)return super.mouseScrolled(x,y,amount);
        offset=Math.max(0,Math.min(Math.max(0,rows.size()-capacity()),offset-(int)Math.signum(amount)*3));return true;
    }
    @Override public void render(GuiGraphics g,int x,int y,float tick){
        g.fill(0,0,width,height,0xFF142126);g.drawCenteredString(font,title,width/2,12,0xFFAFF48C);
        if(feature==null){
            g.drawCenteredString(font,"Generation settings | Separate from preview",width/2,30,0xFFC0D1D6);
            g.drawCenteredString(font,"Keep settings, then Apply in World Studio.",width/2,131,0xFFB1C7CF);
        }else{
            g.drawCenteredString(font,feature.osmElementType+" "+feature.osmId+"  |  "+feature.type,width/2,30,0xFFDDDDDD);
            g.drawCenteredString(font,font.plainSubstrByWidth(Objects.toString(feature.name,""),width-20),width/2,45,0xFFF2C579);
            offset=Math.min(offset,Math.max(0,rows.size()-capacity()));
            for(int i=0;i<capacity()&&i+offset<rows.size();i++){
                int top=60+i*14;g.fill(10,top,width-10,top+13,i%2==0?0xFF20333B:0xFF1B2B31);
                g.drawString(font,font.plainSubstrByWidth(rows.get(i+offset),width-32),16,top+2,0xFFE6F0F3,false);
            }
            if(rows.size()>capacity())g.drawCenteredString(font,"Scroll for more tags",width/2,height-43,0xFFACBFC5);
        }
        super.render(g,x,y,tick);
    }
    @Override public void onClose(){minecraft.setScreen(parent);}
}
