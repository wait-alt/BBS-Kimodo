package com.waitye.bbskimodo;

import java.util.*;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.cubic.*;
import mchorse.bbs_mod.cubic.data.model.*;
import mchorse.bbs_mod.cubic.model.bobj.BOBJModel;
import mchorse.bbs_mod.bobj.*;
import mchorse.bbs_mod.film.*;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.forms.entities.StubEntity;
import mchorse.bbs_mod.forms.renderers.utils.MatrixCache;
import mchorse.bbs_mod.utils.pose.*;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.controller.FilmEditorController;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.api.client.events.*;

/** Numerical checks against actual installed BBS backends, not a second copy of retarget FK. */
final class RigProductionChecks {
    static int checks;
    static void check(boolean ok,String why){checks++;if(!ok)throw new AssertionError("Rig production: "+why);}
    static void near(Vector3f a,Vector3f b,String why){check(a.distance(b)<.0002F,why+" actual="+a+" expected="+b);}
    static void same(PoseTransform a,PoseTransform b,String why){near(a.translate,b.translate,why+" translation");check(Math.abs(a.createRotation().normalize().dot(b.createRotation().normalize()))>1-1e-5,why+" rotation");}
    static MotionClip.Value value(Quaternionf q,Vector3f t){return new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},new float[]{t.x,t.y,t.z});}
    record Fixture(ModelInstance instance,RigProfile profile) {}
    static Fixture fixture(String backend) {
        boolean cubic=backend.equals("cubic");float unit=cubic?16:1;
        var names=new ArrayList<String>();var parents=new LinkedHashMap<String,String>();var pivots=new HashMap<String,Vector3f>();var rest=new HashMap<String,Quaternionf>();
        var pending=new TreeSet<>(MotionClip.baseline().keySet());
        while(!pending.isEmpty())for(String n:List.copyOf(pending)) {
            var bind=MotionClip.baseline().get(n);if(bind.parent()!=null&&!parents.containsKey("rig."+bind.parent()))continue;
            String name="rig."+n,parent=bind.parent()==null?null:"rig."+bind.parent();
            if(n.equals("torso")){names.add("spine.extra");parents.put("spine.extra",parent);pivots.put("spine.extra",new Vector3f(.4F,1.3F,-.2F).mul(unit));rest.put("spine.extra",new Quaternionf().rotateX(.17F));parent="spine.extra";}
            names.add(name);parents.put(name,parent);
            pivots.put(name,new Vector3f(bind.origin()).mul(unit/16F).mul(1.13F).add(.31F*unit,0,-.27F*unit));
            rest.put(name,new Quaternionf().rotateXYZ(.13F,-.27F,.39F));pending.remove(n);
        }
        for(String helper:List.of("arm.twist","ornament")){names.add(helper);parents.put(helper,"rig.left_arm");pivots.put(helper,new Vector3f(.8F,1.4F,.2F).mul(unit));rest.put(helper,new Quaternionf().rotateZ(.09F));}
        IModel model;
        if(cubic) {
            var m=new Model(null);var groups=new HashMap<String,ModelGroup>();
            for(String n:names){var g=new ModelGroup(n);g.initial.translate.set(pivots.get(n));g.initial.rotate.set(rest.get(n).getEulerAnglesZYX(new Vector3f()).mul(180F/(float)Math.PI));groups.put(n,g);if(parents.get(n)==null)m.topGroups.add(g);else groups.get(parents.get(n)).children.add(g);}m.initialize();model=m;
        } else {
            var armature=new BOBJArmature("probe");var world=new HashMap<String,Quaternionf>();
            for(String n:names){var q=parents.get(n)==null?new Quaternionf(rest.get(n)):new Quaternionf(world.get(parents.get(n))).mul(rest.get(n));world.put(n,q);armature.addBone(new BOBJBone(armature.orderedBones.size(),n,Objects.toString(parents.get(n),""),new Matrix4f().translation(pivots.get(n)).rotate(q)));}armature.initArmature();model=new BOBJModel(armature,List.of(),false);
        }
        String id="kimodo-rig-probe-"+backend;var instance=new ModelInstance(id,model,null,null);instance.config.procedural.set(false);BBSModClient.getModels().models.put(id,instance);
        var p=RigModelAdapter.inspect(id,model);for(String role:MotionClip.BONES)p=p.withMapping(role,role.equals("torso")?List.of("spine.extra","rig.torso"):List.of("rig."+role));
        p=p.helper("arm.twist","follow:left_arm").helper("ornament","ignore").calibrated(unit*1.6F,73,unit*.21F,Map.of("head",new RigProfile.Rotation(new Quaternionf().rotateX(.12F))));p.requireComplete();RigProfiles.save(p);
        check(RigProfiles.read(id).hash().equals(p.hash()),backend+" disk profile roundtrip");return new Fixture(instance,p);
    }
    static MatrixCache capture(Fixture f,Map<String,MotionClip.Value> values) {
        f.instance.model.resetPose();var pose=new Pose();values.forEach((n,v)->{var t=MotionWriter.pose(v);t.fix=1;pose.transforms.put(n,t);});f.instance.model.applyPose(pose);var matrices=new MatrixCache();f.instance.captureMatrices(matrices);return matrices;
    }
    static Quaternionf world(MatrixCache cache,String bone,boolean cubic) {
        var m=new Matrix4f(cache.get(bone).matrix());if(cubic)m.rotateY((float)Math.PI);else m=new Matrix4f().rotateY((float)Math.PI).mul(m);return m.getUnnormalizedRotation(new Quaternionf()).normalize();
    }
    static void numerical(Fixture f,MotionClip canonical) {
        var p=f.profile;boolean cubic=p.backend().equals("cubic");String label=p.backend();
        var arbitrary=new HashMap<String,MotionClip.Value>();int i=0;
        for(var b:p.skeleton())arbitrary.put(b.name(),value(new Quaternionf().rotateXYZ(.017F*i++,.21F,-.11F),new Vector3f(.3F,-.13F,.27F)));
        var actual=capture(f,arbitrary);var detached=RigKinematics.points(p,arbitrary);
        for(var b:p.skeleton())near(actual.get(b.name()).origin().getTranslation(new Vector3f()),detached.get(b.name()),label+" backend FK "+b.name());
        var base=capture(f,RigRetarget.forward(p,KimodoRigEditor.calibrationPose("stand",0)));var baseWorld=new HashMap<String,Quaternionf>();for(var b:p.skeleton())baseWorld.put(b.name(),world(base,b.name(),cubic));
        // A real Star renderer is the independent source of expected global rotational deltas.
        var star=new Model(null);var groups=new HashMap<String,ModelGroup>();MotionClip.baseline().forEach((n,b)->{var g=new ModelGroup(n);g.initial.translate.set(b.origin());g.initial.rotate.set(b.rotate());groups.put(n,g);});MotionClip.baseline().forEach((n,b)->{if(b.parent()==null)star.topGroups.add(groups.get(n));else groups.get(b.parent()).children.add(groups.get(n));});star.initialize();
        var source=new Fixture(new ModelInstance("probe-star",star,null,null),null);var starRest=capture(source,Map.of());var facing=new Quaternionf().rotateY((float)Math.toRadians(p.facingDegrees()));
        for(int k=0;k<canonical.frames().size();k+=Math.max(1,canonical.frames().size()/5)) {
            var frame=canonical.frames().get(k);var context=Map.of("rig.anchor",value(new Quaternionf().rotateY(.43F),new Vector3f()));
            var target=RigRetarget.forward(p,frame.bones(),context);var posed=new HashMap<>(context);posed.putAll(target);var matrices=capture(f,posed);var sourceMatrices=capture(source,frame.bones());
            for(String role:MotionClip.BONES){String bone=p.last(role);var delta=world(sourceMatrices,role,true).mul(world(starRest,role,true).invert());delta=new Quaternionf(facing).mul(delta).mul(new Quaternionf(facing).invert());var got=world(matrices,bone,cubic).mul(new Quaternionf(baseWorld.get(bone)).invert());check(Math.abs(got.dot(delta))>1-2e-5,label+" actual rotation relative to calibrated pose "+role);}
            var zero=new HashMap<>(posed);var root=target.get(p.root());zero.put(p.root(),value(new Quaternionf(root.q()[0],root.q()[1],root.q()[2],root.q()[3]),new Vector3f()));var zeroMatrices=capture(f,zero);
            var raw=frame.bones().get("Move_X").t();var expected=new Vector3f(-raw[0],raw[1],raw[2]).mul(p.pixelsPerUnit()/16F);facing.transform(expected);expected.y+=p.ground();if(cubic)expected.div(16);else new Quaternionf().rotateY((float)Math.PI).transform(expected);
            near(matrices.get(p.root()).origin().getTranslation(new Vector3f()).sub(zeroMatrices.get(p.root()).origin().getTranslation(new Vector3f())),expected,label+" actual root displacement");
            var placement=new Matrix4f().translation(3,4,-2).rotateY(.31F).scale(1.7F);var origin=new Matrix4f(placement).mul(matrices.get(p.root()).origin());
            var basis=KimodoRootNodes.channelBasis(origin,label,root.t()[0],root.t()[2]);
            var edited=new HashMap<>(posed);var t=new Vector3f(root.t()).add(.47F,0,-.83F);edited.put(p.root(),new MotionClip.Value(root.q(),new float[]{t.x,t.y,t.z}));var moved=capture(f,edited);
            near(KimodoRootNodes.world(basis,t.x,t.z),placement.transformPosition(moved.get(p.root()).origin().getTranslation(new Vector3f())),label+" gizmo root basis");
        }
        var context=Map.of("rig.anchor",value(new Quaternionf().rotateY(.43F),new Vector3f()));
        var placement=new Matrix4f().translation(3,4,-2).rotateY(.31F).scale(1.7F);
        var path=ScenePathTool.customFrame(placement,p,context);
        for(var point:List.of(new Vector3f(),new Vector3f(1.2F,0,-.7F),new Vector3f(-.4F,0,2.1F))) {
            var semantic=new HashMap<>(KimodoRigEditor.calibrationPose("stand",0));
            semantic.put("Move_X",value(new Quaternionf(),new Vector3f(12*point.x,0,-12*point.z)));
            var pose=new HashMap<>(context);pose.putAll(RigRetarget.forward(p,semantic,context));
            var root=capture(f,pose).get(p.root()).origin().getTranslation(new Vector3f());
            near(path.transformPosition(new Vector3f(point)),placement.transformPosition(root),label+" custom scene path actual root");
        }
    }
    static void integration(Fixture f,MotionClip canonical) throws Exception {
        var p=f.profile;var film=new Film();film.setId("rig-probe-"+p.backend());var replay=film.replays.addReplay();var access=(KimodoReplayAccess)replay;
        var form=new ModelForm();form.model.set(p.model());form.boneTracks.set(true);replay.form.set(form);
        var sourceMenu=new UIDashboard();sourceMenu.orbitUI.setControl(false);var sourcePanel=new UIFilmPanel(sourceMenu);var sourceData=UIDataDashboardPanel.class.getDeclaredField("data");sourceData.setAccessible(true);sourceData.set(sourcePanel,film);sourcePanel.replayEditor.setFilm(film);sourcePanel.replayEditor.setReplay(replay);var sourceControls=new KimodoControls(sourcePanel,()->replay);
        for(var b:p.skeleton()){var curve=LocalProtectionChecks.curve(0);for(var key:curve.getKeyframes())if(!b.name().equals(p.root()))key.getValue().translate.zero();replay.properties.put(TrackId.bone("",b.name()),curve);}
        var originalProperties=replay.properties.toData().copy();capture(f,Map.of("rig.anchor",value(new Quaternionf().rotateX(.31F),new Vector3f())));var before=f.instance.model.createPose().toData().copy();
        var driven=form.bones.getOrCreate(p.root());driven.ikTarget.set(p.root());driven.ik.get().enabled=true;driven.physicsEnd.set(p.root());driven.physics.get().enabled=true;driven.constraints.get().limitX=true;
        var drivenForm=form.toData().copy();var originalForm=drivenForm.copy();
        var samples=MotionContinuation.sampleTarget(form,replay.properties,new float[]{7.33F});MotionContinuation.sampleReplay(replay,new float[]{7.33F});
        check(form.toData().equals(drivenForm),"FK sampling accepts configured IK, physics and rotation limits without changing the form");
        check(before.equals(f.instance.model.createPose().toData()),p.backend()+" detached capture leaves live model unchanged");check(originalForm.equals(form.toData())&&originalProperties.equals(replay.properties.toData()),"capture leaves source unchanged");
        KimodoRootNodes.insert(replay,7.33F);KimodoRootNodes.move(replay,7.33F,1.7,-2.9);
        var timeline=new KimodoTimelineModel();var strip=new KimodoTimelineModel.PromptStrip(0,40,"walk");timeline.add(strip);timeline.select(0,false);access.kimodo$timeline(timeline);
        var request=KimodoNativeResult.capture(timeline,replay,film.getId(),replay.getId(),MotionRange.hash(replay,0,40),List.of(7.33F));
        var target=RigProfiles.targetSource(replay,request.bind(canonical,"probe"),0);
        for(String bone:p.targetBones()){var want=MotionWriter.pose(samples.get(0).get(bone));if(bone.equals(p.root())){want.translate.x=1.7F;want.translate.z=-2.9F;}same(MotionWriter.pose(MotionClipSampler.sample(target,7.33F).bones().get(bone)),want,"exact fractional authored target "+bone);}
        strip=strip.withMotion(KimodoStoredMotion.encode(target),"saved");
        var freeze=LimbFreeze.empty(40).selection(5.25,34.75,2,40).captureReference(replay,strip,film.getId(),true).selection(2.5,12.1,2,40).capture(replay,strip,film.getId(),List.of(LimbFreeze.Group.LEFT_ARM),false).selection(5.25,34.75,2,40);
        check(freeze.locks().stream().anyMatch(l->l.curves().containsKey("arm.twist")),"helper included in arm freeze");
        timeline=new KimodoTimelineModel();timeline.add(strip.withFreeze(freeze));access.kimodo$timeline(timeline);freeze.verify(replay,strip,film.getId());
        inference(f,film,replay,strip.withFreeze(freeze),request);
        var history=new UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();mchorse.bbs_mod.data.types.BaseType[] undoBefore={null};replay.preCallback((v,flags)->undoBefore[0]=replay.toData().copy());replay.postCallback((v,flags)->history.pushUndo(new ValueChangeUndo(replay.getPath(),undoBefore[0],replay.toData().copy()).noMerging()));
        var original=replay.properties.toData().copy();var ignored=replay.properties.get(TrackId.bone("","ornament")).toData().copy();
        var prepared=MotionWriter.prepare(replay.properties,target,0,BakeSettings.ORIGINAL,ImportSettings.EMPTY,form);freeze.protect(prepared,strip);KimodoNativeResult.commit(replay,replay.properties,access.kimodo$timelineData(),prepared,timeline);
        check(history.getTotalUndos()==1,"dynamic write single undo");freeze.verify(replay,strip,film.getId());check(ignored.equals(replay.properties.get(TrackId.bone("","ornament")).toData()),"ignored curve retained");
        check(history.undo(film)&&original.equals(replay.properties.toData()),"dynamic native undo");check(history.redo(film),"dynamic native redo");freeze.verify(replay,strip,film.getId());
        var bytes=new java.io.ByteArrayOutputStream();mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes,film.toData());var loaded=new Film();loaded.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(new java.io.ByteArrayInputStream(bytes.toByteArray())).asMap());
        var saved=loaded.replays.getList().get(0);var savedStrip=((KimodoReplayAccess)saved).kimodo$timeline().strips().get(0);check(savedStrip.freeze().equals(freeze),"binary film freeze roundtrip");var reloaded=MotionClip.parse(savedStrip.motionJson());check(reloaded.profile().hash().equals(p.hash()),"binary film motion profile roundtrip");
        for(float tick:new float[]{2.5F,4.75F,7.33F,12.1F})for(String bone:p.groupBones(LimbFreeze.Group.LEFT_ARM.bones))same(savedStrip.freeze().frozen(bone,tick),(PoseTransform)saved.properties.get(TrackId.bone("",bone)).interpolate(tick),"reloaded frozen curve "+bone);
        var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);var data=UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,loaded);panel.replayEditor.setFilm(loaded);panel.replayEditor.setReplay(saved);
        var savedForm=(ModelForm)saved.form.get();var entity=new StubEntity();entity.setForm(savedForm);var controller=new FilmEditorController(loaded,panel.getController());controller.getEntities().put(saved.getId(),entity);var context=FilmControllerContext.instance;var previous=context.entities;var prevReplay=context.replay;
        try{KimodoMainPreview.register();KimodoMainPreview.syncStored(controller,t->7.33F);context.entities=controller.getEntities();context.replay=saved;f.instance.model.resetPose();FormPoseEvents.MODEL_POSE.invoker().apply(savedForm,entity,f.instance,0,new Matrix4f(),FormPoseEvents.Pass.RENDER);var pose=f.instance.model.createPose();
            for(String bone:p.groupBones(LimbFreeze.Group.LEFT_ARM.bones)){var actual=pose.getOrCreate(bone);if(p.backend().equals("cubic")){var g=((Model)f.instance.model).getGroup(bone);check(Math.abs(g.orient.normalize().dot(mchorse.bbs_mod.utils.joml.Matrices.toLocalRotationZYXDegrees(g.initial.rotate).normalize().mul(freeze.frozen(bone,7.33F).createRotation())))>1-1e-5,"Cubic preview frozen actual channel");}else same(actual,freeze.frozen(bone,7.33F),"BOBJ preview frozen actual channel");}
        }finally{FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);context.entities=previous;context.replay=prevReplay;replay.resetCallbacks();}
        java.lang.ref.Reference.reachabilityFence(sourceControls);
        var editor=new KimodoRigEditor(p.model());
        var unitField=KimodoRigEditor.class.getDeclaredField("unit");unitField.setAccessible(true);
        ((mchorse.bbs_mod.ui.framework.elements.input.UITrackpad)unitField.get(editor)).setValue(31.25);
        var pickedField=KimodoRigEditor.class.getDeclaredField("picked");pickedField.setAccessible(true);pickedField.set(editor,"ornament");
        var helperMethod=KimodoRigEditor.class.getDeclaredMethod("setHelper",String.class);helperMethod.setAccessible(true);helperMethod.invoke(editor,"keep");
        var draftField=KimodoRigEditor.class.getDeclaredField("draft");draftField.setAccessible(true);
        check(((RigProfile)draftField.get(editor)).pixelsPerUnit()==31.25F,"helper action preserves unapplied calibration");
        check(RigProfiles.read(p.model()).hash().equals(p.hash()),"detached editor does not save draft implicitly");
        editor.onRemove(null);var viewport=KimodoRigEditor.class.getDeclaredField("viewport");viewport.setAccessible(true);check(((mchorse.bbs_mod.ui.model_editor.UIModelEditorRenderer)viewport.get(editor)).form!=null,"editor can reopen after removal");
        if(f.instance.model instanceof Model model){var group=model.getGroup(p.root());group.initial.translate.x+=1;try{RigProfiles.validateClip(form,target);throw new AssertionError("changed skeleton accepted");}catch(IllegalArgumentException expected){checks++;}finally{group.initial.translate.x-=1;}}
    }
    static void inference(Fixture f,Film film,Replay replay,KimodoTimelineModel.PromptStrip strip,KimodoNativeResult captured) throws Exception {
        var nativeRequest=NativeGenerationConditions.capture(replay,0,40,MotionRange.hash(replay,0,40),true,true);
        nativeRequest.add("local_protection",LimbFreeze.request(replay,List.of(strip),film.getId()));
        for (var frame : nativeRequest.getAsJsonObject("local_protection").getAsJsonArray("reference")) {
            check(frame.getAsJsonObject().getAsJsonObject("bones").keySet().equals(MotionClip.BONES),
                "local protection only uses canonical channels");
        }
        var joints = nativeRequest.getAsJsonArray("samples").get(0).getAsJsonObject().getAsJsonObject("soma");
        check(joints!=null && joints.keySet().containsAll(Set.of("LeftHand","RightHand","LeftFoot","RightFoot")),
            "native pose retains hands and feet");
        check(strip.freeze().frozen("rig.left_arm_end",7.33F)!=null,"arm lock includes hand");
        var identity=new com.google.gson.JsonObject();identity.addProperty("film_id",film.getId());identity.addProperty("actor_id",replay.getId());var ids=new com.google.gson.JsonArray();ids.add(strip.id());identity.add("strip_ids",ids);identity.addProperty("root_sha256",CandidateBatch.rootHash(((KimodoReplayAccess)replay).kimodo$root().toData()));nativeRequest.add("identity",identity);
        var payload=new com.google.gson.JsonObject();payload.addProperty("prompt","A person turns their torso and steps sideways.");payload.addProperty("duration",2);payload.addProperty("seed",44);payload.addProperty("steps",10);payload.add("native_conditions",nativeRequest);
        var options=com.google.gson.JsonParser.parseString("{\"schema\":\"bbs-kimodo-generation-options/1\",\"num_samples\":2,\"cfg\":true,\"text_weight\":2,\"constraint_weight\":2,\"transition_frames\":5,\"postprocess\":true,\"root_margin\":0.04}");payload.add("generation_options",options);
        var directory=net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("kimodo-rig-probe");java.nio.file.Files.createDirectories(directory);java.nio.file.Files.writeString(directory.resolve(f.profile.backend()+".request.json"),new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(payload));java.nio.file.Files.writeString(directory.resolve(f.profile.backend()+".profile.json"),f.profile.toJson().toString());
        String input=System.getProperty("kimodo.test.rigInference","");if(input.isBlank())return;
        var paths=com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(java.nio.file.Path.of(input))).getAsJsonObject().getAsJsonArray(f.profile.backend());check(paths!=null&&paths.size()==2,"real inference has two candidates per backend");
        for(var path:paths) {
            var canonical=MotionClip.read(java.nio.file.Path.of(path.getAsString()));var target=RigProfiles.targetSource(replay,captured.bind(canonical,"rig-inference"),0);
            check(target.profile().hash().equals(f.profile.hash()),"real inference target profile");check(target.frames().get(target.frames().size()-1).tick()==40,"real inference duration");
            var copy=new Film();copy.fromData(film.toData().copy());copy.setId(film.getId());var actor=copy.replays.getList().get(0);var form=(ModelForm)actor.form.get();var unchanged=actor.properties.get(TrackId.bone("","ornament")).toData().copy();
            var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);var data=UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,copy);panel.replayEditor.setFilm(copy);panel.replayEditor.setReplay(actor);var controls=new KimodoControls(panel,()->actor);
            var prepared=MotionWriter.prepare(actor.properties,target,0,BakeSettings.ORIGINAL,ImportSettings.EMPTY,form);strip.freeze().protect(prepared,strip);var timeline=((KimodoReplayAccess)actor).kimodo$timeline();KimodoNativeResult.commit(actor,actor.properties,((KimodoReplayAccess)actor).kimodo$timelineData(),prepared,timeline);strip.freeze().verify(actor,strip,copy.getId());
            java.lang.ref.Reference.reachabilityFence(controls);
            check(unchanged.equals(actor.properties.get(TrackId.bone("","ornament")).toData()),"real inference leaves ignored track intact");
            for(float tick:new float[]{2.5F,4.75F,7.33F,12.1F})for(String bone:f.profile.groupBones(LimbFreeze.Group.LEFT_ARM.bones))same(strip.freeze().frozen(bone,tick),(PoseTransform)actor.properties.get(TrackId.bone("",bone)).interpolate(tick),"real inference target frozen curve");
            var stored = MotionClip.parse(KimodoStoredMotion.unpack(KimodoControls.storeStripMotion(target,strip,0)));
            check(stored.profile().hash().equals(f.profile.hash()),"real inference stored target roundtrip");
            for (var frame : stored.frames()) {
                for (String bone : stored.bones()) {
                    var expected = strip.freeze().frozen(bone,frame.tick());
                    if (expected==null) continue;
                    var actual = MotionWriter.pose(frame.bones().get(bone));
                    same(actual,expected,"stored frozen channel "+bone);
                    near(actual.scale,expected.scale,"stored frozen scale "+bone);
                }
            }
        }
    }
    static java.lang.reflect.Field field(String name) throws Exception {var f=KimodoRigEditor.class.getDeclaredField(name);f.setAccessible(true);return f;}
    static void partialMappings(Fixture f,MotionClip canonical) throws Exception {
        var p=f.profile.withMapping("torso_lower",List.of()).withMapping("left_elbow",List.of()).withMapping("right_knee",List.of());
        RigProfiles.save(p);
        try {
            var film=new Film();film.setId("partial-rig-"+p.backend());var replay=film.replays.addReplay();
            var form=new ModelForm();form.model.set(p.model());form.boneTracks.set(true);replay.form.set(form);
            check(RigProfiles.resolve(form).equals(p),"partial saved rig resolves without twelve-role requirement");
            for(var b:p.skeleton())replay.properties.put(TrackId.bone("",b.name()),LocalProtectionChecks.curve(0));
            var untouched=replay.properties.get(TrackId.bone("","rig.left_elbow")).toData().copy();
            var timeline=new KimodoTimelineModel();var strip=new KimodoTimelineModel.PromptStrip(0,40,"walk");timeline.add(strip);timeline.select(0,false);((KimodoReplayAccess)replay).kimodo$timeline(timeline);
            var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);var data=UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,film);panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(replay);var controls=new KimodoControls(panel,()->replay);
            var conditions=NativeGenerationConditions.capture(replay,0,40,MotionRange.hash(replay,0,40),true,true);
            check(conditions.getAsJsonArray("samples").get(0).getAsJsonObject().getAsJsonObject("bones").size()==12,"partial rig captures complete canonical conditions");
            var freeze=LimbFreeze.empty(40).captureReference(replay,strip,film.getId(),true).selection(5,15,2,40).capture(replay,strip,film.getId(),List.of(LimbFreeze.Group.LEFT_ARM),true).selection(2,38,2,40);
            var windows=freeze.request(replay,strip).getAsJsonObject("windows");
            check(windows.getAsJsonArray("left_arm").size()==2,"configured arm remains frozen in protected interval");
            check(windows.getAsJsonArray("left_elbow").size()==1&&windows.getAsJsonArray("left_elbow").get(0).getAsJsonArray().get(0).getAsDouble()==2,"missing elbow remains editable for canonical inference");
            check(LimbFreeze.parse(freeze.json()).equals(freeze),"partial freeze JSON roundtrip");
            var target=RigProfiles.targetSource(replay,KimodoStoredMotion.fit(canonical,40),0);
            check(target.bones().equals(p.targetBones()),"partial retarget only writes configured target bones");
            var prepared=MotionWriter.prepare(replay.properties,target,0,BakeSettings.ORIGINAL,ImportSettings.EMPTY,form);freeze.protect(prepared,strip);
            timeline=new KimodoTimelineModel();timeline.add(strip.withMotion(KimodoStoredMotion.encode(target),"partial").withFreeze(freeze));
            KimodoNativeResult.commit(replay,replay.properties,((KimodoReplayAccess)replay).kimodo$timelineData(),prepared,timeline);
            check(untouched.equals(replay.properties.get(TrackId.bone("","rig.left_elbow")).toData()),"unmapped authored track survives application");
            freeze.verify(replay,strip,film.getId());check(true,"partial frozen tracks survive generation application");
            var saved=new Film();saved.fromData(film.toData().copy());var savedStrip=((KimodoReplayAccess)saved.replays.getList().get(0)).kimodo$timeline().strips().get(0);
            check(MotionClip.parse(savedStrip.motionJson()).profile().equals(p),"partial film motion/profile reload");
            java.lang.ref.Reference.reachabilityFence(controls);
        }finally{RigProfiles.save(f.profile);}
    }
    static Object command(KimodoRigEditor editor,String name,Class<?> type,Object value) throws Exception {var m=KimodoRigEditor.class.getDeclaredMethod(name,type);m.setAccessible(true);return m.invoke(editor,value);}
    static void editor(Fixture f) throws Exception {
        var original=f.instance.model.createPose().toData().copy();var editor=new KimodoRigEditor(f.profile.model());
        var draft=field("draft");check(((RigProfile)draft.get(editor)).hash().equals(f.profile.hash()),"editor restores saved calibration");
        var changed=f.profile.helper("ornament","keep");command(editor,"change",RigProfile.class,changed);
        check(draft.get(editor).equals(changed),"editor changes helper strategy");command(editor,"history",boolean.class,false);
        check(draft.get(editor).equals(f.profile),"editor undo");command(editor,"history",boolean.class,true);check(draft.get(editor).equals(changed),"editor redo");
        command(editor,"change",RigProfile.class,changed.helper("ornament",null));check(!((RigProfile)draft.get(editor)).helpers().containsKey("ornament"),"editor clears helper policy");
        field("role").set(editor,"left_arm");var mirror=KimodoRigEditor.class.getDeclaredMethod("mirror");mirror.setAccessible(true);mirror.invoke(editor);
        check(((RigProfile)draft.get(editor)).last("right_arm").equals("rig.right_arm"),"editor mirror by matching name");
        var reference=(KimodoReferenceSkeleton)field("reference").get(editor);reference.area.set(0,0,400,700);
        check(!reference.visibleRoles().contains("soma:LeftHandIndex1")&&reference.visibleRoles().contains("head"),"reference defaults to main nodes");
        reference.details=true;check(reference.visibleRoles().size()==77,"all SOMA joints available when details enabled");reference.details=false;
        var projection=KimodoReferenceSkeleton.class.getDeclaredMethod("project");projection.setAccessible(true);projection.invoke(reference);
        var projected=KimodoReferenceSkeleton.class.getDeclaredField("projected");projected.setAccessible(true);
        var head=((Map<String,Vector3f>)projected.get(reference)).get("head");
        var ui=new mchorse.bbs_mod.ui.framework.UIContext(new UIDashboard());ui.mouseX=Math.round(head.x);ui.mouseY=Math.round(head.y);ui.mouseButton=0;
        check(reference.subMouseClicked(ui)&&reference.subMouseReleased(ui)&&field("role").get(editor).equals("head"),"click actual reference node selects semantic role");
        check((boolean)field("quickAssign").get(editor),"reference click arms quick mapping");
        command(editor,"pick",String.class,"rig.head");
        check(((RigProfile)draft.get(editor)).last("head").equals("rig.head")&&!(boolean)field("quickAssign").get(editor),"target pick completes mapping and disarms");
        mappingEditor(editor);
        referenceCamera(reference,ui);
        editor.xy(0,0).w(1200).h(800);editor.resize();
        var treeSplit=(mchorse.bbs_mod.ui.framework.elements.utils.UISplitter)field("treeSplit").get(editor);
        var rightSplit=(mchorse.bbs_mod.ui.framework.elements.utils.UISplitter)field("rightSplit").get(editor);
        var refSplit=(mchorse.bbs_mod.ui.framework.elements.utils.UISplitter)field("referenceSplit").get(editor);
        treeSplit.setValue(.22F);rightSplit.setValue(.36F);refSplit.setValue(.61F);
        var treePane=(mchorse.bbs_mod.ui.framework.elements.UIElement)field("treePane").get(editor);
        var targetPane=(mchorse.bbs_mod.ui.framework.elements.UIElement)field("targetPane").get(editor);
        var refPane=(mchorse.bbs_mod.ui.framework.elements.UIElement)field("referencePane").get(editor);
        check(Math.abs(treePane.area.w-254)<=1&&targetPane.area.ex()<refPane.area.x,"splitters change adjacent pane sizes without overlap; tree="+treePane.area+" target="+targetPane.area+" ref="+refPane.area);
        var reopened=new KimodoRigEditor(null);check(((mchorse.bbs_mod.ui.framework.elements.utils.UISplitter)field("treeSplit").get(reopened)).getValue()==.22F,"pane width remembered by BBS settings");
        int previous=targetPane.area.w;field("showReference").set(editor,false);editor.resize();check(targetPane.area.w>previous,"hidden reference releases width to model");
        field("showReference").set(editor,true);editor.resize();check(targetPane.area.w==previous,"reference toggle restores chosen split");
        treeSplit.setValue(1);rightSplit.setValue(1);refSplit.setValue(1);editor.w(800).h(600);editor.resize();
        check(treePane.area.ex()<targetPane.area.x&&targetPane.area.w>0&&refPane.area.w>0,"split limits retain both viewports after window resize");
        treeSplit.reset();rightSplit.reset();refSplit.reset();
        var viewport=(mchorse.bbs_mod.ui.model_editor.UIModelEditorRenderer)field("viewport").get(editor);
        var nodes=(KimodoRigNodes)field("targetNodes").get(editor);var a=viewport.area;
        nodes.begin(a.x,a.y,a.w,a.h);nodes.add("rig.head",new Vector3f(0,0,-2),new Matrix4f(),new Matrix4f().perspective((float)Math.PI/2,1,.1F,100));
        ui.mouseX=a.mx();ui.mouseY=a.my();ui.mouseButton=0;
        check(viewport.subMouseClicked(ui)&&field("picked").get(editor).equals("rig.head"),"target node click selects real bone");
        field("role").set(editor,"head");
        field("quickAssign").set(editor,true);
        check(viewport.subMouseClicked(ui)&&!(boolean)field("quickAssign").get(editor),"target node click completes quick assignment");
        check(editor.visibleTargetBones().contains("rig.head")&&!editor.visibleTargetBones().contains("arm.twist"),"default target skeleton excludes auxiliary nodes");
        command(editor,"clearMapping",boolean.class,true);check(nodes.backToFront().isEmpty(),"mapping edits invalidate projected hit cache");
        check(editor.visibleTargetBones().contains("rig.head"),"cleared mapping still exposes target joints");
        command(editor,"change",RigProfile.class,f.profile);
        var animate=KimodoRigEditor.class.getDeclaredMethod("animate");animate.setAccessible(true);
        for(String mode:List.of("stand","raise","knee","turn","walk")) {field("test").set(editor,mode);animate.invoke(editor);var preview=(ModelForm)field("preview").get(editor);check(!preview.pose.get().isEmpty(),"editor non-AI pose "+mode);}
        check(original.equals(f.instance.model.createPose().toData()),"editor commands leave source model unchanged");
        editor.onRemove(null);var preview=(ModelForm)field("preview").get(editor);check(preview.pose.get().isEmpty(),"editor removal clears runtime calibration pose");
        check(((mchorse.bbs_mod.ui.model_editor.UIModelEditorRenderer)field("viewport").get(editor)).form==preview,"editor retains form on reopening");
    }
    static void mappingEditor(KimodoRigEditor editor) throws Exception {
        var draft=field("draft");var before=(RigProfile)draft.get(editor);String originalRole=(String)field("role").get(editor);
        String savedHash=RigProfiles.read(before.model()).hash();
        field("role").set(editor,"head");field("quickAssign").set(editor,true);
        field("message").set(editor,"映射骨骼缺失或重复: rig.head");
        command(editor,"clearMapping",boolean.class,false);
        var cleared=(RigProfile)draft.get(editor);
        check(!cleared.mapping().containsKey("head")&&cleared.mapping().size()==before.mapping().size()-1,"clear current mapping succeeds on draft");
        check(!(boolean)field("quickAssign").get(editor),"clear cancels pending quick assignment");
        check(((mchorse.bbs_mod.ui.framework.elements.input.text.UITextbox)field("chain").get(editor)).getText().isEmpty(),"clear empties visible chain");
        check(((String)field("message").get(editor)).startsWith("已清空"),"clear replaces stale validation error");
        command(editor,"pick",String.class,"rig.head");
        check(!((RigProfile)draft.get(editor)).mapping().containsKey("head"),"picking after clear does not silently restore mapping");
        command(editor,"history",boolean.class,false);check(draft.get(editor).equals(before),"undo restores cleared mapping");
        command(editor,"history",boolean.class,true);check(draft.get(editor).equals(cleared),"redo clears mapping again");
        command(editor,"change",RigProfile.class,before);
        field("role").set(editor,"soma:LeftShoulder");field("picked").set(editor,"rig.left_arm");
        command(editor,"assignBone",boolean.class,false);
        check(!((RigProfile)draft.get(editor)).mapping().containsKey("left_arm")&&"rig.left_arm".equals(((RigProfile)draft.get(editor)).last("soma:LeftShoulder")),"explicit assignment moves occupied bone atomically");
        check(((String)field("message").get(editor)).contains("已从"),"assignment reports former owner");
        command(editor,"history",boolean.class,false);check(draft.get(editor).equals(before),"ownership transfer has one undo");
        field("role").set(editor,"left_arm");field("picked").set(editor,"rig.left_arm");
        command(editor,"assignBone",boolean.class,true);check(draft.get(editor).equals(before),"append same bone is idempotent");
        field("role").set(editor,"head");
        var text=(mchorse.bbs_mod.ui.framework.elements.input.text.UITextbox)field("chain").get(editor);text.setText("");
        var apply=KimodoRigEditor.class.getDeclaredMethod("applyChain");apply.setAccessible(true);apply.invoke(editor);
        check(!((RigProfile)draft.get(editor)).mapping().containsKey("head"),"empty chain text applies as clear");
        command(editor,"clearMapping",boolean.class,true);check(((RigProfile)draft.get(editor)).mapping().isEmpty(),"clear all works even on incomplete draft");
        command(editor,"change",RigProfile.class,before);field("role").set(editor,originalRole);
        check(RigProfiles.read(before.model()).hash().equals(savedHash),"mapping edits do not overwrite saved profile");
    }
    static Object referenceField(KimodoReferenceSkeleton reference,String name) throws Exception {var f=KimodoReferenceSkeleton.class.getDeclaredField(name);f.setAccessible(true);return f.get(reference);}
    static void referenceCamera(KimodoReferenceSkeleton ref,mchorse.bbs_mod.ui.framework.UIContext ui) throws Exception {
        var project=KimodoReferenceSkeleton.class.getDeclaredMethod("project");project.setAccessible(true);project.invoke(ref);
        float scale=(float)referenceField(ref,"scale"),oldYaw=(float)referenceField(ref,"yaw"),oldPitch=(float)referenceField(ref,"pitch");
        ui.mouseButton=0;ref.subMouseClicked(ui);ui.mouseX+=30;ui.mouseY+=12;ref.updateDrag(ui);ref.subMouseReleased(ui);project.invoke(ref);
        float yaw=(float)referenceField(ref,"yaw"),pitch=(float)referenceField(ref,"pitch");
        check(yaw>oldYaw&&pitch>oldPitch,"left drag uses BBS editor rotation signs");
        check((float)referenceField(ref,"scale")==scale,"orbit never changes fitted scale");
        var camera=new mchorse.bbs_mod.camera.Camera();camera.rotation.set(pitch,yaw,0);camera.updateView();
        var point=new Vector3f(RigSemantics.REST.get(RigSemantics.source("head"))).sub((Vector3f)referenceField(ref,"center"));
        // Same full model-to-view transform as ModelFormRenderer, including its 180 degree turn.
        new Matrix4f(camera.view).rotateY((float)Math.PI).transformPosition(point);
        var head=((Map<String,Vector3f>)referenceField(ref,"projected")).get("head");
        near(new Vector3f((head.x-ref.area.mx())/scale,-(head.y-ref.area.my()-6)/scale,head.z),point,"reference projects with actual BBS camera matrix");
        ui.mouseButton=2;ref.subMouseClicked(ui);ui.mouseX+=24;ui.mouseY-=18;ref.updateDrag(ui);ref.subMouseReleased(ui);
        check((float)referenceField(ref,"panX")==24&&(float)referenceField(ref,"panY")==-18,"middle drag pans in screen space");
        check((float)referenceField(ref,"yaw")==yaw,"middle pan does not rotate");
        check(!ref.subMouseClicked(rightButton(ui)),"right button does not start reference rotation");
        ref.resetView();
        var clicks=new ArrayList<String>();var selectable=new KimodoReferenceSkeleton(clicks::add,()->"head",Set::of);selectable.area.set(0,0,400,700);project.invoke(selectable);
        head=((Map<String,Vector3f>)referenceField(selectable,"projected")).get("head");ui.mouseButton=0;ui.mouseX=Math.round(head.x);ui.mouseY=Math.round(head.y);
        selectable.subMouseClicked(ui);ui.mouseX+=20;selectable.updateDrag(ui);selectable.subMouseReleased(ui);
        check(clicks.isEmpty(),"drag starting on a node never selects/maps it");
    }
    static mchorse.bbs_mod.ui.framework.UIContext rightButton(mchorse.bbs_mod.ui.framework.UIContext ui){ui.mouseButton=1;return ui;}
    static void candidates(Fixture f,MotionClip canonical) throws Exception {
        var p=f.profile;var first=RigProfiles.retarget(p,canonical);
        var frames=first.frames().stream().map(frame->{var bones=new HashMap<>(frame.bones());var root=bones.get(p.root());var t=root.t().clone();t[0]+=3.2F;bones.put(p.root(),new MotionClip.Value(root.q(),t));return new MotionClip.Frame(frame.tick(),Map.copyOf(bones));}).toList();
        var second=new MotionClip(first.bind(),frames,first.source(),first.sourceHash(),first.continuation(),first.editRange(),first.fullBodyKeyTicks(),p);
        var film=new Film();film.setId("dynamic-candidates-"+p.backend());var replay=film.replays.addReplay();var access=(KimodoReplayAccess)replay;var form=new ModelForm();form.model.set(p.model());form.boneTracks.set(true);replay.form.set(form);
        var options=new GenerationOptions(2,true,2,2,5,false,.04,42,10);double end=first.frames().get(first.frames().size()-1).tick();
        var strip=new KimodoTimelineModel.PromptStrip(0,end,"walk").withOptions(options).withMotion(KimodoStoredMotion.encode(first),"old");
        var batch=new CandidateBatch("c".repeat(32),p.hash(),"a".repeat(64),"b".repeat(64),strip.id(),film.getId(),replay.getId(),0,end,options,List.of(new CandidateBatch.Candidate("candidate-01",42,KimodoStoredMotion.encode(first),""),new CandidateBatch.Candidate("candidate-02",43,KimodoStoredMotion.encode(second),"")),1);
        strip=strip.withPending(batch);var timeline=new KimodoTimelineModel();timeline.add(strip);access.kimodo$timeline(timeline);
        var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);var data=UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,film);panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(replay);
        var entity=new StubEntity();entity.setForm(form);var controller=new FilmEditorController(film,panel.getController());controller.getEntities().put(replay.getId(),entity);
        var context=FilmControllerContext.instance;var previous=context.entities;var prevReplay=context.replay;var authored=replay.properties.toData().copy();var roots=access.kimodo$root().toData().copy();
        try {
            float tick=(float)end*.37F;KimodoMainPreview.syncStored(controller,t->tick);context.entities=controller.getEntities();context.replay=replay;
            var expected=capture(f,MotionClipSampler.sample(second,tick).bones());KimodoMainPreview.previewCandidate(replay,strip,second);f.instance.model.resetPose();FormPoseEvents.MODEL_POSE.invoker().apply(form,entity,f.instance,0,new Matrix4f(),FormPoseEvents.Pass.RENDER);
            var actual=new MatrixCache();f.instance.captureMatrices(actual);for(String b:p.targetBones())near(actual.get(b).origin().getTranslation(new Vector3f()),expected.get(b).origin().getTranslation(new Vector3f()),"dynamic candidate actual matrix "+b);
            check(access.kimodo$timeline().strips().get(0).motionJson().equals(strip.motionJson()),"dynamic preview retains adoption");KimodoMainPreview.closeCandidate(replay);
            var expectedOld=capture(f,MotionClipSampler.sample(first,tick).bones());f.instance.model.resetPose();FormPoseEvents.MODEL_POSE.invoker().apply(form,entity,f.instance,0,new Matrix4f(),FormPoseEvents.Pass.RENDER);actual=new MatrixCache();f.instance.captureMatrices(actual);near(actual.get(p.root()).origin().getTranslation(new Vector3f()),expectedOld.get(p.root()).origin().getTranslation(new Vector3f()),"dynamic cancel restores adopted root");
            var history=new UndoManager<mchorse.bbs_mod.settings.values.core.ValueGroup>();mchorse.bbs_mod.data.types.BaseType[] before={null};replay.preCallback((v,flags)->before[0]=replay.toData().copy());replay.postCallback((v,flags)->history.pushUndo(new ValueChangeUndo(replay.getPath(),before[0],replay.toData().copy()).noMerging()));
            var pending=access.kimodo$timelineData().get();timeline.replaceStrips(List.of(strip.adoptCandidate()));access.kimodo$timeline(timeline);var adopted=access.kimodo$timelineData().get();
            check(history.getTotalUndos()==1,"dynamic adoption one undo");check(authored.equals(replay.properties.toData())&&roots.equals(access.kimodo$root().toData()),"dynamic adoption leaves authored tracks intact");check(history.undo(film)&&pending.equals(access.kimodo$timelineData().get()),"dynamic adoption undo");check(history.redo(film)&&adopted.equals(access.kimodo$timelineData().get()),"dynamic adoption redo");
            var bytes=new java.io.ByteArrayOutputStream();mchorse.bbs_mod.data.storage.DataStorage.writeToStream(bytes,film.toData());var loaded=new Film();loaded.fromData(mchorse.bbs_mod.data.storage.DataStorage.readFromStream(new java.io.ByteArrayInputStream(bytes.toByteArray())).asMap());var saved=((KimodoReplayAccess)loaded.replays.getList().get(0)).kimodo$timeline().strips().get(0);
            check(saved.pending().selected()==1&&saved.pending().profileHash().equals(p.hash()),"dynamic binary candidate selection/profile");check(MotionClip.parse(saved.motionJson()).profile().hash().equals(p.hash()),"dynamic adopted profile roundtrip");
        }finally{replay.resetCallbacks();KimodoMainPreview.closeCandidate(replay);FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller);context.entities=previous;context.replay=prevReplay;}
    }
    static void actorMatrices(Fixture f) throws Exception {
        var film=new Film();var replay=film.replays.addReplay();var form=new ModelForm();form.model.set(f.profile.model());form.boneTracks.set(true);replay.form.set(form);
        var values=new HashMap<>(RigRetarget.forward(f.profile,KimodoRigEditor.calibrationPose("stand",0)));values.put("rig.anchor",value(new Quaternionf().rotateY(.43F),new Vector3f()));values.forEach((b,v)->form.pose.get().transforms.put(b,MotionWriter.pose(v)));
        KimodoRootNodes.insert(replay,0);KimodoRootNodes.move(replay,0,1.7,-2.9);
        var menu=new UIDashboard();menu.orbitUI.setControl(false);var panel=new UIFilmPanel(menu);var data=UIDataDashboardPanel.class.getDeclaredField("data");data.setAccessible(true);data.set(panel,film);panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(replay);var controller=panel.getController();controller.editorController=new FilmEditorController(film,controller);var entity=new StubEntity();entity.setForm(form);controller.getEntities().put(replay.getId(),entity);
        var ambient=FilmControllerContext.instance;var beforeEntities=ambient.entities;var beforeEntity=ambient.entity;var beforeReplay=ambient.replay;
        try {
            KimodoMainPreview.syncStored(controller.editorController,t->0F);
            // This must work before a first draw has initialized the model animator.
            var basis=KimodoRootNodes.basis(controller,replay);var points=KimodoSkeletonTool.points(controller,replay);
            check(points.size()==f.profile.skeleton().size(),"dynamic actual skeleton has every joint");near(KimodoRootNodes.world(basis,1.7,-2.9),points.get(f.profile.root()),f.profile.backend()+" dotted root via actual FilmMatrices");
            check(ambient.entities==beforeEntities&&ambient.entity==beforeEntity&&ambient.replay==beforeReplay,"dynamic matrix context restored");
        }finally{FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller.editorController);ambient.entities=beforeEntities;ambient.entity=beforeEntity;ambient.replay=beforeReplay;}
    }
    static void restAlignment() {
        for(boolean cubic:new boolean[]{true,false}) {
            var positions=new HashMap<String,Vector3f>();MotionClip.baseline().forEach((n,b)->positions.put(n,new Vector3f(b.origin())));
            for(String side:List.of("left","right")){float x=side.equals("left")?-1:1;positions.get(side+"_elbow").set(positions.get(side+"_arm")).add(4*x,0,0);positions.get(side+"_arm_end").set(positions.get(side+"_elbow")).add(6*x,0,0);}
            if(!cubic)positions.values().forEach(v->v.mul(-1,1,-1).div(16));
            var remaining=new TreeSet<>(positions.keySet());var added=new HashSet<String>();var groups=new HashMap<String,ModelGroup>();var model=new Model(null);var armature=new BOBJArmature("alignment");
            while(!remaining.isEmpty())for(String n:List.copyOf(remaining)){var b=MotionClip.baseline().get(n);if(b.parent()!=null&&!added.contains(b.parent()))continue;
                if(cubic){var g=new ModelGroup(n);g.initial.translate.set(positions.get(n));groups.put(n,g);if(b.parent()==null)model.topGroups.add(g);else groups.get(b.parent()).children.add(g);}
                else armature.addBone(new BOBJBone(armature.orderedBones.size(),n,Objects.toString(b.parent(),""),new Matrix4f().translation(positions.get(n))));
                remaining.remove(n);added.add(n);
            }
            IModel actual;if(cubic){groups.get("torso").initial.rotate.y=17;groups.get("left_arm").initial.rotate.z=23;groups.get("right_arm").initial.rotate.z=-31;model.initialize();actual=model;}else{armature.initArmature();actual=new BOBJModel(armature,List.of(),false);}
            var p=RigModelAdapter.inspect("alignment-probe",actual);for(String role:MotionClip.BONES)p=p.withMapping(role,List.of(role));
            var fixture=new Fixture(new ModelInstance("alignment-probe",actual,null,null),p);
            for(String mode:List.of("stand","raise")){var pose=KimodoRigEditor.calibrationPose(mode,0);var matrices=capture(fixture,RigRetarget.forward(p,pose));
                for(String side:List.of("left","right"))for(String part:List.of("arm","elbow")) {
                    String bone=side+"_"+part,child=side+(part.equals("arm")?"_elbow":"_arm_end");
                    var observed=matrices.get(child).origin().getTranslation(new Vector3f()).sub(matrices.get(bone).origin().getTranslation(new Vector3f())).normalize();
                    var expected=new Vector3f(MotionClip.baseline().get(child).origin()).sub(new Vector3f(MotionClip.baseline().get(bone).origin())).normalize();
                    var arm=pose.get(side+"_arm").q();new Quaternionf(arm[0],arm[1],arm[2],arm[3]).transform(expected);
                    check(observed.dot(expected)>.999F,(cubic?"cubic":"bobj")+" T-pose "+mode+" physical segment direction "+bone+" actual="+observed+" expected="+expected);
                }
            }
            // Anatomical directions in actual BBS matrices, independent of the preview quaternion recipe.
            var knee=capture(fixture,RigRetarget.forward(p,KimodoRigEditor.calibrationPose("knee",0)));
            var hip=knee.get("left_leg").origin().getTranslation(new Vector3f());
            var joint=knee.get("left_knee").origin().getTranslation(new Vector3f());
            var foot=knee.get("left_leg_end").origin().getTranslation(new Vector3f());
            check(joint.z<hip.z-.05F,"calibration thigh lifts toward forward -Z / "+cubic);
            check(foot.z>joint.z+.05F,"calibration lower leg bends backward / "+cubic);
            for(double time:new double[]{Math.PI/4,3*Math.PI/4}) {
                var walk=capture(fixture,RigRetarget.forward(p,KimodoRigEditor.calibrationPose("walk",time)));
                String side=time<1?"left":"right",other=side.equals("left")?"right":"left";
                hip=walk.get(side+"_leg").origin().getTranslation(new Vector3f());joint=walk.get(side+"_knee").origin().getTranslation(new Vector3f());foot=walk.get(side+"_leg_end").origin().getTranslation(new Vector3f());
                check(joint.z<hip.z-.05F&&foot.z>joint.z+.02F,"walking swing leg flexes in anatomical direction / "+cubic+" / "+side);
                var opposite=walk.get(other+"_knee").origin().getTranslation(new Vector3f());
                check(opposite.z>walk.get(other+"_leg").origin().getTranslation(new Vector3f()).z,"other leg swings backward / "+cubic);
            }
        }
    }
    static void run() throws Exception {
        restAlignment();
        var canonical=MotionClip.read(java.nio.file.Path.of(System.getProperty("kimodo.test.clip")));
        for (String backend : List.of("cubic","bobj")) {
            var f = fixture(backend);
            numerical(f,canonical);
            var extended = f.profile.withMapping("soma:LeftHand",List.of("rig.left_arm_end"))
                .withMapping("soma:RightHand",List.of("rig.right_arm_end"))
                .withMapping("soma:LeftFoot",List.of("rig.left_leg_end"))
                .withMapping("soma:RightFoot",List.of("rig.right_leg_end"));
            RigProfiles.save(extended);
            try { integration(new Fixture(f.instance,extended),canonical); }
            finally { RigProfiles.save(f.profile); }
            candidates(f,canonical);
            editor(f);
            actorMatrices(f);
            partialMappings(f,canonical);
        }
        System.out.println("BBS_KIMODO_RIG_PRODUCTION_OK "+checks);
    }
}

