package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.ui.film.replays.UIReplaysEditor;
import mchorse.bbs_mod.ui.film.utils.keyframes.UIFilmKeyframes;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.utils.Area;
import mchorse.bbs_mod.utils.colors.Colors;

/** Dedicated lanes above the current replay's keyframe editor, sharing its horizontal viewport. */
public final class KimodoTimelineHeader extends UIElement {
    public static final int HEIGHT = 46;
    private final UIReplaysEditor editor;
    private final UIFilmKeyframes keyframes;
    private final Replay replay;

    public KimodoTimelineHeader(UIReplaysEditor editor, UIFilmKeyframes keyframes) {
        this.editor = editor;
        this.keyframes = keyframes;
        this.replay = editor.getReplay();
        tooltip((mchorse.bbs_mod.l10n.keys.IKey) () -> tooltipText());
    }

    private String tooltipText() {
        var context=getContext();var graph=graphArea();
        if(context!=null && graph.isInside(context)) {
            var hit=KimodoTimelineOverlay.hit(replay,graph,keyframes.fromGraphX(context.mouseX)+keyframes.getClipOffset(),context.mouseY);
            if(hit!=null) {
                var strip=((KimodoReplayAccess)replay).kimodo$timeline().strips().get(hit.stripIndex());
                var progress=KimodoControls.nativeStripProgress(replay,strip.id());
                return "免烘焙预览："+(strip.previewEnabled()?"已开启":"已关闭")+"（点击眼睛切换）"
                    +(strip.motionJson().isBlank()?" · 尚无保存的动作":"")
                    +(progress==null?"":"\n"+KimodoGenerationProgress.label(progress))
                    +"\n"+strip.prompt()+"\nCtrl 点选 / 取消 · Shift 连选 · 拖动所选条带";
            }
        }
        return "Ctrl 点选 / 取消 · Shift 连选 · 点击空白清空选择 · 右键批量编辑";
    }

    private Area graphArea() {
        return new Area(keyframes.graphArea.x, area.y, keyframes.graphArea.w, area.h);
    }

    @Override public boolean isVisible() {
        return super.isVisible() && editor.getReplay() == replay && editor.keyframeEditor != null
            && editor.keyframeEditor.view == keyframes && keyframes.isVisible() && !keyframes.isEditing();
    }

    @Override protected boolean subMouseClicked(UIContext context) {
        return KimodoTimelineInteraction.mouseClicked(keyframes, replay, graphArea(), context);
    }

    @Override protected boolean subMouseReleased(UIContext context) {
        return KimodoTimelineInteraction.release(keyframes, context);
    }

    @Override public void removeFromParent() {
        KimodoTimelineInteraction.cancel(keyframes);
        super.removeFromParent();
    }

    @Override public void render(UIContext context) {
        KimodoTimelineInteraction.handleMouse(keyframes, context);
        context.batcher.box(area.x, area.y, area.ex(), area.ey(), 0xff20252e);
        Area graph = graphArea();
        String[] labels = {"native_lane_prompts", "native_lane_full_body", "native_lane_root"};
        int[] offsets = {4, 19, 33};
        for (int i = 0; i < labels.length; i++) {
            String label = KimodoText.text(labels[i]);
            if (graph.x - area.x > context.batcher.getFont().getWidth(label) + 8)
                context.batcher.text(label, area.x + 4, area.y + offsets[i], Colors.WHITE, true);
        }
        KimodoTimelineOverlay.render(replay, context, graph,
            value -> keyframes.toGraphX(value - keyframes.getClipOffset()));
        super.render(context);
    }
}
