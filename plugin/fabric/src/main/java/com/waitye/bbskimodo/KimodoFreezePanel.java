package com.waitye.bbskimodo;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.function.Consumer;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.ui.framework.elements.UISection;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIToggle;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlayPanel;
import mchorse.bbs_mod.ui.utils.UI;

import com.waitye.bbskimodo.LimbFreeze.Group;

/** Edit an absolute timeline range. Untouched groups retain their original curve snapshots. */
final class KimodoFreezePanel extends UIOverlayPanel {
    private final Replay replay;
    private final KimodoTimelineModel.PromptStrip strip;
    private final String film;
    private final Consumer<LimbFreeze> save;
    private final Runnable generate;
    private final LimbFreeze original;
    private final EnumMap<Group,UIToggle> parts = new EnumMap<>(Group.class);
    private final EnumMap<Group,Boolean> edits = new EnumMap<>(Group.class);
    private final EnumSet<Group> partial = EnumSet.noneOf(Group.class);
    private final UITrackpad begin = new UITrackpad(value -> refresh());
    private final UITrackpad end = new UITrackpad(value -> refresh());
    private final UITrackpad seam = new UITrackpad().limit(0,40).increment(.1);
    private final UIToggle bbs;
    private String message = "";

    KimodoFreezePanel(Replay replay, KimodoTimelineModel.PromptStrip strip, String film,
                      Consumer<LimbFreeze> save, Runnable generate) {
        super(IKey.raw("肢体冻结"));
        this.replay = replay;
        this.strip = strip;
        this.film = film;
        this.save = save;
        this.generate = generate;
        original = strip.freeze()==null ? LimbFreeze.empty(length()) : strip.freeze();
        begin.limit(strip.startTick(),strip.endTick()).increment(.1);
        end.limit(strip.startTick(),strip.endTick()).increment(.1);
        begin.tooltip(IKey.raw("起点 · 时间轴 tick"));
        end.tooltip(IKey.raw("终点 · 时间轴 tick"));
        begin.setValue(strip.startTick()+original.editStart());
        end.setValue(strip.startTick()+original.editEnd());
        seam.setValue(original.seamTicks());

        var fields = UI.scrollView(5);
        fields.relative(content).xy(6,6).w(1F,-12).h(1F,-60);
        var full = new UIButton(IKey.raw("整条"), button -> {
            begin.setValue(strip.startTick());
            end.setValue(strip.endTick());
            refresh();
        });
        fields.add(UI.label(IKey.raw("时间轴范围（tick）")).h(14), UI.row(4,0,22,begin,end,full));

        var profile = replay.form.get() instanceof ModelForm form ? RigProfiles.configured(form) : null;
        for (Group group : Group.values()) {
            if (group==Group.ALL) continue;
            var part = new UIToggle((IKey)() -> group.label + (partial.contains(group) ? "*" : ""),
                toggle -> change(group,toggle.getValue()));
            boolean mapped = profile==null || !profile.groupBones(group.bones).isEmpty();
            part.setEnabled(mapped);
            part.tooltip((IKey)() -> mapped ? intervals(group) : "此肢体尚未映射");
            parts.put(group,part);
        }
        var all = new UIButton((IKey)() -> allChecked() ? "全不选" : "全选", button -> {
            boolean checked = !allChecked();
            for (var entry : parts.entrySet()) {
                var part = entry.getValue();
                if (part.isEnabled() && (part.getValue()!=checked || partial.contains(entry.getKey())))
                    change(entry.getKey(),checked);
            }
        });
        fields.add(UI.label(IKey.raw("勾选冻结，取消勾选解冻")).h(14),
            UI.row(4,0,22,parts.get(Group.ROOT),parts.get(Group.TORSO),parts.get(Group.HEAD),all),
            UI.row(4,0,22,parts.get(Group.LEFT_ARM),parts.get(Group.RIGHT_ARM),
                parts.get(Group.LEFT_LEG),parts.get(Group.RIGHT_LEG)));

        boolean fromTracks = strip.motionJson().isBlank();
        bbs = new UIToggle(IKey.raw("使用 BBS 轨道"),fromTracks,button -> {});
        bbs.setEnabled(!fromTracks);
        bbs.tooltip(IKey.raw("关闭时从条带已采用的动作捕获。已有冻结区间保留原来源。"));
        var advanced = new UISection(IKey.raw("来源与接缝"));
        advanced.fields.column(4).stretch().vertical().height(22);
        advanced.fields.add(bbs,UI.labelRow(IKey.raw("接缝 tick"),seam));
        advanced.setExpanded(false);
        fields.add(advanced);
        var status = UI.label((IKey)() -> message).tooltip((IKey)() -> message);
        status.relative(content).x(6).y(1F,-49).w(1F,-12).h(18);
        var clear = new UIButton(IKey.raw("清空全部"), button -> commit(null,false));
        clear.tooltip(IKey.raw("解除整条的冻结和选区保护，可撤销"));
        var regenerate = new UIButton(IKey.raw("重生成选区"), button -> apply(true));
        regenerate.tooltip(IKey.raw("保存勾选并生成选区内未冻结的部分，保留选区外动作"));
        var actions = UI.row(clear,regenerate,new UIButton(IKey.raw("保存"),button -> apply(false)));
        actions.relative(content).x(6).y(1F,-28).w(1F,-12).h(22);
        content.add(fields,status,actions);
        refresh();
    }

    private double length() { return strip.endTick()-strip.startTick(); }

    private boolean allChecked() {
        return partial.isEmpty() && parts.values().stream().filter(UIToggle::isEnabled).allMatch(UIToggle::getValue);
    }

    private String intervals(Group group) {
        var labels = new java.util.ArrayList<String>();
        for (var lock : original.locks()) {
            if (lock.group()!=group) continue;
            labels.add(String.format(Locale.ROOT,"%.2f–%.2f · %s",strip.startTick()+lock.start(),
                strip.startTick()+lock.end(),lock.source().equals("bbs-tracks") ? "BBS 轨道" : "已采用动作"));
        }
        return labels.isEmpty() ? "尚未冻结" : String.join("\n",labels);
    }

    private void change(Group group, boolean checked) {
        edits.put(group,checked);
        parts.get(group).setValue(checked);
        partial.remove(group);
        message = "保存后生效 · 仅修改选定范围";
    }

    private void refresh() {
        if (parts.isEmpty()) return;
        double start = begin.getValue()-strip.startTick();
        double stop = end.getValue()-strip.startTick();
        partial.clear();
        for (var entry : parts.entrySet()) {
            Group group = entry.getKey();
            if (edits.containsKey(group)) continue;
            double covered = 0;
            for (var lock : original.locks()) {
                if (lock.group()==group)
                    covered += Math.max(0,Math.min(stop,lock.end())-Math.max(start,lock.start()));
            }
            boolean full = covered>0 && covered>=stop-start-1e-7;
            entry.getValue().setValue(covered>0);
            if (!full && covered>0) partial.add(group);
        }
        message = start>=stop ? "终点须晚于起点" : !edits.isEmpty() ? "勾选将应用于当前范围"
            : partial.isEmpty() ? "悬停肢体查看已保存的区间" : "* 部分冻结，取消勾选可解冻";
    }

    LimbFreeze selection(boolean regenerate) {
        if (!regenerate && edits.isEmpty() && seam.getValue()==original.seamTicks()) return strip.freeze();
        var value = original.selection(begin.getValue()-strip.startTick(),end.getValue()-strip.startTick(),
            seam.getValue(),length());
        var remove = EnumSet.noneOf(Group.class);
        var capture = EnumSet.noneOf(Group.class);
        edits.forEach((group,checked) -> (checked ? capture : remove).add(group));
        if (!remove.isEmpty()) value = value.unlock(remove);
        if (!capture.isEmpty()) value = value.capture(replay,strip,film,capture,bbs.getValue());
        if (!regenerate) value = value.wholeStrip(length());
        if (value.locks().isEmpty() && value.editStart()==0 && value.editEnd()==length()) return null;
        if (regenerate || value.reference()==null)
            value = value.captureReference(replay,strip,film,bbs.getValue());
        value.verify(replay,strip,film);
        return value;
    }

    private void apply(boolean regenerate) {
        if (begin.getValue()>=end.getValue()) { message="终点须晚于起点"; return; }
        LimbFreeze value;
        try { value = selection(regenerate); }
        catch (RuntimeException error) { message=KimodoText.error(error.getMessage()); return; }
        commit(value,regenerate);
    }

    private void commit(LimbFreeze value, boolean regenerate) {
        try { save.accept(value); }
        catch (RuntimeException error) { message=KimodoText.error(error.getMessage()); return; }
        close();
        if (regenerate) generate.run();
    }
}
