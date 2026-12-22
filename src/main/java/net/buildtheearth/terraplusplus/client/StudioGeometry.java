package net.buildtheearth.terraplusplus.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.*;
import net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.OsmStructure;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import java.util.*;
import net.buildtheearth.terraplusplus.generator.osm.StudioDepth;

/** Batches the overview outlines. This is a tag preview, not generated terrain. */
final class StudioGeometry {
    private record Shape(OsmStructure source,StudioCamera.XY[] points,int color,boolean buried,double floor,double height,boolean building,double width,StudioRoof mesh,StudioBounds bounds,StudioPassage passage){}
    private final List<OsmStructure> rows;
    private final List<Shape> shapes=new ArrayList<>();
    private static double number(String s){try{double d=Double.parseDouble(s);return Double.isFinite(d)?d:0;}catch(RuntimeException ex){return 0;}}
    StudioGeometry(StudioCamera camera,List<OsmStructure> list){
        rows=list;refresh(camera,new StudioEdits());
    }
    private static java.awt.geom.Area outline(OsmStructure host){
        var path=new java.awt.geom.Path2D.Double(java.awt.geom.Path2D.WIND_EVEN_ODD);
        path.moveTo(host.nodes[0].lon,host.nodes[0].lat);
        for(int j=1;j<host.nodes.length;j++)path.lineTo(host.nodes[j].lon,host.nodes[j].lat);
        path.closePath();
        if(host.innerRings!=null)for(var ring:host.innerRings)if(ring!=null&&ring.length>=3){
            path.moveTo(ring[0].lon,ring[0].lat);
            for(int j=1;j<ring.length;j++)path.lineTo(ring[j].lon,ring[j].lat);path.closePath();
        }
        return new java.awt.geom.Area(path);
    }
    private double routeBand(OsmStructure s,Map<String,String> tags,Map<OsmStructure,java.awt.geom.Area> hosts){
        double band=StudioDepth.band(tags),mapped=StudioDepth.mapped(tags);
        if(band<=0||mapped<=0||band==mapped)return band;
        double[] lat=new double[s.nodes.length],lon=new double[s.nodes.length];
        for(int i=0;i<lat.length;i++){lat[i]=s.nodes[i].lat;lon[i]=s.nodes[i].lon;}
        for(var b:rows){
            if(!b.isArea||b.nodes.length<3||b.minLat>s.minLat||b.minLon>s.minLon||b.maxLat<s.maxLat||b.maxLon<s.maxLon)continue;
            if(!b.type.name().equals("BUILDING")&&!b.type.name().equals("BUILDING_PART"))continue;
            if(StudioDepth.inside(s.type.name(),tags,b.subType,lat,lon,hosts.computeIfAbsent(b,StudioGeometry::outline)))return mapped;
        }
        return band;
    }
    private static double base(Shape s,StudioCamera c){return s.building?c.foundation(s.points,s.buried):0;}
    private static double bottom(Shape s,StudioCamera c,StudioCamera.XY p,double base){
        return c.depth(s.floor)+(s.building&&s.buried?base:c.relief(p));
    }
    private static double elevation(Shape s,StudioCamera c,StudioCamera.XY p,double base){return s.building?base:c.relief(p);}
    void refresh(StudioCamera camera,StudioEdits edits){
        selected=null;shapes.clear();var hosts=new IdentityHashMap<OsmStructure,java.awt.geom.Area>();
        for(var s:rows){
            if(s.nodes.length<2)continue;
            int color=switch(s.type){
                case BUILDING,BUILDING_PART -> s.underground?0xFFC899FF:0xFF58D99D;
                case RAILWAY,PLATFORM -> 0xFFFFBB58;
                case ROAD,BRIDGE -> 0xFFB9BEB5;
                case FOOTWAY,CYCLEWAY -> "steps".equals(s.subType)?0xFFFF83B1:0xFF79BAD1;
                case BURIED_WATERWAY -> 0xFF478CFF;
                case GARDEN,PARK -> 0xFF376C51;
                case FOREST -> 0xFF285440;
                case FARMLAND,MEADOW -> 0xFF516D49;
                case PARKING -> 0xFF46525A;
                case SAND -> 0xFF98865A;
                case POOL -> 0xFF337FA2;
                default -> 0;
            };
            if("microsoft".equals(s.osmElementType))color=0xFF61ADFF;
            if("vida".equals(s.osmElementType))color=0xFFFFAA54;
            if(color==0)continue;
            var points=new StudioCamera.XY[s.nodes.length];
            for(int i=0;i<points.length;i++)points[i]=camera.local(s.nodes[i].lat,s.nodes[i].lon);
            boolean building=s.type==net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType.BUILDING
                    ||s.type==net.buildtheearth.terraplusplus.generator.osm.OsmStructureIndex.StructureType.BUILDING_PART;
            Map<String,String> base=s.rawTags==null?Map.of():s.rawTags;
            boolean modified="way".equals(s.osmElementType)&&edits.modified(s.osmId);
            boolean valid=modified&&edits.matches(s.osmId,base);
            var tags=valid?edits.resolve(s.osmId,base):base;
            double[] rooms=building?StudioDepth.rooms(tags):new double[0];
            boolean route=switch(s.type){case ROAD,RAILWAY,FOOTWAY,CYCLEWAY,PLATFORM,BURIED_WATERWAY -> true;default -> false;};
            double band=building?(rooms.length>0?rooms[0]:0):route?routeBand(s,tags,hosts):s.underground?1:0;
            boolean buried=band>0;
            double floor=buried?StudioDepth.floor(band):StudioStyle.elevated(s.type.name(),tags,valid&&!tags.containsKey("layer")&&base.containsKey("layer")?0:s.layer);
            if(floor>0)color=0xFFFFD477;
            double levels=number(tags.get("building:levels"));
            boolean changedHeight=valid&&(!Objects.equals(tags.get("height"),base.get("height"))||!Objects.equals(tags.get("building:levels"),base.get("building:levels")));
            double h=!building?0:buried?5:StudioStyle.buildingHeight(tags.get("height"),levels,s.height,s.levels,
                    s.roofHeight,s.subType,s.roofShape,changedHeight);
            if(modified)color=!valid?0xFFFFCC55:edits.excluded(s.osmId)?0xFFFF7766:0xFFED98FF;
            StudioRoof mesh=null;
            double width=StudioStyle.width(s.type.name(),s.subType,s.explicitWidth);
            if((building||s.isArea&&(floor>0||width==0||s.type.name().equals("PLATFORM")))&&points.length>=3){
                var rings=new ArrayList<StudioCamera.XY[]>();rings.add(points);
                if(s.innerRings!=null)for(var ring:s.innerRings){
                    if(ring==null||ring.length<3)continue;
                    var inner=new StudioCamera.XY[ring.length];
                    for(int i=0;i<ring.length;i++)inner[i]=camera.local(ring[i].lat,ring[i].lon);
                    rings.add(inner);
                }
                mesh=new StudioRoof(rings);
            }
            var bounds=StudioBounds.of(points);
            var passage=buried&&route&&mesh==null&&points.length>1&&width>0?
                StudioPassage.make(points,width,floor,s.type.name(),tags):null;
            shapes.add(new Shape(s,points,color,buried,floor,h,building,width,mesh,bounds,passage));
            if(building){
                double[] bands=buried?rooms:StudioDepth.basements(tags);
                for(int k=buried?1:0;k<bands.length;k++)shapes.add(new Shape(s,points,modified?color:0xFFC899FF,true,StudioDepth.floor(bands[k]),5,true,width,mesh,bounds,null));
            }
        }
        shapes.sort(Comparator.comparingDouble(a->Math.max(0,a.floor)));
    }
    List<StudioRoof> surfaceRoofs(){return shapes.stream().filter(s->s.building&&!s.buried).map(Shape::mesh).filter(Objects::nonNull).toList();}
    boolean buildings=true,areas=true;
    private boolean areaHidden(Shape s){
        return !areas&&!s.buried&&!s.building&&s.mesh!=null&&s.width==0;
    }
    boolean contains(StudioCamera camera,double x,double y){
        if(!buildings)return false;
        var p=camera.ground(x,y);
        for(var s:shapes)if(s.building&&!s.buried&&s.mesh!=null&&s.mesh.contains(p.x(),p.y()))return true;
        return false;
    }
    int count(){return shapes.size();}
    private Shape selected;
    OsmStructure pick(StudioCamera camera,double x,double y,int cut){
        double best=5.0; selected=null;Shape roofHit=null;double highest=Double.NEGATIVE_INFINITY;
        for(var s:shapes){
            if(areaHidden(s))continue;
            if(s.passage!=null){
                if(cut<0)for(var raw:s.passage.spans()){
                    var seg=raw.visible(cut,camera.layer);if(seg==null)continue;
                    var a=camera.project(seg.a(),camera.depth(seg.start())+camera.relief(seg.a()));
                    var b=camera.project(seg.b(),camera.depth(seg.end())+camera.relief(seg.b()));
                    double distance=StudioCamera.distance(x,y,a,b);
                    if(distance<=best){selected=s;best=distance;}
                }
                continue;
            }
            if((s.building&&!s.buried&&!buildings)||s.buried!=(cut<0)||s.floor>cut||!camera.includes(s.floor))continue;
            double top=StudioStyle.cap(s.floor,s.height,cut);
            double anchor=base(s,camera),plane=anchor+(s.buried?camera.depth(s.floor):top);
            if(s.building&&s.mesh!=null&&plane>highest){
                var roofPoint=camera.atHeight(x,y,plane);
                if(s.mesh.contains(roofPoint.x(),roofPoint.y())){highest=plane;roofHit=s;}
            }
            StudioCamera.XY prev=null;
            for(var p:s.points){
                var now=camera.project(p,top+camera.shift(s.floor)+elevation(s,camera,p,anchor));
                double distance=prev==null?Double.POSITIVE_INFINITY:StudioCamera.distance(x,y,prev,now);
                if(s.building && camera.pitch>.01 && top>s.floor)
                    distance=Math.min(distance,StudioCamera.distance(x,y,now,camera.project(p,bottom(s,camera,p,anchor))));
                if(distance<=best){selected=s;best=distance;}
                prev=now;
            }
        }
        if(roofHit!=null&&(cut>=0||selected==null))selected=roofHit;
        return selected==null?null:selected.source;
    }
    private static int shade(int rgb,double strength){
        return 0xff000000|((int)(((rgb>>16)&255)*strength)<<16)|((int)(((rgb>>8)&255)*strength)<<8)|(int)((rgb&255)*strength);
    }
    private record FaceWriter(BufferBuilder b,Matrix4f pose,StudioCamera cam,float ox,float oy,double unit){
        void point(StudioCamera.XY p,double h,int rgb){
            absolute(p,h+cam.relief(p),rgb);
        }
        void absolute(StudioCamera.XY p,double h,int rgb){
            var q=cam.project(p,h);
            float z=unit==0?0:(float)Math.max(1,Math.min(399,200+unit*StudioRoof.depth(cam,p,h)));
            b.vertex(pose,ox+(float)q.x(),oy+(float)q.y(),z).color(rgb).endVertex();
        }
        void strip(StudioPassage.Span t,double left,double right,double a,double d,int color){
            absolute(t.side(t.a(),left),a,color);absolute(t.side(t.b(),left),d,color);
            absolute(t.side(t.b(),right),d,color);absolute(t.side(t.a(),right),a,color);
        }
        void corridor(StudioPassage.Span t,StudioPassage pass,int cut,int rgb){
            double a=cam.depth(t.start())+cam.relief(t.a()),d=cam.depth(t.end())+cam.relief(t.b());
            strip(t,-1,1,a,d,shade(rgb,.84));
            if(pass.rail())for(int k=-1;k<=1;k+=2)strip(t,k*.4-.05,k*.4+.05,a,d,0xFF473932);
            if(cam.pitch<.001)return;
            double ha=a+Math.min(pass.wall(),cut-t.start()),hd=d+Math.min(pass.wall(),cut-t.end());
            for(int k=-1;k<=1;k+=2){
                var p=t.side(t.a(),k);var q=t.side(t.b(),k);int side=shade(rgb,k<0?.47:.65);
                absolute(p,a,side);absolute(q,d,side);absolute(q,hd,side);absolute(p,ha,side);
                strip(t,k*.89,k,ha,hd,rgb);
            }
        }
        void draw(Shape s,int color,int cut,boolean full){
            double top=StudioStyle.cap(s.floor,s.height,cut);
            double anchor=base(s,cam);
            if(cam.pitch>0&&top>s.floor&&(full||cam.terrain!=null||StudioBounds.drawWalls(cam.scale,cam.pitch,top-s.floor)))for(var ring:s.mesh.rings)for(int j=0;j<ring.length;j++){
                var a=ring[j];var d=ring[(j+1)%ring.length];
                double dx=d.x()-a.x(),dy=d.y()-a.y(),length=Math.hypot(dx,dy);
                if(length<1e-6)continue;
                int side=shade(color,.39+.29*Math.abs(.6*dx+.8*dy)/length);
                absolute(a,bottom(s,cam,a,anchor),side);absolute(d,bottom(s,cam,d,anchor),side);
                absolute(d,top+cam.shift(s.floor)+anchor,side);absolute(a,top+cam.shift(s.floor)+anchor,side);
            }
            if(s.buried){top=cam.depth(s.floor);color=shade(color,.55);}
            for(var q:s.mesh.roof){
                if(s.building){
                    absolute(q.a(),top+anchor,color);absolute(q.b(),top+anchor,color);
                    absolute(q.c(),top+anchor,color);absolute(q.d(),top+anchor,color);continue;
                }
                point(q.a(),top,color);point(q.b(),top,color);point(q.c(),top,color);point(q.d(),top,color);
            }
        }
    }
    static void drawMap(GuiGraphics g,StudioGeometry[] layers,boolean[] show,StudioCamera camera,int x,int y,int w,int h,int cut,boolean compare,Set<StudioRoof> hidden,StudioBasemap vectors,StudioMap map,boolean areas){
        if(camera.terrain!=null&&cut>=0){
            var t=camera.terrain;g.flush();RenderSystem.disableCull();
            try{
                RenderSystem.setShader(GameRenderer::getPositionColorShader);
                var b=Tesselator.getInstance().getBuilder();
                b.begin(VertexFormat.Mode.QUADS,DefaultVertexFormat.POSITION_COLOR);
                var terrain=new FaceWriter(b,g.pose().last().pose(),camera,x+w*.5f,y+h*.5f,0);
                for(int j=0;j<t.n;j++)for(int i=0;i<t.n;i++){
                    var a=new StudioCamera.XY(t.x0+i*t.dx,t.y0+j*t.dy);
                    var r=new StudioCamera.XY(a.x()+t.dx,a.y());
                    var q=new StudioCamera.XY(r.x(),a.y()+t.dy);
                    var l=new StudioCamera.XY(a.x(),q.y());
                    double z=t.at(a),east=t.at(r),south=t.at(l);
                    if(!Double.isFinite(z+east+south+t.at(q)))continue;
                    double light=Math.max(.48,Math.min(1.25,.84+.7*((east-z)/t.dx+(south-z)/t.dy)));
                    int rgb=shade(0xFF405B53,light);
                    terrain.point(a,0,rgb);terrain.point(r,0,rgb);terrain.point(q,0,rgb);terrain.point(l,0,rgb);
                }
                BufferUploader.drawWithShader(b.end());
            }finally{RenderSystem.enableCull();}
        }
        if(cut>=0&&camera.above==0)vectors.paint(g,map,x,y,areas,layers[0]==null||camera.scale<.38,camera);
        g.flush();RenderSystem.clear(256,false);RenderSystem.enableDepthTest();RenderSystem.depthMask(true);
        var view=StudioBounds.View.of(camera,w,h);
        boolean solid=!compare;
        for(int i=2;i>=0;i--)if(layers[i]!=null&&(i==0||show[i]&&cut>=0))layers[i].draw(g,camera,x,y,w,h,cut,solid,view);
        if(!solid||cut<0||camera.above>0){RenderSystem.clear(256,false);return;}
        g.flush();RenderSystem.enableDepthTest();RenderSystem.depthMask(true);RenderSystem.disableCull();
        try{
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            var b=Tesselator.getInstance().getBuilder();
            b.begin(VertexFormat.Mode.QUADS,DefaultVertexFormat.POSITION_COLOR);
            var out=new FaceWriter(b,g.pose().last().pose(),camera,x+w*.5f,y+h*.5f,180.0/(2200+Math.hypot(camera.cx,camera.cy)));
            for(int i=2;i>=0;i--){var layer=layers[i];if(!show[i]||layer==null)continue;
                for(var s:layer.shapes)if(s.building&&!s.buried&&s.mesh!=null&&!s.mesh.roof.isEmpty()&&!hidden.contains(s.mesh)&&view.visible(s.bounds,s.floor,s.height)){
                    boolean full=s==layer.selected||i==0;
                    if(!full&&camera.terrain==null&&s.bounds.tiny(camera.scale,s.height*view.rise()))continue;
                    out.draw(s,s==layer.selected?0xFFCEFF53:s.color,cut,full);
                }
            }
            BufferUploader.drawWithShader(b.end());
        }finally{
            // The screen's map scissor is still active. Release depth for labels and widgets.
            RenderSystem.clear(256,false);RenderSystem.enableCull();
        }
    }
    void draw(GuiGraphics g,StudioCamera camera,int x,int y,int w,int h,int cut,boolean solid,StudioBounds.View view){
        g.flush();
        var pose=g.pose().last().pose();var buffer=Tesselator.getInstance().getBuilder();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.disableCull();
        buffer.begin(VertexFormat.Mode.QUADS,DefaultVertexFormat.POSITION_COLOR);
        var ground=new FaceWriter(buffer,pose,camera,x+w*.5f,y+h*.5f,0);
        for(var s:shapes)if(!areaHidden(s)&&s.mesh!=null&&s.buried==(cut<0)&&s.floor<=cut&&camera.includes(s.floor)&&(!s.building||s.buried)&&view.visible(s.bounds,camera.depth(s.floor),camera.depth(s.floor)+s.height))
            ground.draw(s,s==selected?0xFFCEFF53:s.color,cut,true);
        for(var s:shapes){
            if(areaHidden(s))continue;
            if(s.passage!=null){
                var pass=s.passage;
                if(cut<0&&pass.low()<=cut&&view.visible(s.bounds,camera.depth(pass.low()),camera.depth(pass.high()-pass.wall())+pass.wall()))for(var raw:pass.spans()){
                    var t=raw.visible(cut,camera.layer);if(t==null)continue;
                    int rgb=s==selected?0xFFCEFF53:s.color;
                    ground.corridor(t,pass,cut,rgb);
                    if(s.width*camera.scale<2||s==selected){
                        var a=camera.project(t.a(),camera.depth(t.start())+camera.relief(t.a()));
                        var b=camera.project(t.b(),camera.depth(t.end())+camera.relief(t.b()));
                        line(buffer,pose,a,b,x,w,y,h,rgb,.48);
                    }
                }
                continue;
            }
            if(!view.visible(s.bounds,camera.depth(s.floor),camera.depth(s.floor)+s.height))continue;
            if(solid&&s.building&&!s.buried&&s.mesh!=null&&!s.mesh.roof.isEmpty())continue;
            if((s.building&&!s.buried&&!buildings)||s.buried!=(cut<0)||s.floor>cut||!camera.includes(s.floor))continue;
            double top=StudioStyle.cap(s.floor,s.height,cut),anchor=base(s,camera);
            StudioCamera.XY prev=null;float prevZ=0;
            for(var p:s.points){
                double height=top+camera.shift(s.floor)+elevation(s,camera,p,anchor);
                var now=camera.project(p,height);float z=StudioDepthOrder.z(camera,p,height);
                if(prev!=null){
                    int color=s==selected?0xFFCEFF53:s.color;
                    double radius=s.width==0?.52:StudioStyle.halfStroke(s.width,camera.scale,camera.pitch,now.x()-prev.x(),now.y()-prev.y());
                    if(s.width>0)line(buffer,pose,prev,now,x,w,y,h,0xFF18252D,radius+.45,prevZ,z);
                    line(buffer,pose,prev,now,x,w,y,h,color,radius,prevZ,z);
                    if(s.source.type.name().equals("RAILWAY")&&radius>1.25)line(buffer,pose,prev,now,x,w,y,h,0xFF614E40,radius*.48);
                }
                if(s.building&&camera.pitch>.01&&top>s.floor)line(buffer,pose,now,camera.project(p,bottom(s,camera,p,anchor)),x,w,y,h,s==selected?0xFFCEFF53:s.color,.52);
                prev=now;prevZ=z;
            }
        }
        BufferUploader.drawWithShader(buffer.end());
        RenderSystem.enableCull();
    }
    static void regional(GuiGraphics g,StudioMap map,int x,int y){
        if(map.zoom()<12)return;
        g.flush();RenderSystem.disableCull();RenderSystem.setShader(GameRenderer::getPositionColorShader);
        var b=Tesselator.getInstance().getBuilder();var pose=g.pose().last().pose();
        b.begin(VertexFormat.Mode.QUADS,DefaultVertexFormat.POSITION_COLOR);
        double w=map.width*.5,h=map.height*.5;
        StudioRegion.visit(map,(kind,a,d,u,v)->line(b,pose,new StudioCamera.XY(a-w,d-h),new StudioCamera.XY(u-w,v-h),x,map.width,y,map.height,kind==0?0xFF64BBE0:0xFFDECE9C,kind==0?.85:.55));
        BufferUploader.drawWithShader(b.end());RenderSystem.enableCull();
    }
    private static void line(BufferBuilder b,Matrix4f m,StudioCamera.XY a,StudioCamera.XY c,int x,int w,int y,int h,int rgb,double radius){
        line(b,m,a,c,x,w,y,h,rgb,radius,0,0);
    }
    private static void line(BufferBuilder b,Matrix4f m,StudioCamera.XY a,StudioCamera.XY c,int x,int w,int y,int h,int rgb,double radius,float za,float zc){
        double u=a.x()+w*.5,v=a.y()+h*.5,r=c.x()+w*.5,t=c.y()+h*.5;
        if(Math.min(u,r)>w+radius||Math.max(u,r)<-radius||Math.min(v,t)>h+radius||Math.max(v,t)<-radius)return;
        double len=Math.hypot(r-u,t-v);if(len<.15)return;
        float dx=(float)((t-v)*radius/len),dy=(float)((u-r)*radius/len);
        float x1=(float)u+x,y1=(float)v+y,x2=(float)r+x,y2=(float)t+y;
        b.vertex(m,x1+dx,y1+dy,za).color(rgb).endVertex();b.vertex(m,x1-dx,y1-dy,za).color(rgb).endVertex();
        b.vertex(m,x2-dx,y2-dy,zc).color(rgb).endVertex();b.vertex(m,x2+dx,y2+dy,zc).color(rgb).endVertex();
    }
}
