package net.buildtheearth.terraplusplus.client;

import net.buildtheearth.terraplusplus.config.TerraSpawnSettings;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import java.util.Locale;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.buildtheearth.terraplusplus.generator.TerraChunkGenerator;
import net.buildtheearth.terraplusplus.config.WorldWayPatch;
import java.util.concurrent.CompletableFuture;
import net.buildtheearth.terraplusplus.config.TerraWorldConfig;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex;


/** Native client-only spawn picker. The pending world is untouched until Apply. */
public final class WorldStudioScreen extends Screen {
    private static final ResourceLocation EARTH=new ResourceLocation("terraplusplus","textures/gui/world_studio.png");
    private final Screen parent;
    private final StudioAtlas atlas=new StudioAtlas();
    private final StudioGrids grids=new StudioGrids();
    private final StudioBasemap vectors=new StudioBasemap();
    private boolean namesOn=true,areasOn=true;
    private Button namesButton,areasButton;
    private final StudioMap map=new StudioMap();
    private static final int X=8,Y=29;
    final StudioEdits edits=new StudioEdits();
    private boolean overrideLoadAttempted;
    private String draft;
    private EditBox coordinates;
    private Button files,apply,locate,load,depth,inspect,sources;
    private boolean inspecting;
    private TerraWorldConfig config=TerraWorldTypeHelper.getPendingConfig();
    private StudioCamera camera;
    private Button terrainButton;
    private boolean relief;
    private volatile int terrainVersion;
    private boolean terrainBusy;
    private String terrainLabel="Terrain";
    private void fetchTerrain(){
        int ticket=++terrainVersion;
        if(!relief||camera==null||!attached||terrainBusy)return;
        terrainBusy=true;terrainLabel="DEM ...";
        var c=camera;var client=minecraft;double cx=c.cx,cy=c.cy;
        double width=Math.min(2600,Math.max(600,1.6*map.width/c.scale));
        double height=Math.min(2600,Math.max(600,1.6*map.height/c.scale));
        var cached=grids.find(c,width,height);
        if(cached!=null){c.terrain=cached;terrainBusy=false;terrainLabel="Flat";validateDraft();return;}
        CompletableFuture.supplyAsync(()->{
            var dem=new net.buildtheearth.terraplusplus.generator.TerraDensityFunctions();
            long start=System.nanoTime();
            try{
                return new StudioTerrain(48,cx,cy,width,height,(x,y)->{
                    if(!attached||terrainVersion!=ticket)throw new java.util.concurrent.CancellationException();
                    if(System.nanoTime()-start>25_000_000_000L)return Double.NaN;
                    var p=c.location(new StudioCamera.XY(x,y));return dem.previewMeters(p.lat(),p.lon());
                });
            }finally{dem.shutdown();}
        }).whenComplete((grid,error)->client.execute(()->{
            terrainBusy=false;
            if(!attached||camera==null||!relief)return;
            if(ticket!=terrainVersion||camera!=c){fetchTerrain();return;}
            if(error!=null||grid==null||!Double.isFinite(grid.base)){c.terrain=null;terrainLabel="No DEM";}
            else{grids.remember(c,grid);c.terrain=grid;terrainLabel="Flat";}
            validateDraft();
        }));
    }
    private static final String[] LABEL={"OSM","Microsoft","VIDA"};
    private final StudioGeometry[] layers=new StudioGeometry[3];
    private final boolean[] show={true,true,true};
    private final String[] state={"","",""};
    private final Button[] toggles=new Button[3];
    private final CompletableFuture<?>[] jobs=new CompletableFuture<?>[3];
    private final StudioTiles.Cache<OsmStructureIndex.OsmStructure> recent=new StudioTiles.Cache<>(s->{
        long count=s.nodes.length;
        if(s.innerRings!=null)for(var ring:s.innerRings)if(ring!=null)count+=ring.length;
        return count;
    });
    private volatile java.util.List<StudioTiles.Tile> window;
    private volatile boolean attached;
    private final java.util.concurrent.atomic.AtomicIntegerArray generation=new java.util.concurrent.atomic.AtomicIntegerArray(3);
    private final boolean[] dirty={true,true,true};
    private int lastMove;
    private record Frame(StudioGeometry geometry,int missing,int mask){}
    private final StudioProgress[] progress={new StudioProgress(),new StudioProgress(),new StudioProgress()};
    private int delay;
    private boolean comparing;
    private java.util.Set<StudioRoof> hidden=java.util.Set.of();
    private volatile int overlapVersion;
    private boolean overlapBusy;
    private int overlapDelay;
    private boolean filtering;
    private void refreshOverlap(){
        ++overlapVersion;overlapDelay=2;
        filtering=true;hidden=java.util.Set.of();
    }
    private void startOverlap(){
        int ticket=overlapVersion;
        filtering=false;
        var snapshot=new java.util.ArrayList<java.util.List<StudioRoof>>();
        for(int i=0;i<3;i++)snapshot.add(show[i]&&layers[i]!=null?layers[i].surfaceRoofs():java.util.List.of());
        if(snapshot.stream().filter(a->!a.isEmpty()).count()<2)return;
        filtering=true;overlapBusy=true;var client=minecraft;
        CompletableFuture.supplyAsync(()->StudioOverlap.resolve(snapshot,()->attached&&ticket==overlapVersion)).whenComplete((result,error)->client.execute(()->{
            overlapBusy=false;
            if(ticket!=overlapVersion||client.screen!=this)return;
            filtering=false;
            if(error!=null)status="Overlap filter unavailable | showing all";
            else hidden=result;
        }));
    }
    private Button compare,leftFold,rightFold,topView,angleView,sideView;
    private boolean leftOpen=true,rightOpen=true;
    private int step(){return Math.min(94,(width-66)/4);}
    private boolean widgetAt(double x,double y){
        for(Button b:new Button[]{leftFold,rightFold,topView,angleView,sideView,namesButton,areasButton,toggles[0],toggles[1],toggles[2],compare})
            if(b.visible&&b.isMouseOver(x,y))return true;
        return false;
    }
    private String status="";
    private int cut=500;
    private int abovePage;
    private double sx(double x){return x-X-map.width*.5;}
    private double sy(double y){return y-Y-map.height*.5;}
    private StudioMap.Point point(double x,double y){return camera==null?map.at(x-X,y-Y):camera.location(camera.ground(sx(x),sy(y)));}
    private void placeAndCopy(String text){
        coordinates.setValue(text);minecraft.keyboardHandler.setClipboard(text);
        status="Spawn marker set and coordinates copied: "+text;
    }
    private StudioTiles.Tile focus;
    private java.util.List<StudioTiles.Tile> warmed=java.util.List.of();
    private long firstData;
    private void prepare(StudioTiles.Tile tile){
        var tiles=StudioTiles.prewarm(map.enter(),map.width,map.height,tile,9);
        if(tiles.equals(warmed))return;
        warmed=tiles;
        for(int i=0;i<3;i++){
            if(jobs[i]!=null||i!=0&&!show[i])continue;
            int source=i,token=generation.get(i);var client=minecraft;
            var job=CompletableFuture.runAsync(()->StudioPreview.batch(source,tiles,recent,
                ()->attached&&generation.get(source)==token,0,null));
            jobs[i]=job;
            job.whenComplete((unused,error)->client.execute(()->{
                if(jobs[source]!=job)return;
                jobs[source]=null;
                if(attached&&client.screen==this&&window!=null&&(source==0||show[source]))request(source);
            }));
        }
    }
    private double zoomLeft,zoomX,zoomY;
    private long zoomClock;
    private void zoom(double x,double y,double factor){
        zoomX=x;zoomY=y;zoomClock=System.nanoTime();
        zoomLeft=Math.max(-4,Math.min(4,zoomLeft+Math.log(factor)));
    }
    private void advanceZoom(){
        if(zoomLeft==0)return;
        long now=System.nanoTime();double dt=Math.min(.06,(now-zoomClock)*1e-9);zoomClock=now;
        double step=Math.abs(zoomLeft)<.002?zoomLeft:zoomLeft*(1-Math.exp(-25*dt));
        zoomLeft-=step;double factor=Math.exp(step),x=zoomX,y=zoomY;
        if(camera==null){
            map.zoomAt(x-X,y-Y,factor);
            if(step>0&&map.scale()>=1500)prepare(StudioTiles.focus(map.at(x-X,y-Y)));
            if(map.detail()){
                var next=map.enter();
                if(next.scale>=next.coverScale(map.width,map.height)){
                    discard();camera=next;cut=500;updateTiles(true);
                }
            }
        }else if(factor<1&&camera.scale*factor<camera.coverScale(map.width,map.height)&&camera.northUp(Math.toRadians(3))){
            var p=point(x,y);double target=camera.scale*factor*111320;
            discard();inspecting=comparing=false;camera=null;status="";cut=500;
            map.anchor(p,x-X,y-Y,target);validateDraft();
        }else{camera.orbit(sx(x),sy(y),0,0,factor);delay=4;}
    }
    private void discard(){
        terrainVersion++;focus=null;firstData=0;
        for(int i=0;i<3;i++){dirty[i]=true;layers[i]=null;state[i]="";}
        window=null;progress[0].reset();progress[1].reset();progress[2].reset();overlapVersion++;overlapDelay=0;filtering=false;hidden=java.util.Set.of();
    }
    private void reset(){zoomLeft=0;discard();inspecting=comparing=false;camera=null;status="";cut=500;map.reset();validateDraft();}
    private void locate(StudioMap.Point p){detail(p);}
    private void detail(StudioMap.Point p){
        zoomLeft=0;discard();camera=new StudioCamera(p);camera.scale=Math.max(.08,Math.min(map.height/600.,map.width/900.));
        cut=500;updateTiles(true);
    }
    private void reload(){
        recent.clear();updateTiles(true);
    }
    void refreshEditedPreview(){
        if(camera==null){status="Tag draft saved; open Detail to preview it.";return;}
        camera.above=0;
        if(layers[0]!=null){layers[0].refresh(camera,edits);layers[0].buildings=show[0];}
        hidden=java.util.Set.of();refreshOverlap();
        status="Local tag changes applied to the map preview.";validateDraft();
    }
    private void updateTiles(boolean force){
        delay=0;lastMove=0;
        if(camera.scale>.16)focus=null;
        var plan=StudioTiles.prioritize(StudioTiles.plan(camera,map.width,map.height),focus);
        if(!force&&window!=null&&window.size()==plan.size()&&window.containsAll(plan)){
            var t=camera.terrain;
            if(relief&&!terrainBusy&&t!=null&&(Math.min(2600,1.6*map.width/camera.scale)>t.dx*t.n*1.2||Math.min(2600,1.6*map.height/camera.scale)>t.dy*t.n*1.2||Math.abs(camera.cx-t.x0-t.dx*t.n*.5)>t.dx*t.n*.2||Math.abs(camera.cy-t.y0-t.dy*t.n*.5)>t.dy*t.n*.2))fetchTerrain();
            return;
        }
        window=plan;progress[0].reset();progress[1].reset();progress[2].reset();fetchTerrain();
        status="OSM contributors (ODbL) | Microsoft | VIDA";
        for(int i=0;i<3;i++){
            dirty[i]=true;
            if(i==0||show[i]){state[i]="...";request(i);}else layers[i]=null;
        }
        validateDraft();
    }
    private void request(int i){
        if(window==null||jobs[i]!=null)return;
        var bounds=window;var client=minecraft;var projection=camera;int token=generation.get(i);
        int previous=progress[i].mask;
        boolean initial=i==0&&layers[0]==null;
        if(progress[i].stalled==0&&previous==0)state[i]="...";
        dirty[i]=true;
        var job=CompletableFuture.supplyAsync(()->{
            var batch=StudioPreview.batch(i,bounds,recent,()->attached&&window==bounds&&token==generation.get(i),previous,initial?rows->{
                var first=new StudioGeometry(projection,rows);
                client.execute(()->{
                    if(!attached||client.screen!=this||window!=bounds||camera!=projection||token!=generation.get(i))return;
                    if(!edits.isEmpty())first.refresh(camera,edits);
                    first.buildings=show[0];layers[0]=first;if(firstData==0)firstData=System.nanoTime();
                    state[0]=first.count()+"*";refreshOverlap();validateDraft();
                });
            }:null);
            if(batch==null||window!=bounds||token!=generation.get(i))return (Frame)null;
            return new Frame(batch.rows()==null||batch.readyMask()==0?null:new StudioGeometry(projection,batch.rows()),batch.missing(),batch.readyMask());
        });
        jobs[i]=job;
        job.whenComplete((frame,error)->client.execute(()->{
            if(jobs[i]!=job)return;
            jobs[i]=null;
            if(client.screen!=this||window==null)return;
            if(window!=bounds||token!=generation.get(i)){if(i==0||show[i])request(i);return;}
            if(error!=null){state[i]="error";validateDraft();return;}
            if(frame==null){if(i==0||show[i])request(i);return;}
            boolean partial=frame.missing()>0;
            if(frame.geometry()!=null){
                var result=frame.geometry();layers[i]=result;
                if(firstData==0&&result.count()>0)firstData=System.nanoTime();
                if(i==0){if(!edits.isEmpty())result.refresh(camera,edits);result.buildings=show[0];}
                state[i]=result.count()+(partial?"*":"");refreshOverlap();
            }else if(i==0)state[i]="retry";
            dirty[i]=partial;
            {
                String fraction=progress[i].update(frame.mask(),bounds.size());
                if(partial)state[i]=fraction;
            }
            validateDraft();
        }));
    }
    private void toggle(int i){
        show[i]=!show[i];
        if(i!=0&&!show[i])generation.incrementAndGet(i);
        if(i==0&&layers[0]!=null)layers[0].buildings=show[0];
        if(i!=0)progress[i].reset();
        if(camera==null){
            warmed=null;
            if(show[i]&&map.scale()>=1500)prepare(StudioTiles.focus(map.at(map.width*.5,map.height*.5)));
        }else if(show[i]&&(dirty[i]||layers[i]==null))request(i);
        refreshOverlap();
        validateDraft();
    }
    @Override public void removed(){vectors.close();attached=false;terrainVersion++;super.removed();}
    private double downX,downY;
    private double panX,panY;
    private int pressed=-1;
    private boolean moved;
    public WorldStudioScreen(Screen parent,String draft){
        super(Component.literal("Terra3 | World Studio"));this.parent=parent;
        if(parent instanceof CreateWorldScreen create&&create.getUiState().getSettings().selectedDimensions().overworld() instanceof TerraChunkGenerator generator){
            String saved=generator.studioChanges();if(!saved.isEmpty())edits.importJson(saved);
        }
        this.draft=draft.isBlank()?"0 0":draft;
    }
    private boolean applyWorldPatch(){
        if(!(parent instanceof CreateWorldScreen create))return edits.ids().isEmpty();
        var ui=create.getUiState();
        if(!(ui.getSettings().selectedDimensions().overworld() instanceof TerraChunkGenerator generator)){
            if(edits.ids().isEmpty())return true;
            status="Select the Terra world preset first. Export edits before leaving.";return false;
        }
        try{
            var patch=edits.ids().isEmpty()?WorldWayPatch.EMPTY:WorldWayPatch.parse(edits.exportJson());
            if(!generator.studioChanges().equals(patch.json())){
                var replacement=generator.withStudioChanges(patch);
                ui.updateDimensions((registries,dims)->dims.replaceOverworldGenerator(registries,replacement));
                if(ui.getSettings().selectedDimensions().overworld()!=replacement){status="World did not accept edits";return false;}
            }
            return true;
        }catch(RuntimeException ex){status="Cannot attach edits. Check pack size and world preset.";return false;}
    }
    private void button(int x,int y,int w,String label,Runnable action){
        addRenderableWidget(Button.builder(Component.literal(label),b->action.run()).bounds(x,y,w,20).build());
    }
    private boolean compact(){return !leftOpen&&!rightOpen;}
    private void resizeMap(){
        boolean compact=compact();
        int target=height-Y-(compact?28:54);
        if(map.height!=target){map.resize(width-16,target);delay=4;}
        coordinates.visible=files.visible=locate.visible=!compact;
        terrainButton.visible=!compact&&camera!=null;terrainButton.setMessage(Component.literal(terrainLabel));
        if(compact)coordinates.setFocused(false);
    }
    private Button tiltButton(String label,int x,int degrees){
        return addRenderableWidget(Button.builder(Component.literal(label),b->{
            if(camera!=null&&cut<0){camera.setTilt(degrees);delay=4;}
        }).bounds(x,Y+16,72,18).build());
    }
    private void loadLatestOverride(){
        if(overrideLoadAttempted)return;
        overrideLoadAttempted=true;
        readLatestOverride(false);
    }
    String reloadLatestOverride(){
        overrideLoadAttempted=true;
        return readLatestOverride(true);
    }
    private String readLatestOverride(boolean refreshPreview){
        try{
            var overrideDir=minecraft.gameDirectory.toPath().resolve("terra3/overrides");
            var latest=StudioEdits.latestFile(overrideDir);
            if(latest==null)return refreshPreview?status="No JSON override found in .minecraft/terra3/overrides.":status;
            edits.read(latest);
            if(refreshPreview)refreshEditedPreview();
            return status="Loaded "+edits.ids().size()+" modified ways from "+latest.getFileName()+". Click Apply to save to this world.";
        }catch(Exception ex){return status="Latest override could not be merged; existing draft kept. Check for conflicts.";}
    }
    @Override protected void init(){
        attached=true;
        loadLatestOverride();
        if(layers[0]!=null){layers[0].refresh(camera,edits);layers[0].buildings=show[0];}
        refreshOverlap();
        if(relief&&camera!=null&&camera.terrain==null)fetchTerrain();
        spacingDrag=sliding=false;pressed=-1;map.resize(width-16,height-Y-54);
        int bottom=height-24;
        coordinates=new EditBox(font,X,bottom-25,width-254,20,Component.literal("Spawn latitude and longitude"));
        coordinates.setMaxLength(80);coordinates.setValue(draft);addRenderableWidget(coordinates);
        files=addRenderableWidget(Button.builder(Component.literal("Edits: "+edits.ids().size()),b->minecraft.setScreen(new StudioFiles(this)))
                .bounds(width-241,bottom-25,68,20).build());
        locate=addRenderableWidget(Button.builder(Component.literal("Locate"),b->{
            var p=StudioMap.Point.parse(draft);if(p!=null)locate(p);
        }).bounds(width-168,bottom-25,57,20).build());
        apply=addRenderableWidget(Button.builder(Component.literal("Apply"),b->{
            var p=StudioMap.Point.parse(draft);if(p==null)return;
            if(!applyWorldPatch())return;
            TerraWorldTypeHelper.writePendingConfig(config);
            TerraSpawnSettings.set(p.lat(),p.lon());minecraft.setScreen(parent);
        }).bounds(width-105,bottom,97,20).build());
        load=addRenderableWidget(Button.builder(Component.literal("Detail"),b->{if(camera==null)detail(map.at(map.width*.5,map.height*.5));else reload();}).bounds(width-245,7,67,20).build());
        depth=addRenderableWidget(Button.builder(Component.literal("Below"),b->{comparing=false;camera.layer=camera.above=0;cut=cut>=0?-1:500;validateDraft();}).bounds(width-174,7,55,20).build());
        sources=addRenderableWidget(Button.builder(Component.literal("Sources"),b->
                minecraft.setScreen(new StudioPanel(this,config,v->config=v,null)))
                .bounds(74,bottom,63,20).build());
        inspect=addRenderableWidget(Button.builder(Component.literal("Inspect"),b->{
            comparing=false;inspecting=!inspecting;validateDraft();
        }).bounds(141,bottom,66,20).build());
        terrainButton=addRenderableWidget(Button.builder(Component.literal("Terrain"),b->{
            relief=!relief;
            if(!relief){terrainVersion++;camera.terrain=null;terrainLabel="Terrain";}
            else fetchTerrain();
            validateDraft();
        }).bounds(width-105,bottom-25,97,20).build());
        topView=tiltButton("Top view",X+22,0);
        angleView=tiltButton("Angle",X+96,65);
        sideView=tiltButton("Side",X+170,89);
        namesButton=addRenderableWidget(Button.builder(Component.literal("Names"),b->{namesOn=!namesOn;validateDraft();})
            .bounds(width-X-151,Y+36,55,16).build());
        areasButton=addRenderableWidget(Button.builder(Component.literal("Areas"),b->{areasOn=!areasOn;validateDraft();})
            .bounds(width-X-94,Y+36,53,16).build());
        int step=step();
        leftFold=addRenderableWidget(Button.builder(Component.literal("<"),b->{leftOpen=!leftOpen;validateDraft();})
                .bounds(X+2,Y+16,18,18).build());
        rightFold=addRenderableWidget(Button.builder(Component.literal(">"),b->{rightOpen=!rightOpen;validateDraft();})
                .bounds(width-X-20,Y+16,18,18).build());
        for(int i=0;i<3;i++){
            final int id=i;
            toggles[i]=addRenderableWidget(Button.builder(Component.literal(LABEL[i]),b->toggle(id))
                    .bounds(X+22+i*step,Y+16,step-2,18).build());
        }
        compare=addRenderableWidget(Button.builder(Component.literal("Compare"),b->{camera.above=0;comparing=!comparing;inspecting=false;validateDraft();})
            .bounds(width-X-20-step,Y+16,step-2,18).build());
        if(camera!=null){delay=4;for(int i=0;i<3;i++)if((dirty[i]||layers[i]==null)&&(i==0||show[i]))request(i);}
        coordinates.setResponder(v->{draft=v;validateDraft();});validateDraft();
        button(X,bottom,62,"Cancel",this::onClose);
        button(width-115,7,52,"Reset",this::reset);
        button(width-59,7,23,"-",()->zoom(X+map.width*.5,Y+map.height*.5,.8));
        button(width-32,7,24,"+",()->zoom(X+map.width*.5,Y+map.height*.5,1.25));
    }
    private void validateDraft(){resizeMap();boolean valid=StudioMap.Point.parse(draft)!=null;apply.active=locate.active=valid;
        files.active=sources.active=true;inspect.active=layers[0]!=null;
        for(int i=0;i<3;i++){
            toggles[i].visible=leftOpen&&cut>=0;
            String label=(!show[i]?"§7":i==0?"§a":i==1?"§b":"§6")+LABEL[i]+" "+(show[i]?(camera==null?"on":state[i]):"off");
            toggles[i].setMessage(Component.literal(label));
        }
        namesButton.visible=areasButton.visible=rightOpen&&cut>=0;
        namesButton.setMessage(Component.literal((namesOn?"§a":"§7")+"Names"));
        areasButton.setMessage(Component.literal((areasOn?"§a":"§7")+"Areas"));
        leftFold.visible=rightFold.visible=true;
        topView.visible=angleView.visible=sideView.visible=leftOpen&&camera!=null&&cut<0;
        leftFold.setMessage(Component.literal(leftOpen?"<":">"));
        rightFold.setMessage(Component.literal(rightOpen?">":"<"));
        compare.visible=rightOpen&&camera!=null&&cut>=0;
        inspect.visible=rightOpen;
        sources.visible=leftOpen;
        compare.setMessage(Component.literal(comparing?"End compare":"Compare"));
        load.setMessage(Component.literal(camera==null?"Detail":"Refresh"));
        inspect.setMessage(Component.literal(inspecting?"Inspect ON":"Inspect"));
        load.active=true;depth.active=camera!=null;
        depth.setMessage(Component.literal(cut>=0?"Below":"Surface"));coordinates.setTextColor(valid?0xC8F6B7:0xFF8888);}
    private boolean inside(double x,double y){return x>=X&&x<X+map.width&&y>=Y&&y<Y+map.height;}
    private boolean sliding,spacingDrag;
    private boolean depthTools(){return camera!=null&&cut<0&&leftOpen&&map.height>=105;}
    private int barX(){return X+22;}
    private int barWidth(){return Math.max(100,Math.min(218,map.width-44));}
    private void slide(double x){
        if(spacingDrag){camera.spacing=1+Math.round(16*Math.max(0,Math.min(1,(x-barX()-68)/(barWidth()-72))))/4.;return;}
        camera.layer=0;cut=StudioPassage.slider((x-barX()-4)/(barWidth()-8));}
    private void drawDepth(GuiGraphics g){
        int x=barX(),y=Y+36,w=barWidth();
        g.fill(x,y,x+w,y+50,0xF0122129);
        for(int i=0;i<5;i++){
            int a=x+i*w/5,b=x+(i+1)*w/5;
            g.fill(a+1,y+1,b-1,y+15,camera.layer==i?0xFF40795D:0xFF35495B);
            g.drawCenteredString(font,i==0?"All":"-"+i,(a+b)/2,y+4,0xFFFFFFFF);
        }
        g.drawString(font,String.format(Locale.ROOT,"Gap %.2fx",camera.spacing),x+3,y+36,0xFFE7FFD1,false);
        int gap=x+68+(int)Math.round((camera.spacing-1)*(w-72)/4);
        g.fill(x+68,y+39,x+w-3,y+41,0xFF72889C);
        g.fill(x+68,y+39,gap+1,y+41,0xFFFFBA61);
        g.fill(gap-2,y+34,gap+3,y+46,0xFFFFDB97);
        int handle=x+4+(int)Math.round((-cut-1)*(w-8)/95.0);
        g.fill(x+4,y+23,x+w-3,y+25,0xFF72889C);
        g.fill(x+4,y+23,handle+1,y+25,0xFFA6ED91);
        g.fill(handle-2,y+18,handle+3,y+30,0xFFE7FFD1);
    }
    private boolean upperTools(){return camera!=null&&cut>=0&&map.height>90;}
    private void compassLine(GuiGraphics g,int x0,int y0,int x1,int y1,int color){
        int steps=Math.max(1,Math.max(Math.abs(x1-x0),Math.abs(y1-y0)));
        for(int i=0;i<=steps;i++){
            int x=x0+(x1-x0)*i/steps,y=y0+(y1-y0)*i/steps;
            g.fill(x-1,y-1,x+2,y+2,color);
        }
    }
    private void navigation(GuiGraphics g){
        // Large, explicit north indicator in the clear lower-right of the map,
        // away from the provider, level and fold controls.
        int x=X+map.width-29,y=Y+map.height-34;
        double dx=camera==null?0:camera.northX(),dy=camera==null?-1:camera.northY();
        g.fill(x-22,y-25,x+23,y+23,0xE9152530);
        for(int i=0;i<24;i++){
            double a=i*Math.PI/12;int px=x+(int)Math.round(18*Math.cos(a)),py=y+(int)Math.round(18*Math.sin(a));
            g.fill(px,py,px+2,py+2,(i%6==0)?0xFFEAF5F2:0xFF82969C);
        }
        compassLine(g,x-5,y,x+5,y,0xFF9CAFB4);compassLine(g,x,y-5,x,y+5,0xFF9CAFB4);
        int tx=x+(int)Math.round(dx*12),ty=y+(int)Math.round(dy*12);
        compassLine(g,x,y,tx,ty,0xFFFF5D59);
        double px=-dy,py=dx;
        compassLine(g,tx,ty,tx-(int)Math.round(dx*5)+(int)Math.round(px*4),ty-(int)Math.round(dy*5)+(int)Math.round(py*4),0xFFFF5D59);
        compassLine(g,tx,ty,tx-(int)Math.round(dx*5)-(int)Math.round(px*4),ty-(int)Math.round(dy*5)-(int)Math.round(py*4),0xFFFF5D59);
        g.drawCenteredString(font,"N",x,y-23,0xFFFFFFFF);
        if(upperTools()){
            for(int slot=0;slot<=StudioAboveLevels.PER_PAGE;slot++){
                int level=StudioAboveLevels.value(abovePage,slot),a=barX()+slot*33;
                g.fill(a,Y+36,a+32,Y+51,camera.above==level?0xFF40795D:0xEE213542);
                g.drawCenteredString(font,slot==0?"All":"+"+level,a+16,Y+40,0xFFFFE5AD);
            }
            int back=barX()+165,next=barX()+188;
            g.fill(back,Y+36,back+22,Y+51,0xEE213542);g.drawCenteredString(font,"<",back+11,Y+40,0xFFFFFFFF);
            g.fill(next,Y+36,next+22,Y+51,0xEE213542);g.drawCenteredString(font,">",next+11,Y+40,0xFFFFFFFF);
            String selected=camera.above==0?"All levels":"Layer +"+camera.above;
            g.drawString(font,selected,barX()+214,Y+40,0xFFD6E6EA,false);
        }
    }
    @Override public boolean mouseClicked(double x,double y,int b){
        if(upperTools()&&x>=barX()&&x<barX()+210&&y>=Y+36&&y<Y+51){
            if(b==0){
                int rel=(int)x-barX();
                if(rel<33)camera.above=0;
                else if(rel<165){int slot=(rel-33)/33+1;camera.above=StudioAboveLevels.value(abovePage,slot);}
                else if(rel<188)abovePage=StudioAboveLevels.page(abovePage,-1);
                else abovePage=StudioAboveLevels.page(abovePage,1);
                comparing=false;validateDraft();
            }
            return true;
        }
        if(depthTools()&&x>=barX()&&x<barX()+barWidth()&&y>=Y+36&&y<Y+86){
            if(b==0){
                if(y<Y+52){camera.layer=(int)((x-barX())*5/barWidth());cut=-1;}
                else{sliding=true;spacingDrag=y>=Y+69;slide(x);}
            }
            return true;
        }
        if(widgetAt(x,y))return super.mouseClicked(x,y,b);
        if(!inside(x,y)||b<0||b>2)return super.mouseClicked(x,y,b);
        zoomLeft=0;coordinates.setFocused(false);pressed=b;downX=panX=x;downY=panY=y;moved=false;return true;
    }
    @Override public boolean mouseDragged(double x,double y,int b,double dx,double dy){
        if(b==0&&sliding){if(depthTools())slide(x);return true;}
        if(b!=pressed)return super.mouseDragged(x,y,b,dx,dy);
        if(moved||Math.hypot(x-downX,y-downY)>2){double u=moved?dx:x-downX,v=moved?dy:y-downY;
            if(b==0){
                focus=null;u=x-panX;v=y-panY;panX=x;panY=y;
                if(camera==null)map.pan(u,v);else camera.move(u,v);
            }
            if(b==2&&camera!=null)camera.orbit(sx(downX),sy(downY),u,v,1);
            if(camera!=null)delay=4;
            moved=true;}return true;
    }
    @Override public boolean mouseReleased(double x,double y,int b){
        if(b==0&&sliding){sliding=false;return true;}
        if(b!=pressed)return super.mouseReleased(x,y,b);
        if(b==0&&(moved||Math.hypot(x-downX,y-downY)>2))mouseDragged(x,y,b,0,0);
        pressed=-1;if(!moved&&inside(x,y)){
            var p=point(x,y);String text=String.format(Locale.ROOT,"%.6f %.6f",p.lat(),p.lon());
            if(b==0&&comparing&&camera!=null&&cut>=0){
                var hits=new java.util.ArrayList<String>();
                for(int i=0;i<3;i++)if(show[i]&&layers[i]!=null&&layers[i].contains(camera,sx(x),sy(y)))hits.add(LABEL[i]);
                status=hits.isEmpty()?"No visible ground footprint":(hits.size()>1?"Possible overlap: ":"Footprint: ")+String.join(" + ",hits);
                return true;
            }
            if(b==0&&inspecting){
                if(layers[0]==null){status="OSM still loading.";return true;}
                var feature=layers[0].pick(camera,sx(x),sy(y),cut);
                if(feature!=null)minecraft.setScreen(new StudioPanel(this,config,v->config=v,feature));
                else status="No OSM roof or line here.";
                return true;
            }
            if(b==1)placeAndCopy(text);
            else if(b==2){if(camera==null)map.center(p.lat(),p.lon());else{camera.move(-sx(x),-sy(y));delay=4;}}
        }return true;
    }
    @Override public boolean mouseScrolled(double x,double y,double delta){
        if(pressed==2&&camera!=null){moved=true;camera.orbit(sx(downX),sy(downY),delta*20,0,1);delay=4;return true;}
        if(depthTools()&&x>=barX()&&x<barX()+barWidth()&&y>=Y+36&&y<Y+86){
            if(y<Y+52){camera.layer=Math.min(12,Math.max(0,camera.layer-(int)Math.signum(delta)));cut=-1;return true;}
            if(y>=Y+69){camera.spacing=Math.min(5,Math.max(1,camera.spacing+Math.signum(delta)*.25));return true;}
            camera.layer=0;cut=Math.max(-96,Math.min(-1,cut+(int)Math.signum(delta)));return true;
        }
        if(!inside(x,y))return super.mouseScrolled(x,y,delta);
        zoom(x,y,Math.pow(1.25,delta));return true;
    }
    private void overview(GuiGraphics g){
        int w=(int)Math.round(360*map.horizontal()),h=(int)Math.round(180*map.scale());
        int left=X+(int)Math.round(map.x(-180)),top=Y+(int)Math.round(map.y(90));
        for(int offset=-w;offset<=w;offset+=w)g.blit(EARTH,left+offset,top,w,h,0f,0f,2048,1024,2048,1024);
        StudioGeometry.regional(g,map,X,Y);
        if(camera==null)vectors.paint(g,map,X,Y,areasOn,true,null);
    }
    private void atlasLabels(GuiGraphics g){
        for(var label:atlas.layout(map,font::width)){
            int x=X+label.x(),y=Y+label.y(),half=label.width()/2;
            g.fill(x-half,y-6,x+half+1,y+6,0x99132430);
            g.drawString(font,label.name(),x-half+4,y-4,label.country()?0xFFBAEDA7:0xFFF7E4BC,false);
        }
    }
    @Override public void render(GuiGraphics g,int mx,int my,float partial){
        if(pressed==0&&!sliding&&(mx!=(int)panX||my!=(int)panY))mouseDragged(mx,my,0,0,0);
        advanceZoom();
        g.fill(0,0,width,height,0xFF142126);g.drawString(font,width>=380?title:Component.literal("Terra3"),10,13,0xAFF48C,false);
        g.enableScissor(X,Y,X+map.width,Y+map.height);
        vectors.clear();
        if(camera!=null){
            double loaded=StudioTiles.blend(firstData,System.nanoTime());
            double overviewLimit=camera.coverScale(map.width,map.height);
            if(cut>=0&&camera.pitch==0&&camera.yaw==0&&(camera.scale<overviewLimit*1.4||loaded<1)){
                map.anchor(camera.geo(0,0),map.width*.5,map.height*.5,camera.scale*111320);
                overview(g);
                int fade=(int)Math.max(0,Math.min(255,(camera.scale/overviewLimit-1)*637.5)*loaded);
                if(fade>0)g.fill(X,Y,X+map.width,Y+map.height,(fade<<24)|0x283B40);
            }else g.fill(X,Y,X+map.width,Y+map.height,cut<0?0xFF121D2B:0xFF283B40);
            if(layers[0]!=null)layers[0].areas=areasOn;
            StudioGeometry.drawMap(g,layers,show,camera,X,Y,map.width,map.height,cut,comparing,hidden,vectors,map,areasOn);
        }
        else {
        overview(g);
        }
        if(namesOn&&cut>=0&&(camera==null||camera.above==0)){
            if(!vectors.labels(g,map,X,Y)&&camera==null)atlasLabels(g);
        }
        if(cut>=0&&(camera!=null||map.scale()>=40)){
            String credit="OpenFreeMap © OpenMapTiles © OSM contributors";
            int row=Y+map.height-26;
            g.fill(X,row,X+font.width(credit)+7,row+12,0xCF122129);
            g.drawString(font,credit,X+3,row+2,0xFFE6F1EA,false);
        }
        var p=StudioMap.Point.parse(draft);
        if(p!=null){int x=X+(int)Math.round(map.x(p.lon())),y=Y+(int)Math.round(map.y(p.lat()));
            if(camera!=null){var local=camera.local(p.lat(),p.lon());var at=camera.project(local,camera.relief(local));x=X+map.width/2+(int)Math.round(at.x());y=Y+map.height/2+(int)Math.round(at.y());}
            g.fill(x-7,y,x+8,y+1,0xFFFAFFCB);g.fill(x,y-2,x+1,y+5,0xFFFAFFCB);g.fill(x-4,y-9,x+5,y,0xFF132922);g.fill(x-3,y-8,x+4,y-1,0xFFACFA83);g.fill(x-1,y-2,x+2,y+2,0xFFACFA83);}
        if(!status.isEmpty()){
            String info=(camera==null?"":(cut<0?(camera.layer==0?"Cut "+cut+"m":"Layer -"+camera.layer):"Surface")+" | "+Math.round(Math.toDegrees(camera.pitch))+"° | ")+status;
            g.fill(X,Y,X+map.width,Y+14,0xCF122129);g.drawString(font,font.plainSubstrByWidth(info,map.width-8),X+4,Y+3,0xFFA6ED91,false);
        }
        navigation(g);
        if(depthTools())drawDepth(g);
        String hint=camera==null?"Offline overview | Natural Earth":cut<0?"Underground preview":comparing?"Compare | outlines":filtering?"Surface | comparing footprints...":"Surface | "+hidden.size()+" overlaps hidden";
        if(inside(mx,my)&&(camera==null||!relief)){var v=point(mx,my);hint=String.format(Locale.ROOT,"%.5f, %.5f  |  Left click: none | Right click: place + copy | Left drag: pan",v.lat(),v.lon());if(camera!=null&&cut>=0&&!comparing)hint+=filtering?" | Filtering...":" | Hidden: "+hidden.size();}
        if(inside(mx,my)&&camera!=null&&relief){
            var ground=camera.ground(sx(mx),sy(my));var geo=camera.location(ground);
            double z=camera.terrain==null?Double.NaN:camera.terrain.at(ground);
            hint=String.format(Locale.ROOT,"%.5f %.5f | %s",geo.lat(),geo.lon(),Double.isFinite(z)?Math.round(z)+" m":terrainBusy?"DEM loading":"No elevation");
        }
        g.fill(X,Y+map.height-14,X+font.width(hint)+8,Y+map.height,0xCF122129);
        g.drawString(font,hint,X+4,Y+map.height-11,0xE4F2F3,false);g.disableScissor();
        String help=compact()?"Open arrows for controls":comparing&&cut>=0?"Click ground footprint":!edits.isEmpty()?"Apply to save edits":inspecting?"Inspect ON: click feature to edit":camera!=null?"Left click: none   Left drag: pan   Wheel: zoom":apply.active?"Left click: none   Drag: pan   Wheel: zoom":"Enter latitude (-90..90) and longitude (-180..180)";
        g.drawCenteredString(font,font.plainSubstrByWidth(help,Math.max(0,width-325)),width/2+53,height-18,0xACBFC5);
        super.render(g,mx,my,partial);
    }
    @Override public void tick(){
        coordinates.tick();if(camera==null)return;
        if(overlapDelay>0&&!overlapBusy&&--overlapDelay==0)startOverlap();
        for(int i=0;i<=2;i++)if((i==0||show[i])&&progress[i].tick())request(i);
        if(delay>0&&(--delay<=0||++lastMove>=10)){
            if(Math.abs(camera.cy)>8000||Math.abs(camera.cx)>80000){
                var next=new StudioCamera(camera.geo(0,0));
                next.pitch=camera.pitch;next.yaw=camera.yaw;next.scale=camera.scale;next.spacing=camera.spacing;next.layer=camera.layer;next.above=camera.above;camera=next;firstData=0;focus=null;
                for(int i=0;i<3;i++)layers[i]=null;
                refreshOverlap();updateTiles(true);
            }else updateTiles(false);
        }
    }
    @Override public void onClose(){minecraft.setScreen(parent);}
}
