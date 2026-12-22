package net.buildtheearth.terraplusplus.generator.osm;
public class UndergroundFlightCheck {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
        for(boolean up:new boolean[]{true,false}){
            var a=new UndergroundSteps(up?6:4,up?4:6).plan(80,80,25);
            var b=a.raised(5);
            check(b.floor(0)==a.first() && b.floor(25)==a.last());
            check(a.raised(7)==null);
            check(b.floor(12.5)>a.floor(12.5));
            for(int i=1;i<=25;i++){
                int step=(b.floor(i)-b.floor(i-1))*(up?1:-1);
                check(step>=0 && step<=1 && b.floor(i)>=a.floor(i));
            }
        }
        check(!UndergroundCrossing.separate(30,5,36,5));
        check(UndergroundCrossing.separate(30,5,37,5));
        System.out.println("58 flight assertions passed");
    }
}
