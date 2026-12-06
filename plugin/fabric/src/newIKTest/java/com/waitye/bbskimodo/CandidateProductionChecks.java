package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.film.*;
import mchorse.bbs_mod.forms.entities.StubEntity;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.api.client.events.FormPoseEvents;
import mchorse.bbs_mod.api.client.events.FilmEvents;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.controller.FilmEditorController;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.undo.UndoManager;

/** Actual transformed BBS metadata, native undo and MODEL_POSE callbacks. No visual quality claim. */
final class CandidateProductionChecks {
    private static int checks;
    private static void check(boolean ok,String message) {checks++;if(!ok)throw new AssertionError(message);}
    private static java.lang.reflect.Field field(Class<?> type,String name) throws Exception {
        var field=type.getDeclaredField(name);field.setAccessible(true);return field;
    }
    static void run() throws Exception {
        var model=new mchorse.bbs_mod.cubic.data.model.Model(null);
        var groups=new LinkedHashMap<String,mchorse.bbs_mod.cubic.data.model.ModelGroup>();
        MotionClip.baseline().forEach((name,bind)->{
            var group=new mchorse.bbs_mod.cubic.data.model.ModelGroup(name);
            group.initial.translate.set(bind.origin());group.initial.rotate.set(bind.rotate());groups.put(name,group);
        });
        MotionClip.baseline().forEach((name,bind)->{
            if(bind.parent()==null)model.topGroups.add(groups.get(name));else groups.get(bind.parent()).children.add(groups.get(name));
        });
        model.initialize();
        var instance=new mchorse.bbs_mod.cubic.ModelInstance("candidate-probe",model,null,null);
        instance.config.procedural.set(false);mchorse.bbs_mod.BBSModClient.getModels().models.put("candidate-probe",instance);
        var film=new Film();film.setId("candidate-probe");var a=film.replays.addReplay();var b=film.replays.addReplay();
        var access=(KimodoReplayAccess)a;
        var formA=new ModelForm();a.form.set(formA);var formB=new ModelForm();b.form.set(formB);
        formA.model.set("candidate-probe");formB.model.set("candidate-probe");
        var ea=new StubEntity();ea.setForm(formA);var eb=new StubEntity();eb.setForm(formB);
        var menu=new UIDashboard();menu.orbitUI.setControl(false);
        var panel=new UIFilmPanel(menu);field(UIDataDashboardPanel.class,"data").set(panel,film);
        panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(a);
        var controller=new FilmEditorController(film,panel.getController());
        controller.getEntities().put(a.getId(),ea);controller.getEntities().put(b.getId(),eb);
        var options=new GenerationOptions(2,true,2,2,5,false,.04,42,10);
        var first=clip(20);var second=clip(40);String old=KimodoStoredMotion.encode(clip(2));
        var strip=new KimodoTimelineModel.PromptStrip(100,120,"walk").withOptions(options).withMotion(old,"old");
        var batch=new CandidateBatch("c".repeat(32),CandidateBatch.embeddedProfileHash(),"a".repeat(64),"b".repeat(64),strip.id(),"film",a.getId(),100,120,options,
            List.of(new CandidateBatch.Candidate("candidate-01",42,KimodoStoredMotion.encode(first),""),
                    new CandidateBatch.Candidate("candidate-02",43,KimodoStoredMotion.encode(second),"")),0);
        var timeline=new KimodoTimelineModel();timeline.add(strip.withPending(batch));access.kimodo$timeline(timeline);
        var originalProperties=a.properties.toData().copy();var originalRoot=access.kimodo$root().toData().copy();
        var ambient=FilmControllerContext.instance;var oldEntities=ambient.entities;var oldReplay=ambient.replay;
        float[] clock={105.5F};
        try {
            KimodoMainPreview.register();KimodoMainPreview.syncStored(controller,t->clock[0]+t);
            ambient.entities=controller.getEntities();ambient.replay=a;
            KimodoMainPreview.previewCandidate(a,timeline.strips().get(0),first);
            var event=FormPoseEvents.MODEL_POSE.invoker();
            model.resetPose();event.apply(formA,ea,instance,.25F,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-5.75F)<.0001,"candidate uses controller sub-tick clock");
            check(clock[0]==105.5F && access.kimodo$timeline().strips().get(0).motionJson().equals(old),"preview keeps playhead and adopted motion");
            model.resetPose();event.apply(formB,eb,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.MATRICES);
            check(model.getGroup("Move_X").current.translate.equals(model.getGroup("Move_X").initial.translate),"shared model actor B excludes A candidate");
            KimodoMainPreview.closeCandidate(a);model.resetPose();
            event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-.55F)<.0001,"cancel restores adopted motion at same clock");
            timeline.replaceStrips(List.of(timeline.strips().get(0).withPending(batch.select(1))));access.kimodo$timeline(timeline);
            KimodoMainPreview.previewCandidate(a,timeline.strips().get(0),second);model.resetPose();
            event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-11)<.0001,"selected candidate changes temporary output");
            // A second viewport uses a separate controller clock and exact entity map.
            var other=new FilmEditorController(film,panel.getController());
            var otherEntity=new StubEntity();otherEntity.setForm(formA);other.getEntities().put(a.getId(),otherEntity);
            try {
                KimodoMainPreview.syncStored(other,t->112F);ambient.entities=other.getEntities();model.resetPose();
                event.apply(formA,otherEntity,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.MATRICES);
                check(Math.abs(model.getGroup("Move_X").current.translate.x-24)<.0001,"second controller evaluates its own playhead");
            } finally {FilmEvents.SHUTDOWN.invoker().onFilmShutdown(other);ambient.entities=controller.getEntities();}
            model.resetPose();event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-11)<.0001,"closing second controller retains first controller candidate");
            KimodoMainPreview.retainCandidate(a,"different-strip");model.resetPose();
            event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-.55F)<.0001,"strip switch releases temporary candidate");
            var history=new UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();
            mchorse.bbs_mod.data.types.BaseType[] before={null};
            a.preCallback((value,flags)->before[0]=a.toData().copy());
            a.postCallback((value,flags)->history.pushUndo(new ValueChangeUndo(a.getPath(),before[0],a.toData().copy()).noMerging()));
            String pending=access.kimodo$timelineData().get();
            timeline.replaceStrips(List.of(timeline.strips().get(0).adoptCandidate()));access.kimodo$timeline(timeline);
            String adopted=access.kimodo$timelineData().get();
            check(history.getTotalUndos()==1,"adoption creates one native undo transaction");
            check(a.properties.toData().equals(originalProperties) && access.kimodo$root().toData().equals(originalRoot),"adoption leaves authored bone and root channels intact");
            check(history.undo(film) && access.kimodo$timelineData().get().equals(pending),"native undo restores old motion and selected batch");
            check(history.redo(film) && access.kimodo$timelineData().get().equals(adopted),"native redo restores adoption");
            var bytes=new java.io.ByteArrayOutputStream();mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes,film.toData());
            var loaded=new Film();loaded.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(new java.io.ByteArrayInputStream(bytes.toByteArray())).asMap());
            var restored=((KimodoReplayAccess)loaded.replays.getList().get(0)).kimodo$timeline().strips().get(0);
            check(restored.pending().selected()==1 && restored.pending().candidates().size()==2,"actual film binary restores candidate batch and selection");
            check(restored.motionJson().equals(KimodoStoredMotion.encode(second)),"actual film binary restores adoption");
            timeline.replaceStrips(List.of(timeline.strips().get(0).withPending(null)));access.kimodo$timeline(timeline);
            check(access.kimodo$timeline().strips().get(0).motionJson().equals(restored.motionJson()),"clear pending keeps adopted action");
            check(history.undo(film) && access.kimodo$timeline().strips().get(0).pending()!=null,"native undo restores cleared pending batch");
            KimodoMainPreview.previewCandidate(a,access.kimodo$timeline().strips().get(0),second);
            FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);
            KimodoMainPreview.syncStored(controller,t->105.5F);model.resetPose();
            event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-11)<.0001,"film reopens with adopted action");
            // The adopted second candidate equals the former preview, so explicitly replace it to test release.
            timeline.replaceStrips(List.of(access.kimodo$timeline().strips().get(0).withMotion(old,"old")));access.kimodo$timeline(timeline);model.resetPose();
            event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-.55F)<.0001,"shutdown releases candidate even when same replay reopens");
            var grid=new KimodoCandidatePanel(a,strip.withPending(batch),i->{},()->true,()->null);
            model.resetPose();grid.sampleAt(7.5F);
            var gridEvent=FormPoseEvents.MODEL_POSE.invoker();
            check(model.getGroup("Move_X").current.translate.equals(model.getGroup("Move_X").initial.translate),"grid sampling never poses the shared renderer");
            var previews=(List<?>)field(KimodoCandidatePanel.class,"views").get(grid);check(previews.size()==2,"grid contains two independent candidates");
            int number=0;
            for(var view:previews) {
                var accessor=view.getClass().getDeclaredMethod("form");accessor.setAccessible(true);var detached=(ModelForm)accessor.invoke(view);
                check(detached!=formA,"candidate has a detached form identity");var detachedEntity=new StubEntity();detachedEntity.setForm(detached);
                model.resetPose();gridEvent.apply(detached,detachedEntity,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
                check(Math.abs(model.getGroup("Move_X").current.translate.x-7.5F*(++number))<.0001,"grid candidate keeps its own absolute pose: "+model.getGroup("Move_X").current.translate.x);
                model.resetPose();gridEvent.apply(formB,eb,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.MATRICES);
                check(model.getGroup("Move_X").current.translate.equals(model.getGroup("Move_X").initial.translate),"grid candidate cannot affect actor B");
            }
            grid.onClose();
            for(var view:previews){var accessor=view.getClass().getDeclaredMethod("form");accessor.setAccessible(true);var detached=(ModelForm)accessor.invoke(view);var detachedEntity=new StubEntity();detachedEntity.setForm(detached);model.resetPose();gridEvent.apply(detached,detachedEntity,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);check(model.getGroup("Move_X").current.translate.equals(model.getGroup("Move_X").initial.translate),"closing grid releases every detached override");}
            check(a.properties.toData().equals(originalProperties)&&access.kimodo$root().toData().equals(originalRoot),"grid playback leaves source tracks unchanged");
            var automatic=KimodoControls.adoptFirstCandidate(strip.withPreviewEnabled(false),batch.select(1));
            check(automatic.pending().selected()==0&&automatic.pending().candidates().size()==2,"completion defaults to first usable candidate and retains alternatives");
            check(automatic.motionJson().equals(KimodoStoredMotion.encode(first))&&automatic.previewEnabled(),"first result adopted and persistent preview enabled");
            timeline.replaceStrips(List.of(automatic));access.kimodo$timeline(timeline);KimodoMainPreview.closeCandidate(a);model.resetPose();
            event.apply(formA,ea,instance,0,new org.joml.Matrix4f(),FormPoseEvents.Pass.RENDER);
            check(Math.abs(model.getGroup("Move_X").current.translate.x-5.5F)<.0001,"automatic adoption renders without manual select/preview");
            var single=new CandidateBatch(batch.jobId(),batch.profileHash(),batch.sourceHash(),batch.rootHash(),strip.id(),batch.film(),batch.actor(),batch.start(),batch.end(),new GenerationOptions(1,true,2,2,5,false,.04,42,10),
                List.of(batch.candidates().get(0)),0);
            check(KimodoControls.adoptFirstCandidate(strip,single).motionJson().equals(KimodoStoredMotion.encode(first)),"single candidate needs no confirmation");
            var failed=new CandidateBatch(batch.jobId(),batch.profileHash(),batch.sourceHash(),batch.rootHash(),strip.id(),batch.film(),batch.actor(),batch.start(),batch.end(),options,
                List.of(new CandidateBatch.Candidate("candidate-01",42,"","test failure"),batch.candidates().get(1)),0);
            check(KimodoControls.adoptFirstCandidate(strip,failed).pending().selected()==1,"first failed slot falls through to first successful result");
        } finally {
            a.resetCallbacks();KimodoMainPreview.closeCandidate(a);
            FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);
            ambient.entities=oldEntities;ambient.replay=oldReplay;model.resetPose();
        }
        System.out.println("BBS_KIMODO_CANDIDATES_PRODUCTION_OK "+checks);
    }
    private static MotionClip clip(float end) {
        var a=new LinkedHashMap<String,MotionClip.Value>();var b=new LinkedHashMap<String,MotionClip.Value>();
        for(String bone:MotionClip.BONES) {
            a.put(bone,new MotionClip.Value(new float[]{0,0,0,1},new float[]{0,0,0}));
            b.put(bone,new MotionClip.Value(new float[]{0,0,0,1},new float[]{bone.equals("Move_X")?end:0,0,0}));
        }
        return new MotionClip(MotionClip.baseline(),List.of(new MotionClip.Frame(0,a),new MotionClip.Frame(20,b)),"candidate-probe");
    }
}
