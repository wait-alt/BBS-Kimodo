package com.waitye.bbskimodo;

import java.util.*;
import java.util.function.Consumer;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlayPanel;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.framework.elements.input.list.UIStringList;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIToggle;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.l10n.keys.IKey;

/** Detached edits; capture is explicit, and one save is one native undo. */
final class KimodoFreezePanel extends UIOverlayPanel {
    private LimbFreeze draft;
    private final UITrackpad begin=new UITrackpad(),end=new UITrackpad(),seam=new UITrackpad();
    private final EnumSet<LimbFreeze.Group> groups=EnumSet.noneOf(LimbFreeze.Group.class);
    private String message="上方区间用于冻结/解冻；普通生成覆盖整条未冻结部分。仅重生成选区才保护区间外动作。";
    KimodoFreezePanel(Replay replay,KimodoTimelineModel.PromptStrip strip,String film,Consumer<LimbFreeze> save,Runnable generate) {
        super(IKey.raw("选区与肢体冻结"));
        double length=strip.endTick()-strip.startTick();draft=strip.freeze()==null?LimbFreeze.empty(length):strip.freeze();
        begin.limit(0,length).increment(.01);end.limit(0,length).increment(.01);seam.limit(0,40).increment(.1);
        begin.setValue(draft.editStart());end.setValue(draft.editEnd());seam.setValue(draft.seamTicks());
        var range=UI.row(UI.labelRow(IKey.raw("选区起点"),begin),UI.labelRow(IKey.raw("终点"),end),UI.labelRow(IKey.raw("接缝 tick"),seam));
        range.relative(content).xy(6,6).w(1F,-12).h(24);
        var toggles=UI.row();
        for(var group:LimbFreeze.Group.values())if(group!=LimbFreeze.Group.ALL)toggles.add(new UIToggle(IKey.raw(group.label),b -> {if(b.getValue())groups.add(group);else groups.remove(group);}));
        toggles.relative(content).xy(6,38).w(1F,-12).h(22);
        var list=new UIStringList(values -> {});list.relative(content).xy(6,96).w(1F,-12).h(1F,-202);
        Runnable refresh=() -> list.setList(draft.locks().stream().map(l -> String.format(Locale.ROOT,"%s  %.3f–%.3f  %s",l.group().label,l.start(),l.end(),l.source().equals("bbs-tracks")?"BBS 轨道":"已采用动作")).toList());
        var bbs=new UIToggle(IKey.raw("来源：明确捕获 BBS 轨道（关闭则取已采用动作）"),b -> {});
        bbs.relative(content).xy(6,68).w(1F,-12).h(20);
        Consumer<Runnable> run=action -> {try{draft=draft.selection(begin.getValue(),end.getValue(),seam.getValue(),length);action.run();refresh.run();message=draft.summary();}catch(RuntimeException e){message=e.getMessage();}};
        var actions=UI.row(new UIButton(IKey.raw("冻结全身"),b -> run.accept(() -> {
            if(draft.reference()==null)draft=draft.captureReference(replay,strip,film,bbs.getValue());
            draft=draft.capture(replay,strip,film,EnumSet.complementOf(EnumSet.of(LimbFreeze.Group.ALL)),bbs.getValue());
        })),new UIButton(IKey.raw("冻结勾选肢体"),b -> run.accept(() -> {
            if(groups.isEmpty())throw new IllegalArgumentException("请勾选肢体");
            if(draft.reference()==null)draft=draft.captureReference(replay,strip,film,bbs.getValue());
            draft=draft.capture(replay,strip,film,groups,bbs.getValue());
        })),new UIButton(IKey.raw("解冻选区"),b -> run.accept(() -> draft=draft.unlock(false))),
            new UIButton(IKey.raw("解冻全部"),b -> run.accept(() -> draft=draft.unlock(true))));
        actions.relative(content).x(6).y(1F,-98).w(1F,-12).h(22);
        var status=UI.label(() -> message).tooltip((IKey)() -> message);status.relative(content).x(6).y(1F,-70).w(1F,-12).h(32);
        var bottom=UI.row(new UIButton(IKey.raw("保存冻结（其余区域可生成）"),b -> run.accept(() -> {
            if(draft.reference()==null)draft=draft.captureReference(replay,strip,film,bbs.getValue());
            draft=draft.wholeStrip(length);
            draft.verify(replay,strip,film);save.accept(draft);close();
        })),new UIButton(IKey.raw("仅重生成上方选区"),b -> run.accept(() -> {
            if(draft.reference()==null)draft=draft.captureReference(replay,strip,film,bbs.getValue());
            draft.verify(replay,strip,film);
            save.accept(draft);close();generate.run();
        })),new UIButton(IKey.raw("清除选区和冻结"),b -> {try{save.accept(null);close();}catch(RuntimeException e){message=e.getMessage();}}));
        bottom.relative(content).x(6).y(1F,-28).w(1F,-12).h(22);
        content.add(range,toggles,bbs,list,actions,status,bottom);refresh.run();
    }
}
