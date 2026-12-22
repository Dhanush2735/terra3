package net.buildtheearth.terraplusplus.client;

/** Styles only, not world-generation widths or depths. */
final class StudioStyle {
    static int elevated(String type,java.util.Map<String,String> tags,int parsed){
        boolean structure=switch(type){case "BUILDING","BUILDING_PART"->true;default->false;};
        boolean transport=switch(type){case "ROAD","BRIDGE","RAILWAY","FOOTWAY","CYCLEWAY","PLATFORM"->true;default->false;};
        if(!structure&&!transport)return 0;
        int layer=parsed;
        try{if(tags.containsKey("layer"))layer=Integer.parseInt(tags.get("layer").trim());}catch(NumberFormatException ignored){}
        if(layer<0)return 0;
        if(structure)return Math.min(60,layer)*8;
        String bridge=tags.getOrDefault("bridge","no");
        if(layer==0&&("BRIDGE".equals(type)||!java.util.Set.of("no","false","0","").contains(bridge)))layer=1;
        return Math.min(60,layer)*8;
    }
    static double width(String type,String subtype,double explicit){
        double fallback=switch(type){
            case "ROAD","BRIDGE" -> switch(subtype==null?"":subtype){
                case "motorway","trunk" -> 14;
                case "primary","secondary" -> 10;
                case "service","living_street" -> 4;
                default -> 6;
            };
            case "RAILWAY","PLATFORM" -> 4;
            case "FOOTWAY","CYCLEWAY" -> 2;
            case "BURIED_WATERWAY" -> 5;
            default -> 0;
        };
        if(fallback==0)return 0;
        return Double.isFinite(explicit)&&explicit>0?Math.max(.5,Math.min(45,explicit)):fallback;
    }
    static double halfStroke(double metres,double scale,double pitch,double dx,double dy){
        double len=Math.hypot(dx,dy);
        if(len<1e-8)return .4;
        double factor=Math.cos(pitch);
        return Math.max(.4,Math.min(60,metres*scale*.5*Math.hypot(dx*factor,dy)/len));
    }
    static double cap(double floor,double height,int cut){return Math.min(cut,floor+height);}
    static double buildingHeight(String rawHeight,double levels,double sourceHeight,int sourceLevels,
            double roofHeight,String subType,String roofShape,boolean changed){
        double height=parseHeightMeters(rawHeight);
        if(height>0)return Math.min(400,height);
        if(changed)return Math.min(400,Math.max(3,levels*3));
        return sourceHeight>0?Math.min(400,sourceHeight):Math.max(3,sourceLevels*3.0);
    }
    static double parseHeightMeters(String raw){
        if(raw==null)return 0;
        String s=raw.trim().toLowerCase(java.util.Locale.ROOT).replace(',','.');
        if(s.isEmpty())return 0;
        int apostrophe=s.indexOf('\'');
        if(apostrophe>0){
            double feet=firstNumber(s.substring(0,apostrophe));
            double inches=firstNumber(s.substring(apostrophe+1));
            return feet*.3048+inches*.0254;
        }
        double scale=1;
        if(s.contains("ft")||s.contains("feet")||s.contains("foot"))scale=.3048;
        else if(s.contains("cm"))scale=.01;
        else if(s.contains("mm"))scale=.001;
        else if(s.contains("inch")||s.endsWith("in")||s.contains("\""))scale=.0254;
        return firstNumber(s)*scale;
    }
    private static double firstNumber(String text){
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i);
            if((c>='0'&&c<='9')||c=='.'||c=='-'){
                int end=i+1;
                while(end<text.length()){
                    char next=text.charAt(end);
                    if((next>='0'&&next<='9')||next=='.')end++;else break;
                }
                try{return Double.parseDouble(text.substring(i,end));}catch(NumberFormatException ignored){return 0;}
            }
        }
        return 0;
    }
}
