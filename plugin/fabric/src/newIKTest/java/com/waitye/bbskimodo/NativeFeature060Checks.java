package com.waitye.bbskimodo;

import java.nio.file.*;
import java.util.*;
import mchorse.bbs_mod.film.Film;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.keyframes.KeyframeLoop;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.data.types.BaseType;

/** Actual Fabric mixins, serialized film data and native undo, in the disposable client only. */
final class NativeFeature060Checks {
    private static int checks;
    private static void check(boolean ok,String description) {checks++;if(!ok)throw new AssertionError(description);}
    static void run() throws Exception {
        MotionClip diagnostic=MotionClip.read(Path.of(System.getProperty("kimodo.test.clip")));
        var clip=KimodoStoredMotion.slice(diagnostic,0,10);
        String motion=KimodoStoredMotion.encode(clip);
        var parsed=MotionClip.parse(motion);
        check(parsed.frames().size()==clip.frames().size(),"strict stored wire roundtrip");
        var oldRange=new MotionClip.EditRange("old-import","old-film","old-actor",200,210,"old-hash","native-bbs",1);
        var sourceRange=new MotionClip(clip.bind(),clip.frames(),clip.source(),"range-hash",null,oldRange,List.of(2F,8F));
        var reusableRange=sourceRange.forLibrary();
        check(reusableRange.editRange()==null && reusableRange.sourceHash().isEmpty(),"library preview discards original film actor and range snapshot");
        check(reusableRange.frames()==sourceRange.frames() && reusableRange.bind()==sourceRange.bind() && reusableRange.fullBodyKeyTicks().equals(List.of(2F,8F)),"library preview preserves poses rig and author key times");
        var continuation=new MotionClip.Continuation("old-snapshot",200,0,0);
        var sourceAppend=new MotionClip(clip.bind(),clip.frames(),clip.source(),"append-hash",continuation,null);
        check(sourceAppend.forLibrary().continuation()==null,"library preview discards original continuation snapshot");
        check(sourceRange.forTarget(true).editRange()==oldRange && sourceAppend.continuation()==continuation,"ordinary loading retains source and continuation protections");
        var film=new Film();film.setId("feature-060-probe");var replay=film.replays.addReplay();var access=(KimodoReplayAccess)replay;
        var sourceForm=new mchorse.bbs_mod.forms.forms.ModelForm();sourceForm.model.set("kimodo_native_timeline_probe");sourceForm.boneTracks.set(true);replay.form.set(sourceForm);
        var timeline=new KimodoTimelineModel();
        var strip=new KimodoTimelineModel.PromptStrip(20,40,"walk").withMotion(motion,"generated-1");
        timeline.add(strip);access.kimodo$timeline(timeline);
        var saved=film.toData().copy();var loaded=new Film();loaded.fromData(saved.copy());
        var restored=((KimodoReplayAccess)loaded.replays.getList().get(0)).kimodo$timeline().strips().get(0);
        check(restored.id().equals(strip.id()) && restored.motionJson().equals(motion),"entire film reload preserves strip id and embedded motion");
        var resized=restored.withBounds(60,100).withPrompt("edited");
        check(resized.motionJson().equals(motion),"move resize and prompt edit preserve motion");
        var fitted=KimodoStoredMotion.fit(MotionClip.parse(resized.motionJson()),40);
        check(fitted.frames().get(fitted.frames().size()-1).tick()==40,"stored motion retimed to strip duration");
        check(Arrays.equals(MotionClipSampler.sample(fitted,20).bones().get("head").t(),MotionClipSampler.sample(parsed,5).bones().get("head").t()),"retiming preserves middle pose");
        check(resized.withResult(KimodoTimelineModel.GenerationState.APPLIED,"generated-1").motionJson().equals(motion),"apply retains embedded action");
        check(resized.withResult(KimodoTimelineModel.GenerationState.FAILED,"failed-2").motionJson().equals(motion),"failed regeneration retains previous action");
        check(resized.withMotion(motion,"generated-2").id().equals(strip.id()),"replacement retains stable strip identity");
        largeFilmRoundtrip(motion);

        var history=new UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();BaseType[] before={null};int[] events={0};
        replay.preCallback((value,flags)->{before[0]=replay.toData().copy();events[0]++;});
        replay.postCallback((value,flags)->{events[0]++;history.pushUndo(new ValueChangeUndo(replay.getPath(),before[0],replay.toData().copy()).noMerging());});
        var oldRoot=replay.properties.<PoseTransform>getOrCreate(TrackId.bone("","Move_X"));
        var initial=new PoseTransform();initial.translate.set(3,2,-7);oldRoot.insert(0,initial);
        KimodoRootNodes.insert(replay,10);
        check(KimodoRootNodes.sample(replay,10).translate.equals(initial.translate),"first independent root samples legacy translation");
        var legacy=replay.properties.toData().copy();events[0]=0;int rootUndoBase=history.getTotalUndos();
        var rootBefore=replay.toData().copy();
        check(KimodoRootNodes.move(replay,10,8,-5),"independent root can be edited");
        check(replay.properties.toData().equals(legacy),"root edits do not write Move_X");
        check(events[0]==2 && history.getTotalUndos()==rootUndoBase+1,"root edit is one native transaction");
        var rootAfter=replay.toData().copy();
        check(history.undo(film) && replay.toData().equals(rootBefore),"root native undo restores independent channel");
        check(history.redo(film) && replay.toData().equals(rootAfter),"root native redo restores independent channel");
        var rootCopy=new Replay("root-copy");rootCopy.fromData(replay.toData().copy());
        check(KimodoRootNodes.sample(rootCopy,10).translate.x==8,"root survives replay reload");
        var basis=new org.joml.Matrix4f().translate(40,6,-25).rotateY(.7F).scale(-.125F,.125F,.125F);
        var world=KimodoRootNodes.world(basis,8,-5);var local=KimodoRootNodes.local(basis,world.x,world.z);
        check(Math.abs(local.x-8)<.0001 && Math.abs(local.z+5)<.0001,"local world root conversion includes rotation scale and reflected X");

        var limb=replay.properties.<PoseTransform>getOrCreate(TrackId.bone("","left_arm"));
        var armKey=limb.get(limb.insert(12.5F,new PoseTransform()));armKey.setDuration(2);armKey.setMotionShift(.2F);
        var other=replay.properties.<PoseTransform>getOrCreate(TrackId.bone("","right_arm"));other.insert(12.5F,new PoseTransform());
        var unrelated=replay.properties.<PoseTransform>getOrCreate(TrackId.bone("","unmapped"));unrelated.insert(12.5F,new PoseTransform());
        var style=armKey.toData().copy();var moveBefore=replay.toData().copy();events[0]=0;int moveUndoBase=history.getTotalUndos();
        check(KimodoFullBodyMove.move(replay,12.5F,17.5F),"full body marker moves mapped limb keys");
        check(limb.find(17.5F).a==armKey && other.get(0).getTick()==17.5F,"all participating tracks move together");
        check(unrelated.get(0).getTick()==12.5F,"unmapped key remains unchanged");
        armKey.setTick(12.5F);check(armKey.toData().equals(style),"marker movement preserves native key style");armKey.setTick(17.5F);
        check(events[0]==2 && history.getTotalUndos()==moveUndoBase+1,"full body movement is one undo entry");
        check(history.undo(film) && replay.toData().equals(moveBefore),"one undo restores all limbs and metadata");
        limb=replay.properties.get(TrackId.bone("","left_arm"));other=replay.properties.get(TrackId.bone("","right_arm"));
        other.insert(19,new PoseTransform());var collision=replay.toData().copy();
        try {KimodoFullBodyMove.move(replay,12.5F,19);throw new AssertionError("collision accepted");}catch(IllegalArgumentException expected){checks++;}
        check(replay.toData().equals(collision),"collision rejects whole transaction");
        limb.putLoop(new KeyframeLoop("loop",10,15,30));var loopData=replay.toData().copy();
        try {KimodoFullBodyMove.move(replay,12.5F,25);throw new AssertionError("loop source escape accepted");}catch(IllegalArgumentException expected){checks++;}
        check(replay.toData().equals(loopData),"loop source limit rejects whole transaction");
        replay.resetCallbacks();
        persistentPreview();
        library();
        launcher();
        auditExistingFilms();
        System.out.println("BBS_KIMODO_FEATURE_060_OK "+checks);
    }
    /** Optional user-file diagnosis: read only, write evidence only in the disposable test directory. */
    private static void auditExistingFilms() throws Exception {
        String manifest = System.getProperty("kimodo.test.filmAudit");
        if (manifest == null) return;
        var entries = com.google.gson.JsonParser.parseString(Files.readString(Path.of(manifest))).getAsJsonArray();
        var report = new com.google.gson.JsonArray();
        for (var entry : entries) {
            var source = entry.getAsJsonObject();
            var result = source.deepCopy();
            boolean loaded = false;
            try (var input = new java.util.zip.GZIPInputStream(Files.newInputStream(Path.of(source.get("path").getAsString())))) {
                var film = new Film();
                film.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(input).asMap());
                var bytes = new java.io.ByteArrayOutputStream();
                mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes, film.toData());
                var restored = new Film();
                restored.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(
                    new java.io.ByteArrayInputStream(bytes.toByteArray())).asMap());
                if (!film.toData().equals(restored.toData())) throw new AssertionError("Film upgrade roundtrip differs");
                result.addProperty("replays", film.replays.getList().size());
                loaded = true;
            } catch (java.io.IOException | RuntimeException error) {
                result.addProperty("bbs_error", error.toString());
            }
            result.addProperty("bbs_loaded_and_roundtripped", loaded);
            report.add(result);
            check(loaded == source.get("structurally_complete").getAsBoolean(), "BBS confirms film audit: " + source.get("path"));
        }
        Files.writeString(Path.of("film-audit.json"), new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(report));
    }
    private static void largeFilmRoundtrip(String motion) throws Exception {
        var film = new Film();
        var replay = film.replays.addReplay();
        var access = (KimodoReplayAccess) replay;
        var timeline = new KimodoTimelineModel();
        var keys = new ArrayList<KimodoTimelineModel.GeneratedKey>();
        for (int i = 0; i < 3000; i++)
            keys.add(new KimodoTimelineModel.GeneratedKey("right_arm", i / 100D,
                List.of(0F,0F,0F,1F), List.of(i / 100F,0F,0F)));
        timeline.add(new KimodoTimelineModel.PromptStrip(0,40,"walk").withMotion(motion,"large")
            .withGeneratedKeys(keys));
        access.kimodo$timeline(timeline);
        String expected = access.kimodo$timelineData().get();
        check(expected.length()>65535,"film probe exceeds legacy UTF limit with real bake metadata");
        var bytes = new java.io.ByteArrayOutputStream();
        mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes,film.toData());
        var loaded = new Film();
        loaded.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(
            new java.io.ByteArrayInputStream(bytes.toByteArray())).asMap());
        var restored = (KimodoReplayAccess)loaded.replays.getList().get(0);
        check(restored.kimodo$timelineData().get().equals(expected),"large film survives actual BBS binary write and read");
        check(restored.kimodo$timeline().strips().get(0).generatedKeys().size()==3000,
            "large film restores complete generated-key metadata");
        var legacy = new KimodoTimelineValue("legacy");
        legacy.fromData(new mchorse.bbs_mod.data.types.StringType(expected));
        check(legacy.get().equals(expected),"legacy single string timeline remains readable");
        String unicode = "中\u0000😀".repeat(20000);
        legacy.set(unicode);
        bytes = new java.io.ByteArrayOutputStream();
        mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes,legacy.toData());
        var unicodeCopy = new KimodoTimelineValue("unicode");
        unicodeCopy.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(
            new java.io.ByteArrayInputStream(bytes.toByteArray())));
        check(unicodeCopy.get().equals(unicode),"chunking preserves modified UTF and surrogate boundaries");
    }
    private static void persistentPreview() throws Exception {
        var binds=MotionClip.baseline();var model=new mchorse.bbs_mod.cubic.data.model.Model(null);
        var groups=new LinkedHashMap<String,mchorse.bbs_mod.cubic.data.model.ModelGroup>();
        binds.forEach((name,bind)->{
            var group=new mchorse.bbs_mod.cubic.data.model.ModelGroup(name);
            group.initial.translate.set(bind.origin());group.initial.rotate.set(bind.rotate());groups.put(name,group);
        });
        binds.forEach((name,bind)->{if(bind.parent()==null)model.topGroups.add(groups.get(name));else groups.get(bind.parent()).children.add(groups.get(name));});model.initialize();
        var instance=new mchorse.bbs_mod.cubic.ModelInstance("stored-preview-probe",model,null,null);
        var firstPose=new LinkedHashMap<String,MotionClip.Value>();var lastPose=new LinkedHashMap<String,MotionClip.Value>();
        for(String bone:MotionClip.BONES) {
            firstPose.put(bone,new MotionClip.Value(new float[]{0,0,0,1},new float[]{0,0,0}));
            lastPose.put(bone,new MotionClip.Value(new float[]{0,0,0,1},new float[]{bone.equals("Move_X")?20:0,0,0}));
        }
        var clip=new MotionClip(binds,List.of(new MotionClip.Frame(0,firstPose),new MotionClip.Frame(20,lastPose)),"stored-preview-probe");
        var film=new Film();var actor=film.replays.addReplay();var other=film.replays.addReplay();
        var timeline=new KimodoTimelineModel();
        timeline.add(new KimodoTimelineModel.PromptStrip(100,120,"walk").withMotion(KimodoStoredMotion.encode(clip),"v1"));
        ((KimodoReplayAccess)actor).kimodo$timeline(timeline);
        var controller=new mchorse.bbs_mod.film.BaseFilmController(film) {
            public Map<String,Integer> getActors(){return Map.of();}
            public int getTick(){return 105;}
        };
        var form=new mchorse.bbs_mod.forms.forms.ModelForm();var otherForm=new mchorse.bbs_mod.forms.forms.ModelForm();
        var entity=new mchorse.bbs_mod.forms.entities.StubEntity();entity.setForm(form);
        var otherEntity=new mchorse.bbs_mod.forms.entities.StubEntity();otherEntity.setForm(otherForm);
        controller.getEntities().put(actor.getId(),entity);controller.getEntities().put(other.getId(),otherEntity);
        var context=mchorse.bbs_mod.film.FilmControllerContext.instance;var oldEntities=context.entities;var oldReplay=context.replay;
        var event=mchorse.bbs_mod.api.client.events.FormPoseEvents.MODEL_POSE.invoker();
        var pass=mchorse.bbs_mod.api.client.events.FormPoseEvents.Pass.RENDER;
        try {
            context.entities=controller.getEntities();context.replay=actor;
            mchorse.bbs_mod.api.client.events.FilmEvents.CREATED.invoker().onFilmCreated(controller);
            check(KimodoMainPreview.isActive(actor),"film creation restores stored preview without controls panel");
            model.resetPose();var root=model.getGroup("Move_X");root.current.translate.x+=30;
            event.apply(form,entity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(Math.abs(root.current.translate.x-root.initial.translate.x-5.5F)<.0001,"stored preview overrides baked source instead of adding twice");
            event.apply(form,entity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(Math.abs(root.current.translate.x-root.initial.translate.x-5.5F)<.0001,"repeated preview evaluation never accumulates");
            model.resetPose();event.apply(otherForm,otherEntity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(root.current.translate.equals(root.initial.translate),"stored preview excludes another actor sharing model");
            var data=((KimodoReplayAccess)actor);var off=data.kimodo$timeline();
            off.replaceStrips(List.of(off.strips().get(0).withPreviewEnabled(false)));data.kimodo$timeline(off);
            model.resetPose();event.apply(form,entity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(root.current.translate.equals(root.initial.translate),"persisted preview switch updates while paused");
            var on=data.kimodo$timeline();on.replaceStrips(List.of(on.strips().get(0).withPreviewEnabled(true)));data.kimodo$timeline(on);
            event.apply(form,entity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(Math.abs(root.current.translate.x-root.initial.translate.x-5.5F)<.0001,"preview switch can be enabled repeatedly");
            mchorse.bbs_mod.api.client.events.FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);
            check(!KimodoMainPreview.isActive(actor),"controller shutdown releases preview");
            mchorse.bbs_mod.api.client.events.FilmEvents.CREATED.invoker().onFilmCreated(controller);
            model.resetPose();event.apply(form,entity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(Math.abs(root.current.translate.x-root.initial.translate.x-5.5F)<.0001,"controller recreation restores embedded motion");
            root.initial.translate.x+=1;model.resetPose();event.apply(form,entity,instance,.5F,new org.joml.Matrix4f(),pass);
            check(root.current.translate.equals(root.initial.translate),"changed incompatible rig rejects stored preview");root.initial.translate.x-=1;
        } finally {
            mchorse.bbs_mod.api.client.events.FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);
            context.entities=oldEntities;context.replay=oldReplay;
        }
    }
    private static void library() throws Exception {
        Path root=Files.createTempDirectory("kimodo-library-check-");
        try {
            Path first=root.resolve("bridge/jobs/a/star_motion.json"),second=root.resolve("bridge/editor_exports/b/star_motion.json");
            Files.createDirectories(first.getParent());Files.createDirectories(second.getParent());Files.writeString(first,"{}");Files.writeString(second,"{}");
            Files.writeString(first.resolveSibling("star_motion.raw.json"),"{}");
            var entries=KimodoMotionLibrary.scan(root);
            check(entries.size()==2,"library scans bridge jobs and editor exports excluding raw duplicates");
            check(entries.get(0).created()>=entries.get(1).created(),"library ordered by creation time");
            check(entries.get(0).label().matches("\\d{4}-\\d{2}-\\d{2} .*"),"library friendly creation time label");
            check(Files.readString(first).equals("{}") && Files.readString(second).equals("{}"),"library leaves source names and contents intact");
            for(String directory:List.of("runtime/studio/legacy-exports","runtime/studio/bbs-exports")) {
                Path motion=root.resolve(directory+"/sample/star_motion.json");Files.createDirectories(motion.getParent());Files.writeString(motion,"{}");
            }
            check(KimodoMotionLibrary.scan(root).size()==4,"library discovers original editor and Studio exchange folders");
        } finally {deleteTemporary(root);}
    }
    private static void launcher() throws Exception {
        String oldRoot=KimodoSettings.projectRoot.get(),oldPython=KimodoSettings.pythonPath.get();
        Path root=Files.createTempDirectory("kimodo-launch-check-");String key=null;
        try {
            String python=System.getProperty("kimodo.test.python");
            check(python!=null && Files.isRegularFile(Path.of(python)),"launcher test uses configured real Python");
            Files.createDirectories(root.resolve("bridge"));
            Files.createDirectories(root.resolve("runtime/models"));
            Files.writeString(root.resolve("bridge/server.py"),"""
                import sys,json
                from pathlib import Path
                from http.server import BaseHTTPRequestHandler,HTTPServer
                Path('argv.json').write_text(json.dumps(sys.argv))
                class Handler(BaseHTTPRequestHandler):
                    def do_GET(self):
                        health={'service':'bbs-kimodo','bridge_version':'0.7.2','protocol':1,'protocol_revision':4,
                            'torch_installed':True,'dependencies_ready':True,'weights_ready':True,
                            'capabilities':['native_conditions','generation_options_v1','multi_candidates_v1',
                                'whole_sequence_postprocess','local_channel_protection','target_profile_contract_v1','soma77_joint_tracks_v1',
                                'local_freeze_merge_v2','native_full_body_rotations_v1']}
                        self.send_response(200);self.end_headers();self.wfile.write(json.dumps(health).encode())
                    def log_message(self,*args): pass
                HTTPServer(('127.0.0.1',int(sys.argv[sys.argv.index('--port')+1])),Handler).serve_forever()
                """);
            KimodoSettings.projectRoot.set(root.toString());KimodoSettings.pythonPath.set(python);
            int port;try(var socket=new java.net.ServerSocket(0)){port=socket.getLocalPort();}
            key="http://127.0.0.1:"+port;String endpoint=key;
            var started=KimodoServiceLauncher.start(false,endpoint).get(15,java.util.concurrent.TimeUnit.SECONDS);
            check(started.endpoint().equals(endpoint) && started.page()==null,"direct Python launcher reaches isolated health endpoint");
            var args=com.google.gson.JsonParser.parseString(Files.readString(root.resolve("argv.json"))).getAsJsonArray();
            check(args.toString().contains("--no-postprocess") && args.toString().contains("--kimodo-root"),"launcher forwards bridge model arguments without shell");
            var children=KimodoServiceLauncher.class.getDeclaredField("CHILDREN");children.setAccessible(true);
            var processes=(Map<?,?>)children.get(null);Object process=processes.get(key);
            check(process!=null && KimodoServiceLauncher.start(false,endpoint).get().message().contains("复用") && processes.get(key)==process,"launcher reuses existing healthy service");
            var conflict=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
            conflict.createContext("/health",exchange->{byte[] data="{\"service\":\"other\"}".getBytes();exchange.sendResponseHeaders(200,data.length);exchange.getResponseBody().write(data);exchange.close();});conflict.start();
            try {
                try {KimodoServiceLauncher.start(false,"http://127.0.0.1:"+conflict.getAddress().getPort()).join();throw new AssertionError("foreign service accepted");}
                catch(java.util.concurrent.CompletionException expected){checks++;}
                check(conflict.getAddress().getPort()>0,"conflicting service remains running");
            }finally{conflict.stop(0);}
            var legacy=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
            legacy.createContext("/health",exchange->{byte[] data="{\"service\":\"bbs-kimodo\",\"bridge_version\":\"0.6.1\",\"protocol\":1}".getBytes();exchange.sendResponseHeaders(200,data.length);exchange.getResponseBody().write(data);exchange.close();});legacy.start();
            try {
                try {KimodoServiceLauncher.start(false,"http://127.0.0.1:"+legacy.getAddress().getPort()).join();throw new AssertionError("legacy Bridge accepted");}
                catch(java.util.concurrent.CompletionException expected){check(expected.getCause().getMessage().contains("target_profile_contract_v1"),"launcher identifies missing legacy capability");}
            }finally{legacy.stop(0);}
            System.out.println("BBS_KIMODO_LAUNCHER_CHECKS_OK");
        } finally {
            if(key!=null) {
                var field=KimodoServiceLauncher.class.getDeclaredField("CHILDREN");field.setAccessible(true);
                var processes=(Map<?,?>)field.get(null);var process=(Process)processes.remove(key);
                if(process!=null){
                    // Windows venv python.exe may redirect to a child interpreter which owns the log.
                    // Only terminate descendants of the fake service created by this test.
                    var descendants=process.descendants().toList();
                    for(var child:descendants)child.destroy();
                    for(var child:descendants)try{child.onExit().get(3,java.util.concurrent.TimeUnit.SECONDS);}catch(java.util.concurrent.TimeoutException e){child.destroyForcibly();child.onExit().get(3,java.util.concurrent.TimeUnit.SECONDS);}
                    process.destroy();if(!process.waitFor(3,java.util.concurrent.TimeUnit.SECONDS))process.destroyForcibly().waitFor();
                }
            }
            KimodoSettings.projectRoot.set(oldRoot);KimodoSettings.pythonPath.set(oldPython);deleteTemporary(root);
        }
    }
    private static void deleteTemporary(Path root) throws Exception {
        // Windows can retain inherited redirected-file handles briefly after process exit.
        for(int attempt=0;;attempt++) {
            try(var paths=Files.walk(root)) {
                for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
                return;
            } catch(java.nio.file.FileSystemException error) {
                if(attempt>=20)throw error;
                Thread.sleep(100);
            }
        }
    }
}
