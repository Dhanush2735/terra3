package net.buildtheearth.terraplusplus.client;

import java.util.Map;
import java.util.Locale;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Small metre/unit-aware editor for a building's OSM height tag. */
final class StudioBuildingHeight extends Screen {
    private final StudioTags returnScreen;
    private final WorldStudioScreen studio;
    private final OsmStructure source;
    private final Map<String,String> base;
    private EditBox heightInput;
    private String status="Set a positive height up to 400 m; OSM units are accepted.";

    StudioBuildingHeight(StudioTags returnScreen,WorldStudioScreen studio,OsmStructure source){
        super(Component.literal("Building height | way "+source.osmId));
        this.returnScreen=returnScreen;this.studio=studio;this.source=source;
        this.base=source.rawTags==null?Map.of():source.rawTags;
    }
    private void saveHeight(){
        String value=heightInput.getValue().trim();
        String lower=value.toLowerCase(Locale.ROOT);
        boolean hasUnit=lower.contains("m")||lower.contains("ft")||lower.contains("feet")||lower.contains("foot")
                ||lower.contains("in")||value.indexOf('\'')>=0||value.indexOf('"')>=0;
        if(!value.isEmpty()&&!hasUnit)value+=" m";
        double metres=OsmStructureIndex.parseDimensionMeters(value);
        if(!Double.isFinite(metres)||metres<=0||metres>400){
            status="Enter a valid height greater than 0 and no more than 400 m.";return;
        }
        value=String.format(Locale.ROOT,"%.2f m",metres);
        try{
            studio.edits.edit(source.osmId,base,"height",value);
            studio.refreshEditedPreview();
            returnScreen.heightChanged("Building height draft saved. Apply in Studio to save to this world.");
            minecraft.setScreen(returnScreen);
        }catch(IllegalArgumentException ex){status="Source tags conflict; restore the way before editing.";}
    }
    private void restoreSource(){
        try{
            studio.edits.edit(source.osmId,base,"height",base.get("height"));
            studio.refreshEditedPreview();
            returnScreen.heightChanged("Source building height restored in the draft.");
            minecraft.setScreen(returnScreen);
        }catch(IllegalArgumentException ex){status="Source tags conflict; restore the way before editing.";}
    }
    @Override protected void init(){
        heightInput=new EditBox(font,width/2-130,height/2-12,260,20,Component.literal("Height"));
        heightInput.setMaxLength(255);heightInput.setHint(Component.literal("e.g. 12.5 m or 40 ft"));
        String current=studio.edits.resolve(source.osmId,base).get("height");
        if(current==null||current.isBlank()){
            double inferred=source.resolvedHeightMetres();
            if(inferred>0)current=String.format(Locale.ROOT,"%.1f m",inferred);
        }
        if(current!=null)heightInput.setValue(current);
        addRenderableWidget(heightInput);
        addRenderableWidget(Button.builder(Component.literal("Set height"),b->saveHeight())
                .bounds(width/2-146,height-36,88,20).build());
        addRenderableWidget(Button.builder(Component.literal("Use source"),b->restoreSource())
                .bounds(width/2-52,height-36,104,20).build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"),b->onClose())
                .bounds(width/2+58,height-36,88,20).build());
    }
    @Override public void render(GuiGraphics g,int mouseX,int mouseY,float tick){
        g.fill(0,0,width,height,0xFF142126);
        g.drawCenteredString(font,title,width/2,16,0xFFA6ED91);
        g.drawCenteredString(font,"Height controls the building's wall height in the map preview and applied world.",width/2,height/2-49,0xFFDBE6E9);
        g.drawCenteredString(font,"Enter metres or an OSM unit (for example 12.5 m, 450 cm, or 40 ft).",width/2,height/2-31,0xFF9EB8BE);
        g.drawCenteredString(font,font.plainSubstrByWidth(status,width-20),width/2,height/2+21,0xFFFFCC82);
        super.render(g,mouseX,mouseY,tick);
    }
    @Override public void tick(){heightInput.tick();}
    @Override public void onClose(){minecraft.setScreen(returnScreen);}
}
