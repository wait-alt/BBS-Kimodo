package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.film.Film;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.framework.elements.input.text.UITextarea;

/** Actual panel callbacks, persistence, actor isolation and native undo in the production client. */
final class StripEditingProductionChecks {
    static int checks;
    static void check(boolean ok,String why) {checks++;if(!ok)throw new AssertionError("Strip editing: "+why);}
    static java.lang.reflect.Field field(Class<?> type,String name)throws Exception {
        var f=type.getDeclaredField(name);f.setAccessible(true);return f;
    }
    static Object call(Object target,String name,Class<?>[] types,Object... args)throws Exception {
        var m=target.getClass().getDeclaredMethod(name,types);m.setAccessible(true);return m.invoke(target,args);
    }
    static void run() throws Exception {
        var film=new Film();film.setId("strip-editing-probe");
        var actor=film.replays.addReplay();actor.form.set(new ModelForm());
        var other=film.replays.addReplay();other.form.set(new ModelForm());
        var access=(KimodoReplayAccess)actor;var otherAccess=(KimodoReplayAccess)other;
        var a=new KimodoTimelineModel.PromptStrip(10,30,"walk");
        var b=new KimodoTimelineModel.PromptStrip(40,60,"turn");
        var c=new KimodoTimelineModel.PromptStrip(70,90,"stop");
        var timeline=new KimodoTimelineModel();timeline.replaceStrips(List.of(a,b,c));access.kimodo$timeline(timeline);
        otherAccess.kimodo$timeline(timeline);var otherBefore=other.toData().copy();
        var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);
        field(UIDataDashboardPanel.class,"data").set(panel,film);
        menu.main.add(panel);panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(actor);
        Replay[] selected={actor};var controls=new KimodoControls(panel,()->selected[0]);
        var handler=new mchorse.bbs_mod.ui.film.utils.UIFilmUndoHandler(panel);
        field(UIFilmPanel.class,"undoHandler").set(panel,handler);film.preCallback(handler::handlePreValues);
        KimodoControls.selectNativeStrip(actor,0,false);KimodoControls.selectNativeStrip(actor,2,true,false,true);
        var session=field(KimodoControls.class,"session").get(controls);
        var model=(KimodoTimelineModel)field(session.getClass(),"nativeTimeline").get(session);
        check(model.selected().equals(Set.of(0,2)),"Ctrl selects separated strips in real controls");
        var prompt=(UITextarea<?>)field(KimodoControls.class,"nativeStripPrompt").get(controls);
        prompt.callback.accept(prompt.getText());
        check(access.kimodo$timeline().strips().get(0).prompt().equals("walk"),"delayed callback after selection cannot overwrite mixed prompts");
        int undos=handler.getUndoManager().getTotalUndos();
        KimodoControls.editNativePrompt(actor,2,"run");
        var strips=access.kimodo$timeline().strips();
        check(strips.get(0).prompt().equals("run")&&strips.get(2).prompt().equals("run")&&strips.get(1).prompt().equals("turn"),"menu edits only selected strips");
        check(prompt.getText().equals("run")&&model.selected().equals(Set.of(0,2)),"panel and selection synchronize");
        check(handler.getUndoManager().getTotalUndos()==undos+1,"batch prompt edit creates one undo");
        check(handler.getUndoManager().undo(film),"batch prompt undo executes");
        check(access.kimodo$timeline().strips().get(0).prompt().equals("walk")&&access.kimodo$timeline().strips().get(2).prompt().equals("stop"),"undo restores distinct originals");
        check(handler.getUndoManager().redo(film),"batch prompt redo executes");
        KimodoControls.selectNativeStrip(actor,0,false,false,true);
        prompt.setText("jump");prompt.callback.accept("jump");panel.flushUndo();
        check(access.kimodo$timeline().strips().get(2).prompt().equals("jump"),"panel edits selected group");
        KimodoControls.toggleNativePreview(actor,0);
        check(!access.kimodo$timeline().strips().get(0).previewEnabled()&&access.kimodo$timeline().strips().get(2).previewEnabled(),"eye toggles only its own strip");
        KimodoControls.toggleNativePreview(actor,2,true);
        check(!access.kimodo$timeline().strips().get(2).previewEnabled()&&access.kimodo$timeline().strips().get(1).previewEnabled(),"menu preview toggle acts on selection");
        KimodoControls.dragNativeStrip(actor,0,0,5);panel.flushUndo();
        strips=access.kimodo$timeline().strips();
        check(strips.get(0).startTick()==15&&strips.get(2).startTick()==75&&strips.get(1).startTick()==40,"drag moves selected group only");
        var frozen=strips.get(2).withFreeze(LimbFreeze.empty(20));
        model.replaceStripsPreservingSelection(List.of(strips.get(0),strips.get(1),frozen));access.kimodo$timeline(model);
        var before=access.kimodo$timelineData().get();
        check(!KimodoControls.dragNativeStrip(actor,0,0,2)&&access.kimodo$timelineData().get().equals(before),"blocked frozen strip makes entire group drag atomic");
        var eye=KimodoTimelineOverlay.eyeArea(new mchorse.bbs_mod.ui.utils.Area(100,20,100,46),a,t->(int)t+100);
        check(eye==null,"narrow strip leaves resize handles available");
        eye=KimodoTimelineOverlay.eyeArea(new mchorse.bbs_mod.ui.utils.Area(100,20,100,46),a,t->(int)(t*3)+100);
        check(eye!=null&&eye.x==136&&eye.w==10,"eye draw and hit geometry shared");
        field(session.getClass(),"nativeGenerationOwner").set(session,actor);
        field(session.getClass(),"nativeGenerationFilm").set(session,film);
        model.selectAdjacent(0,false);
        field(session.getClass(),"nativeResult").set(session,KimodoNativeResult.capture(model,film.getId(),actor.getId(),"hash",List.of()));
        var task=(GenerationTask)field(session.getClass(),"task").get(session);
        field(GenerationTask.class,"state").set(task,"running");field(GenerationTask.class,"phase").set(task,"sampling");
        field(GenerationTask.class,"detail").set(task,new GenerationProgressDetail(2,3,1,2,5,10));
        field(GenerationTask.class,"progress").setDouble(task,.5);
        check(KimodoControls.nativeStripProgress(actor,a.id()).progress()==.5,"strip uses live task sampling snapshot");
        check(KimodoControls.nativeStripProgress(actor,b.id())==null&&KimodoControls.nativeStripProgress(other,a.id())==null,"progress does not leak to other strip or actor even with same ID");
        selected[0]=other;
        check(KimodoControls.nativeStripProgress(actor,a.id())!=null,"task binding survives selection change");
        selected[0]=actor;field(GenerationTask.class,"state").set(task,"idle");call(controls,"clearNativeGenerationState",new Class<?>[]{session.getClass()},session);
        KimodoControls.selectNativeStrip(actor,0,false);KimodoControls.selectNativeStrip(actor,2,true,false,true);
        var ids=KimodoControls.nativeEditIds(actor,0);
        KimodoControls.deleteNativeStrip(actor,0);
        check(access.kimodo$timeline().strips().size()==1&&access.kimodo$timeline().strips().get(0).id().equals(b.id()),"delete selected group preserves unselected strip");
        before=access.kimodo$timelineData().get();KimodoControls.editNativePrompt(actor,ids,"stale");
        check(access.kimodo$timelineData().get().equals(before),"stale prompt dialog cannot edit different strip at old index");
        check(handler.getUndoManager().undo(film)&&access.kimodo$timeline().strips().size()==3,"batch deletion is undoable");
        check(otherBefore.equals(other.toData()),"all edits isolate other actor");
        film.preCallback(null);KimodoMainPreview.closeCandidate(actor);
        System.out.println("BBS_KIMODO_STRIP_EDITING_OK "+checks);
    }
}
