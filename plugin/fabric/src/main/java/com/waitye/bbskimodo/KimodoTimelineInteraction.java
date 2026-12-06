package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.Film;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.ui.film.utils.keyframes.UIFilmKeyframes;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.utils.Area;
import mchorse.bbs_mod.ui.framework.elements.overlay.UITextareaOverlayPanel;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay;
import mchorse.bbs_mod.ui.utils.context.ContextMenuManager;
import mchorse.bbs_mod.ui.utils.icons.Icons;
import mchorse.bbs_mod.graphics.window.Window;
import mchorse.bbs_mod.l10n.keys.IKey;

/** Mouse interaction for prompt strips painted by {@link KimodoTimelineOverlay}. */
public final class KimodoTimelineInteraction {
    private KimodoTimelineInteraction() {}
    private static Replay draggingReplay;
    private static UIFilmKeyframes draggingCanvas;
    private static int draggingIndex;
    /** 0 = move, -1 = left edge, +1 = right edge. */
    private static int draggingMode;
    private static double draggingTick;
    private static int draggingMouseX;
    private static boolean dragStarted;
    private static Float fullBodyFrom;
    private static mchorse.bbs_mod.data.types.BaseType dragSnapshot;

    public static boolean mouseClicked(UIFilmKeyframes keyframes, Replay replay, Area area, UIContext context) {
        if (keyframes == null || replay == null || context == null || !area.isInside(context)) return false;
        if(!KimodoControls.canEdit(replay)) return false;
        Film film = keyframes.editor == null ? null : keyframes.editor.getFilm();
        if(context.mouseButton==0 && context.mouseY>=area.y+18 && context.mouseY<=area.y+27) {
            KimodoRootGizmoTool.clear(KimodoControls.controller(replay));
            Double nearest=null; int distance=6;
            for(double t:KimodoTimelineOverlay.mappedKeyTimes(replay)) {
                int d=Math.abs(context.mouseX-keyframes.toGraphX(t-keyframes.getClipOffset()));
                if(d<distance) {nearest=t;distance=d;}
            }
            if(nearest!=null) {
                clearDrag(); fullBodyFrom=nearest.floatValue(); draggingReplay=replay; draggingCanvas=keyframes;
                draggingTick=nearest; dragSnapshot=replay.properties.toData().copy();
                KimodoControls.seek(replay,(int)Math.round(nearest)); return true;
            }
        }
        var rootHit=KimodoTimelineOverlay.hitRoot(replay,area,context.mouseX,context.mouseY,
            value -> keyframes.toGraphX(value-keyframes.getClipOffset()));
        if(context.mouseButton==0 && rootHit!=null) {
            KimodoControls.seek(replay,rootHit.tick());
            KimodoRootGizmoTool.select(KimodoControls.controller(replay),replay); return true;
        }
        if(context.mouseButton==1 && context.mouseY>=area.y+32 && context.mouseY<=area.y+42 && rootHit==null) {
            float rootTick=(float)Math.max(0,Math.rint(keyframes.fromGraphX(context.mouseX)+keyframes.getClipOffset()));
            ContextMenuManager menu=new ContextMenuManager();
            menu.action(Icons.ADD,KimodoText.key("root_add"),() -> {
                KimodoRootNodes.insert(replay,rootTick); KimodoControls.seek(replay,(int)rootTick);
                KimodoRootGizmoTool.select(KimodoControls.controller(replay),replay);
                UIOverlay.addOverlay(context,new KimodoRootNodePanel(film,replay,rootTick,KimodoControls.controller(replay)),.55F,.55F);
            }); context.setContextMenu(menu.create()); return true;
        }
        if (context.mouseButton == 1) {
            var root = KimodoTimelineOverlay.hitRoot(replay, area, context.mouseX, context.mouseY,
                value -> keyframes.toGraphX(value - keyframes.getClipOffset()));
            if (root != null) {
                clearDrag();
                KimodoControls.seek(replay,root.tick());
                KimodoRootGizmoTool.select(KimodoControls.controller(replay),replay);
                UIOverlay.addOverlay(context, new KimodoRootNodePanel(film, root.replay(), root.tick(),KimodoControls.controller(replay)), .55F, .55F);
                return true;
            }
        }
        double tick = keyframes.fromGraphX(context.mouseX) + keyframes.getClipOffset();
        KimodoTimelineOverlay.Hit hit = KimodoTimelineOverlay.hit(replay, area, tick, context.mouseY);
        if (hit == null) {
            if(context.mouseButton==0 && KimodoTimelineOverlay.isPromptLane(area,context.mouseY)) {
                KimodoControls.selectNativeStrip(replay,-1,false);return true;
            }
            if (context.mouseButton == 1 && KimodoTimelineOverlay.isPromptLane(area, context.mouseY)) {
                openAddMenu(context, replay, tick);
                return true;
            }
            return false;
        }
        KimodoRootGizmoTool.clear(KimodoControls.controller(hit.replay()));
        if(context.mouseButton!=0 && context.mouseButton!=1)return false;
        boolean extend = Window.isShiftPressed(), toggle=Window.isCtrlPressed();
        var hitStrip=((KimodoReplayAccess)hit.replay()).kimodo$timeline().strips().get(hit.stripIndex());
        var eye=KimodoTimelineOverlay.eyeArea(area,hitStrip,v->keyframes.toGraphX(v-keyframes.getClipOffset()));
        if(context.mouseButton==0 && eye!=null && eye.isInside(context)) {
            clearDrag();KimodoControls.toggleNativePreview(hit.replay(),hit.stripIndex());return true;
        }
        if (context.mouseButton == 1 && KimodoControls.nativeStripSelected(hit.replay(), hit.stripIndex())) {
            openMenu(keyframes, context, hit.replay(), hit.stripIndex());
            return true;
        }
        if (!KimodoControls.selectNativeStrip(hit.replay(),hit.stripIndex(),context.mouseButton==0 && toggle,
            context.mouseButton==0 && extend,true)) return true;
        if(context.mouseButton==0 && (extend || toggle))return true;
        if (context.mouseButton == 0) {
            try {
                var strip = ((KimodoReplayAccess) hit.replay()).kimodo$timeline().strips().get(hit.stripIndex());
                int left = keyframes.toGraphX(strip.startTick() - keyframes.getClipOffset());
                int right = keyframes.toGraphX(strip.endTick() - keyframes.getClipOffset());
                int edge = Math.min(5, Math.max(1, (right - left) / 4));
                draggingMode = Math.abs(context.mouseX - left) <= edge ? -1
                    : (Math.abs(context.mouseX - right) <= edge ? 1 : 0);
                draggingReplay = hit.replay(); draggingIndex = hit.stripIndex();
                draggingCanvas = keyframes;
                draggingTick = Math.rint(tick);
                draggingMouseX=context.mouseX;dragStarted=false;
                KimodoControls.flush(draggingReplay);
            } catch (RuntimeException ignored) { clearDrag(); }
        }
        if (context.mouseButton == 1) {
            openMenu(keyframes, context, hit.replay(), hit.stripIndex());
            return true;
        }
        return context.mouseButton == 0;
    }

    static Double movingMarker(Replay replay,double source) { return replay==draggingReplay && fullBodyFrom!=null && Math.abs(source-fullBodyFrom)<.0001 ? draggingTick : null; }

    public static void handleMouse(UIFilmKeyframes keyframes, UIContext context) {
        if (draggingReplay == null || keyframes != draggingCanvas || context == null) return;
        double tick = Math.rint(keyframes.fromGraphX(context.mouseX) + keyframes.getClipOffset());
        if(fullBodyFrom!=null) { draggingTick=Math.max(0,tick); KimodoControls.seek(draggingReplay,(int)draggingTick); return; }
        if(!dragStarted && Math.abs(context.mouseX-draggingMouseX)<3)return;
        dragStarted=true;
        double delta=tick-draggingTick;
        if (Math.abs(delta) > 1e-9) {
            var before=((KimodoReplayAccess)draggingReplay).kimodo$timeline().strips();
            if(draggingIndex<0 || draggingIndex>=before.size()) {clearDrag();return;}
            var strip=before.get(draggingIndex);
            double edge=draggingMode>0?strip.endTick():strip.startTick();
            if(KimodoControls.dragNativeStrip(draggingReplay, draggingIndex, draggingMode, draggingMode==0?delta:edge+delta)) {
                var changed=((KimodoReplayAccess)draggingReplay).kimodo$timeline().strips().get(draggingIndex);
                draggingTick+=(draggingMode>0?changed.endTick():changed.startTick())-edge;
            }
        }
    }

    public static boolean release(UIFilmKeyframes keyframes, UIContext context) {
        if (draggingReplay == null || keyframes != draggingCanvas) return false;
        if(fullBodyFrom!=null && context!=null && context.mouseButton==0) {
            try {
                if(!dragSnapshot.equals(draggingReplay.properties.toData())) throw new IllegalArgumentException(KimodoText.text("native_root_stale"));
                KimodoControls.flush(draggingReplay);
                KimodoFullBodyMove.move(draggingReplay,fullBodyFrom,(float)draggingTick);
                KimodoControls.flush(draggingReplay);
            } catch(RuntimeException error) { KimodoControls.notice(draggingReplay,error.getMessage()); }
        }
        if(fullBodyFrom==null)KimodoControls.flush(draggingReplay);
        clearDrag();
        return context != null && context.mouseButton == 0;
    }

    private static void clearDrag() {
        draggingReplay = null; draggingIndex = -1; draggingMode = 0; draggingTick = 0;
        draggingCanvas = null;
        fullBodyFrom=null; dragSnapshot=null;
        dragStarted=false;
    }

    public static void cancel(UIFilmKeyframes keyframes) {
        if (draggingCanvas == keyframes) {KimodoControls.flush(draggingReplay);clearDrag();}
    }

    private static void openMenu(UIFilmKeyframes keyframes, UIContext context, Replay replay, int index) {
        ContextMenuManager menu = new ContextMenuManager();
        int count=KimodoControls.nativeEditIds(replay,index).size();
        menu.action(Icons.ADD, KimodoText.key("native_add_strip"), () -> addStrip(context, replay,
            keyframes.fromGraphX(context.mouseX) + keyframes.getClipOffset()));
        menu.action(Icons.EDIT, count>1?IKey.raw("修改所选 "+count+" 个条带的提示词"):KimodoText.key("native_edit_prompt"), () -> editPrompt(context, replay, index));
        menu.action(Icons.EDIT, IKey.raw("选区与肢体冻结"), () -> KimodoControls.openFreeze(replay,index));
        menu.action(Icons.PLAY, KimodoText.key("native_generate"), () -> KimodoControls.generateNativeStrip(replay, index));
        menu.action(Icons.PLAY,KimodoText.key("native_transition"),() -> KimodoControls.generateNativeTransition(replay,index));
        menu.action(Icons.ADD,KimodoText.key("motion_library"),() -> KimodoControls.openLibrary(replay,index));
        menu.action(Icons.REFRESH, KimodoText.key("native_preview_result"), () -> KimodoControls.previewNativeStrip(replay, index));
        boolean enabled = replay instanceof KimodoReplayAccess access && access.kimodo$timeline().strips().get(index).previewEnabled();
        menu.action(enabled?Icons.INVISIBLE:Icons.VISIBLE, count>1?IKey.raw((enabled?"关闭":"开启")+"所选 "+count+" 个条带的免烘焙预览"):
            KimodoText.key(enabled ? "native_direct_preview_off" : "native_direct_preview_on"),
            () -> KimodoControls.toggleNativePreview(replay, index,true));
        menu.action(Icons.CHECKMARK, KimodoText.key("native_apply_result"), () -> KimodoControls.applyNativeStrip(replay, index));
        menu.action(Icons.REMOVE, KimodoText.key("native_clear_baked"), () -> KimodoControls.clearNativeBake(replay, index));
        menu.action(Icons.REMOVE, count>1?IKey.raw("删除所选 "+count+" 个条带"):KimodoText.key("native_delete_strip"), () -> KimodoControls.deleteNativeStrip(replay, index));
        context.setContextMenu(menu.create());
    }

    private static void openAddMenu(UIContext context, Replay replay, double tick) {
        ContextMenuManager menu = new ContextMenuManager();
        menu.action(Icons.ADD, KimodoText.key("native_add_strip"), () -> addStrip(context, replay, tick));
        context.setContextMenu(menu.create());
    }

    private static void addStrip(UIContext context, Replay replay, double tick) {
        // Creation is immediate: an empty strip is useful as a durable timeline placeholder.
        // Prompt editing remains an explicit context-menu action on the new strip.
        KimodoControls.addNativeStrip(replay, tick);
    }

    private static void editPrompt(UIContext context, Replay replay, int index) {
        var ids=KimodoControls.nativeEditIds(replay,index);
        String current = "";
        if (replay instanceof KimodoReplayAccess access) {
            try { current = access.kimodo$timeline().strips().get(index).prompt(); } catch (RuntimeException ignored) {}
        }
        UITextareaOverlayPanel panel = new UITextareaOverlayPanel(ids.size()>1?IKey.raw("批量修改 "+ids.size()+" 个条带提示词"):KimodoText.key("native_edit_prompt"),
            ids.size()>1?IKey.raw("确认后，所选条带将使用相同提示词。"):IKey.EMPTY,
            value -> KimodoControls.editNativePrompt(replay, ids, value));
        panel.text.setText(current);
        UIOverlay.addOverlay(context, panel, .7F, .7F);
    }
}
