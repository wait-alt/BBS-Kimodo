package com.waitye.bbskimodo;

import java.util.function.Supplier;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.utils.colors.Colors;

/** Panel and strip share a snapshot and renderer. Percentages apply to sampling steps only. */
public final class KimodoGenerationProgress extends UIElement {
    private final Supplier<GenerationTask.Snapshot> snapshot;
    public KimodoGenerationProgress(Supplier<GenerationTask.Snapshot> snapshot) {
        this.snapshot=snapshot;h(24);
        tooltip((mchorse.bbs_mod.l10n.keys.IKey) () -> label(snapshot.get()));
    }
    static String label(GenerationTask.Snapshot value) {
        if(value==null || value.state().equals("idle"))return KimodoText.text("generation_progress_idle");
        String phase=KimodoText.state(value.phase().isBlank()?value.state():value.phase());
        var d=value.detail();
        if(d==null || !value.active())return phase;
        String text=phase+" / "+KimodoText.text("progress_candidate",d.candidate(),d.candidates());
        if(value.phase().equals("sampling")) {
            if(d.segments()>1)text+=" / "+KimodoText.text("progress_segment",d.segment(),d.segments());
            text+=" / "+(d.total()>0?KimodoText.text("progress_steps",d.completed(),d.total()):Integer.toString(d.completed()));
            if(value.progress()>=0)text+=" ("+(int)Math.floor(value.progress()*100)+"%)";
        }
        return text;
    }
    static void bar(UIContext context,GenerationTask.Snapshot value,int left,int top,int right,int bottom) {
        if(right<=left || bottom<=top)return;
        int color=value.state().equals("failed")?Colors.RED:value.state().equals("cancelled")?Colors.ORANGE:
            value.state().equals("complete")?Colors.GREEN:Colors.CYAN;
        context.batcher.box(left,top,right,bottom,0xff252a33);
        int width=right-left;
        if(value.progress()>=0 && Double.isFinite(value.progress())) {
            int fill=(int)Math.round(width*Math.min(1,value.progress()));
            if(fill>0)context.batcher.box(left,top,left+fill,bottom,Colors.setA(color,.9F));
        } else if(value.active()) {
            // Activity indicator, not elapsed-time-based progress.
            int size=Math.max(1,width/5),travel=width-size;
            double wave=(Math.sin(System.nanoTime()/300_000_000D)+1)/2;
            int start=left+(int)(travel*wave);
            context.batcher.box(start,top,start+size,bottom,Colors.setA(color,.8F));
        } else context.batcher.outline(left,top,right,bottom,Colors.setA(color,.9F));
    }
    @Override public void render(UIContext context) {
        var value=snapshot.get();
        if(value!=null && !value.state().equals("idle")) {
            int top=area.y+3,bottom=Math.max(top+14,area.ey()-3);
            bar(context,value,area.x,top,area.ex(),bottom);
            context.batcher.outline(area.x,top,area.ex(),bottom,Colors.setA(Colors.WHITE,.55F));
            String text=label(value);int available=area.w-8;
            while(text.length()>1 && context.batcher.getFont().getWidth(text)>available)text=text.substring(0,text.length()-2)+"…";
            if(available>8)context.batcher.text(text,area.x+4,top+3,Colors.WHITE,true);
        }
        super.render(context);
    }
}
