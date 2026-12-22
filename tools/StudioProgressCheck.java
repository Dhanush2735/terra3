package net.buildtheearth.terraplusplus.client;
public class StudioProgressCheck {
    static void check(boolean value){if(!value)throw new AssertionError();}
    public static void main(String[] args){
        var ms=new StudioProgress();var vida=new StudioProgress();
        check(ms.update(1,9).equals("1/9"));check(vida.update(0,9).equals("0/9"));
        for(int i=1;i<20;i++)check(!ms.tick());check(ms.tick());check(!vida.tick());
        for(int i=0;i<48;i++)ms.update(1,9);
        check(ms.wait==0);check(ms.update(3,9).equals("2/9")&&ms.wait==20);
        check(ms.update(511,9).equals("9/9")&&ms.wait==0);ms.reset();check(ms.seen==0);
        var box=new StudioBounds(0,0,3,4);
        check(box.tiny(.04,0));check(!box.tiny(.04,20));check(!box.tiny(1,0));
        check(!StudioBounds.drawWalls(.04,Math.PI/2,3));check(StudioBounds.drawWalls(.04,Math.PI/2,20));
        System.out.println("Provider timers, progress, reset, projected size and wall thresholds passed");
    }
}
