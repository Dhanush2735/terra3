package net.buildtheearth.terraplusplus.client;

import java.io.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.awt.*;
import java.util.List;

/** Bounded subset of Mapbox Vector Tile, for OpenMapTiles preview layers only. */
final class StudioVector {
    record Label(double u,double v,String text,int rank){}
    record Image(int[] pixels,List<Label> names){}
    static final int SIZE=256;
    private record Shape(Path2D path,int color,float stroke){}
    private final List<Shape> shapes=new ArrayList<>();
    private final List<Label> labels=new ArrayList<>();
    private int budget=160000;
    private static final class Reader {
        final byte[] data;int pos;final int end;
        Reader(byte[] d,int p,int e){data=d;pos=p;end=e;}
        boolean more(){return pos<end;}
        int num()throws IOException{
            int n=0;
            for(int i=0;i<10&&more();i++){
                int b=data[pos++]&255;if(i<5)n|=(b&127)<<(7*i);if(b<128)return n;
            }
            throw new IOException("Invalid varint");
        }
        int delta()throws IOException{int n=num();return (n>>>1)^-(n&1);}
        Reader sub()throws IOException{
            int len=num();if(len<0||len>end-pos)throw new IOException("Invalid length");
            int start=pos;pos+=len;return new Reader(data,start,pos);
        }
        String text()throws IOException{Reader r=sub();return new String(data,r.pos,Math.min(256,r.end-r.pos),StandardCharsets.UTF_8);}
        void skip(int tag)throws IOException{
            switch(tag&7){case 0->num();case 1->pos+=8;case 2->sub();case 5->pos+=4;default->throw new IOException("Invalid wire type");}
            if(pos>end)throw new IOException("Truncated field");
        }
    }
    private static int color(String type,String kind){
        if(type.equals("water"))return 0xff246a91;
        if(type.equals("park"))return 0xff357754;
        return switch(kind){
            case "grass","park","pitch","playground","stadium" -> 0xff387658;
            case "wood","forest","nature_reserve" -> 0xff245643;
            case "farmland","wetland" -> 0xff486652;
            case "commercial","retail" -> 0xff624d64;
            case "industrial","railway" -> 0xff574d47;
            case "hospital" -> 0xff784956;
            case "school","university","college" -> 0xff665e4e;
            case "residential","quarter","suburb","neighbourhood" -> 0xff3c505a;
            default -> 0;
        };
    }
    static StudioVector decode(byte[] bytes)throws IOException{
        if(bytes.length>4000000)throw new IOException("Oversized vector tile");
        var result=new StudioVector();var r=new Reader(bytes,0,bytes.length);
        while(r.more()){int tag=r.num();if(tag==26)result.layer(r.sub());else r.skip(tag);}
        return result;
    }
    private void layer(Reader r)throws IOException{
        var keys=new ArrayList<String>();var values=new ArrayList<String>();var rows=new ArrayList<Reader>();
        String type="";int extent=4096;
        while(r.more()){
            int tag=r.num();switch(tag){
                case 10->type=r.text();case 18->rows.add(r.sub());case 26->keys.add(r.text());case 40->extent=r.num();
                case 34->{var v=r.sub();values.add(v.more()&&v.num()==10?v.text():"");}
                default->r.skip(tag);
            }
            if(rows.size()+keys.size()+values.size()>50000)throw new IOException("Layer limit");
        }
        if(extent<1||extent>65536||!Set.of("place","poi","transportation_name","water","landcover","landuse","park","transportation").contains(type))return;
        boolean names=type.equals("place")||type.equals("poi")||type.endsWith("_name");
        for(var row:rows){
            Reader tags=null,geom=null;int shape=0;
            while(row.more()){
                int tag=row.num();switch(tag){case 18->tags=row.sub();case 24->shape=row.num();case 34->geom=row.sub();default->row.skip(tag);}
            }
            if(geom==null||tags==null)continue;
            String name="",english="",kind="";
            while(tags.more()){
                int k=tags.num(),v=tags.num();if(k<0||v<0||k>=keys.size()||v>=values.size())throw new IOException("Bad tag");
                switch(keys.get(k)){case "name"->name=values.get(v);case "name:en"->english=values.get(v);case "class"->kind=values.get(v);}
            }
            if(!english.isBlank())name=english;
            if(names&&(name.isBlank()||name.length()>44||labels.size()>=4000))continue;
            boolean road=type.equals("transportation")&&shape==2;
            float width=switch(kind){case "primary","trunk","motorway"->2;case "secondary","tertiary"->1.35f;case "minor","service","residential"->.75f;default->0;};
            int rgb=road?(width>1.5?0xffe1c695:width>1?0xff9baeb6:0xff627b88):color(type,kind);
            if(!names&&(road?width==0:shape!=3||rgb==0))continue;
            Path2D path=new Path2D.Float(Path2D.WIND_EVEN_ODD);int x=0,y=0;
            while(geom.more()){
                int cmd=geom.num(),op=cmd&7,count=cmd>>>3;
                if(count<1||count>budget)throw new IOException("Geometry limit");budget-=count;
                if(op==7){if(path.getCurrentPoint()!=null)path.closePath();continue;}
                if(op!=1&&op!=2)throw new IOException("Unknown geometry");
                for(int j=0;j<count;j++){
                    x+=geom.delta();y+=geom.delta();if(Math.abs((long)x)>extent*8L||Math.abs((long)y)>extent*8L)throw new IOException("Invalid point");
                    double u=x*(double)SIZE/extent,v=y*(double)SIZE/extent;
                    if(op==1)path.moveTo(u,v);else if(path.getCurrentPoint()!=null)path.lineTo(u,v);
                }
            }
            if(names){var b=path.getBounds2D();double u=b.getCenterX()/SIZE,v=b.getCenterY()/SIZE;
                if(u>=0&&u<1&&v>=0&&v<1)labels.add(new Label(u,v,name.replace('§',' ').strip(),type.equals("place")?0:kind.equals("railway")||kind.equals("park")?1:type.equals("transportation_name")?2:3));
            }else shapes.add(new Shape(path,rgb,road?width:0));
        }
    }
    Image render(boolean areas,boolean roads){
        var img=new BufferedImage(SIZE,SIZE,BufferedImage.TYPE_INT_ARGB);var g=img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
        shapes.sort(Comparator.comparingDouble(Shape::stroke));
        for(var s:shapes){g.setColor(new Color(s.color));
            if(s.stroke==0){if(areas)g.fill(s.path);}
            else if(roads){g.setStroke(new BasicStroke(s.stroke,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));g.draw(s.path);}
        }
        g.dispose();labels.sort(Comparator.comparingInt(Label::rank));
        return new Image(img.getRGB(0,0,SIZE,SIZE,null,0,SIZE),List.copyOf(labels));
    }
}
