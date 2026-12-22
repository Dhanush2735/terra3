package net.buildtheearth.terraplusplus.client;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class StudioFiles extends Screen {
    private final WorldStudioScreen parent;
    private String status="Drop a version 4 tag/exclusion JSON here to import.";
    StudioFiles(WorldStudioScreen parent){super(Component.literal("Local map changes"));this.parent=parent;}
    @Override protected void init(){
        addRenderableWidget(Button.builder(Component.literal("Export All"),b->{
            try{status="Saved: "+parent.edits.write(minecraft.gameDirectory.toPath().resolve("terra3/overrides")).getFileName();}
            catch(Exception ex){status="Nothing to export or file write failed.";}
        }).bounds(width/2-140,height-32,88,20).build());
        addRenderableWidget(Button.builder(Component.literal("Load Latest"),b->status=parent.reloadLatestOverride())
                .bounds(width/2-48,height-32,100,20).build());
        addRenderableWidget(Button.builder(Component.literal("Back"),b->onClose()).bounds(width/2+56,height-32,80,20).build());
    }
    @Override public void onFilesDrop(List<Path> paths){
        if(paths.size()!=1){status="Drop one JSON file at a time.";return;}
        try{parent.edits.read(paths.get(0));parent.refreshEditedPreview();status="Imported and preview refreshed. Click Apply in Studio to save.";}
        catch(Exception ex){status="Invalid, conflicting or unsupported pack. No changes.";}
    }
    @Override public void render(GuiGraphics g,int x,int y,float tick){
        g.fill(0,0,width,height,0xFF142126);g.drawCenteredString(font,title,width/2,12,0xFFA6ED91);
        String[] lines={parent.edits.ids().size()+" modified ways | World draft",status,"Override folder: .minecraft/terra3/overrides/","Load Latest rereads the newest JSON; imported edits remain a draft.","Back → Apply → create a new world; existing chunks do not regenerate."};
        for(int i=0;i<lines.length;i++)g.drawCenteredString(font,font.plainSubstrByWidth(lines[i],width-16),width/2,40+i*18,i==1?0xFFFFCC82:0xFFCEE1DE);
        super.render(g,x,y,tick);
    }
    @Override public void onClose(){minecraft.setScreen(parent);}
}
