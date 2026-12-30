package net.buildtheearth.terraplusplus.client;
public class StudioStyleCheck {
    static int n;
    static void test(boolean b){if(!b)throw new AssertionError(n);n++;}
    public static void main(String[] args){
        test(StudioStyle.width("ROAD","service",0)==4);
        test(StudioStyle.width("ROAD","motorway",0)==14);
        test(StudioStyle.width("ROAD",null,8)==8);
        test(StudioStyle.width("FOOTWAY",null,Double.NaN)==2);
        test(StudioStyle.width("BUILDING",null,10)==0);
        test(StudioStyle.width("RAILWAY",null,999)==45);
        test(StudioStyle.cap(-20,5,-17)==-17);
        test(StudioStyle.cap(-20,5,-1)==-15);
        test(Math.abs(StudioStyle.buildingHeight("12.5 m",4,10,3,0,null,null,true)-12.5)<1e-9);
        test(Math.abs(StudioStyle.buildingHeight("40 ft",4,10,3,0,null,null,true)-12.192)<1e-9);
        test(StudioStyle.buildingHeight(null,4,10,3,0,null,null,true)==12);
        test(StudioStyle.buildingHeight(null,4,10,3,0,null,null,false)==10);
        for(int i=0;i<90;i++){
            double a=Math.toRadians(i),u=StudioStyle.halfStroke(10,1,a,100,0),v=StudioStyle.halfStroke(10,1,a,0,100);
            test(u>=.4&&u<=v+1e-6);test(Math.abs(v-5)<1e-6);
        }
        System.out.println(n+" style checks passed");
    }
}
