package com.waitye.bbskimodo;

import java.util.*;
import java.util.function.*;
import mchorse.bbs_mod.forms.FormUtils;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlayPanel;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.forms.editors.utils.UIFormRenderer;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.l10n.keys.IKey;

/** Four synchronized detached characters per page; playback never seeks or edits the film. */
final class KimodoCandidatePanel extends UIOverlayPanel {
    private record View(int index,ModelForm form,MotionPreview motion,UIFormRenderer renderer) {}
    private final List<View> views=new ArrayList<>();
    private final List<UIElement> tiles=new ArrayList<>();
    private List<View> visibleViews=List.of();
    private final CandidateBatch batch;
    private final KimodoTimelineModel.PromptStrip strip;
    private final UITrackpad time;
    private final IntConsumer select;
    private final BooleanSupplier adopt;
    private final Supplier<String> ownerCheck;
    private int chosen,page;
    private float tick,length;
    private boolean playing,grid=true;
    private long last=System.nanoTime();
    private String message="同步播放四个候选；点击“选中”后采用。窗口关闭不修改影片。";
    KimodoCandidatePanel(Replay replay,KimodoTimelineModel.PromptStrip strip,IntConsumer select,BooleanSupplier adopt,Supplier<String> ownerCheck) {
        super(IKey.raw("Kimodo 候选对比预览"));this.strip=strip;this.batch=strip.pending();this.select=select;this.adopt=adopt;this.ownerCheck=ownerCheck;
        chosen=batch.selected();length=(float)(strip.endTick()-strip.startTick());
        if(!(replay.form.get() instanceof ModelForm source))throw new IllegalArgumentException("Root ModelForm required");
        for(int i=0;i<batch.candidates().size();i++) {
            var candidate=batch.candidates().get(i);if(!candidate.usable())continue;
            var clip=MotionClip.parse(candidate.motion());RigProfiles.validateClip(source,clip);
            var form=(ModelForm)FormUtils.copy(source);if(form==null)throw new IllegalArgumentException("无法复制预览模型");
            NewIKCompat.runtime().verifyCopy(source,form);
            var motion=new MotionPreview(replay.properties,clip,(int)strip.startTick(),BakeSettings.ORIGINAL,form);motion.direct(true);
            var renderer=new UIFormRenderer(){@Override public void render(UIContext c){NewIKCompat.runtime().renderDetached(()->super.render(c));}};
            renderer.form=form;views.add(new View(i,form,motion,renderer));
        }
        if(views.isEmpty())throw new IllegalArgumentException("没有可预览的成功候选");
        if(views.stream().noneMatch(v->v.index==chosen))chosen=views.get(0).index;
        for(int i=0;i<views.size();i++)if(views.get(i).index==chosen)page=i/4;
        time=new UITrackpad(v->{tick=v.floatValue();playing=false;}).limit(0,length).increment(.1);
        var playback=UI.row(new UIButton((IKey)()->playing?"暂停":"同步播放",b->{if(tick>=length)tick=0;playing=!playing;last=System.nanoTime();}),
            new UIButton(IKey.raw("回到开头"),b->{tick=0;playing=false;}),new UIButton((IKey)()->grid?"切换单个大图":"切换四格对比",b->{grid=!grid;layoutViews();}),
            new UIButton(IKey.raw("上一页"),b->{page=Math.floorMod(page-1,Math.max(1,(views.size()+3)/4));layoutViews();}),
            new UIButton(IKey.raw("下一页"),b->{page=(page+1)%Math.max(1,(views.size()+3)/4);layoutViews();}));
        playback.relative(content).xy(6,6).w(1F,-12).h(22);
        var scrub=UI.labelRow(IKey.raw("相对 tick · 所有候选同步"),time);scrub.relative(content).x(6).y(1F,-76).w(1F,-12).h(22);
        var actions=UI.row(new UIButton(IKey.raw("采用选中候选"),b->run(()->{select.accept(chosen);if(adopt.getAsBoolean())close();})),
            new UIButton(IKey.raw("关闭窗口"),b->close()));actions.relative(content).x(6).y(1F,-48).w(1F,-12).h(22);
        var status=UI.label(()->message).tooltip((IKey)()->message);status.relative(content).x(6).y(1F,-22).w(1F,-12).h(18);
        content.add(playback,scrub,actions,status);layoutViews();
    }
    private void run(Runnable action){try{String error=ownerCheck.get();if(error!=null)throw new IllegalArgumentException(error);action.run();}catch(RuntimeException e){playing=false;message=e.getMessage();}}
    private void layoutViews(){
        for(var tile:tiles)content.remove(tile);tiles.clear();
        var visible=grid?views.subList(Math.min(page*4,views.size()),Math.min(page*4+4,views.size())):views.stream().filter(v->v.index==chosen).toList();
        visibleViews=List.copyOf(visible);
        for(int n=0;n<visible.size();n++){
            var view=visible.get(n);var tile=new UIElement();int column=grid?n%2:0,row=grid?n/2:0;
            float width=grid?.5F:1F,height=grid?.5F:1F;
            tile.relative(content).x(column*width,6).y(row*height,34-row*56).w(width,-12).h(height,grid?-62:-118);
            var title=UI.label(()->(view.index==chosen?"✓ ":"")+"候选 "+(view.index+1)+" · seed "+batch.candidates().get(view.index).seed());title.relative(tile).xy(4,0).w(1F,-8).h(18);
            view.renderer.relative(tile).xy(0,20).w(1F).h(1F,-48);
            var choose=new UIButton(IKey.raw("选中此候选"),b->run(()->{select.accept(view.index);chosen=view.index;if(!grid)layoutViews();message="已选中候选 "+(chosen+1)+"；可继续比较或采用。";}));choose.relative(tile).x(4).y(1F,-24).w(1F,-8).h(22);
            tile.add(title,view.renderer,choose);content.add(tile);tiles.add(tile);
        }content.resize();
    }
    @Override public void render(UIContext context){
        long now=System.nanoTime();if(playing){tick=Math.min(length,tick+(float)Math.min(.25,(now-last)/1e9)*20);if(tick>=length)playing=false;}last=now;
        if(!time.textbox.isFocused()&&!time.isDraggingTime())time.setValue(tick);
        sampleAt(tick);super.render(context);
    }
    void sampleAt(float value){
        tick=Math.max(0,Math.min(length,value));
        for(var view:visibleViews){view.motion.seek(tick);view.motion.sample(view.form,false);
            if(strip.freeze()!=null){var pose=new mchorse.bbs_mod.utils.pose.Pose();for(String bone:RigProfiles.channels(view.form)){
                var frozen=strip.freeze().frozen(bone,tick);var current=frozen==null?view.form.pose.get().transforms.get(bone):frozen;
                if(current!=null){var transform=(mchorse.bbs_mod.utils.pose.PoseTransform)current.copy();transform.fix=1;pose.transforms.put(bone,transform);}
            }DetachedPose.set(view.form,pose);}
        }
    }
    @Override public void onClose(){for(var view:views){DetachedPose.clear(view.form);view.form.pose.setRuntimeValue(null);view.renderer.form=null;}super.onClose();}
}
