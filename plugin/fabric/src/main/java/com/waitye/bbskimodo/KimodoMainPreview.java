package com.waitye.bbskimodo;

import java.util.*;
import java.util.function.*;
import mchorse.bbs_mod.api.client.events.FilmEvents;
import mchorse.bbs_mod.api.client.events.FormPoseEvents;
import mchorse.bbs_mod.film.FilmControllerContext;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.entities.IEntity;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.cubic.ModelInstance;
import mchorse.bbs_mod.utils.pose.Pose;

/** Film-clock previews, scoped to the controller entity map and the actual root form. */
final class KimodoMainPreview {
    private static final List<State> STATES = new ArrayList<>();
    private static boolean registered;
    // Temporary previews can change without a film edit.
    private static long previewRevision;
    static long revision() { return previewRevision; }
    private record CandidatePreview(String stripId,String jobId,int selected,MotionClip clip,double start,double end,
                                    LimbFreeze freeze,String sourceStamp,long[] nextCheck) {}
    private static final Map<Replay,CandidatePreview> CANDIDATES=new IdentityHashMap<>();
    static void previewCandidate(Replay replay,KimodoTimelineModel.PromptStrip strip,MotionClip clip) {
        var batch=strip.pending();
        CANDIDATES.put(replay,new CandidatePreview(strip.id(),batch.jobId(),batch.selected(),clip,strip.startTick(),strip.endTick(),
            strip.freeze(),MotionRange.stamp(replay,(int)strip.startTick(),(int)strip.endTick()),new long[]{0}));
        previewRevision++;
    }
    static void closeCandidate(Replay replay) {
        if (CANDIDATES.remove(replay) != null) previewRevision++;
        if(replay!=null && replay.form.get() instanceof ModelForm form){form.bumpPoseVersion();var model=mchorse.bbs_mod.BBSModClient.getModels().getModel(form.model.get());if(model!=null)model.clearChannels();}
    }
    static void retainCandidate(Replay replay,String stripId) {
        var preview=CANDIDATES.get(replay);
        if(preview!=null && !preview.stripId().equals(stripId)) closeCandidate(replay);
    }
    private static final Map<Map<String,IEntity>,Function<Float,Float>> ROOT_CLOCKS = new IdentityHashMap<>();
    static void roots(Map<String,IEntity> entities,Function<Float,Float> clock) { ROOT_CLOCKS.put(entities,clock); }
    private static final Map<Map<String,IEntity>,StoredController> STORED=new IdentityHashMap<>();
    private static final class StoredController {
        final mchorse.bbs_mod.film.BaseFilmController controller;
        Function<Float,Float> clock;
        final Map<Replay,String> metadata=new IdentityHashMap<>();
        StoredController(mchorse.bbs_mod.film.BaseFilmController controller,Function<Float,Float> clock) { this.controller=controller;this.clock=clock; }
    }
    static void syncStored(mchorse.bbs_mod.film.BaseFilmController controller,Function<Float,Float> clock) {
        if(controller==null) return;
        var state=STORED.computeIfAbsent(controller.getEntities(),unused -> new StoredController(controller,clock));
        state.clock=clock; roots(controller.getEntities(),clock); reconcile(state);
    }
    private static void reconcile(StoredController state) {
        var entities=state.controller.getEntities();
        var replays=state.controller.film==null ? List.<Replay>of() : state.controller.film.replays.getList();
        STATES.removeIf(s -> s.stored && s.entities==entities && !replays.contains(s.replay));
        state.metadata.keySet().removeIf(replay -> !replays.contains(replay));
        for(var replay:replays) {
            if(!(replay instanceof KimodoReplayAccess access)) continue;
            String data=access.kimodo$timelineData().get();
            if(data.equals(state.metadata.get(replay))) continue;
            STATES.removeIf(s -> s.stored && s.entities==entities && s.replay==replay);
            try {
                var strips=access.kimodo$timeline().strips();
                for(var strip:strips) {
                    if(!strip.previewEnabled() || strip.motionJson().isBlank() && (strip.freeze()==null||!strip.freeze().allFrozen())) continue;
                    try {
                        var clip=strip.motionJson().isBlank()?strip.freeze().snapshot(strip.endTick()-strip.startTick()):KimodoStoredMotion.fit(MotionClip.parse(strip.motionJson()),strip.endTick()-strip.startTick());
                        boolean last=strips.stream().noneMatch(other -> other.startTick()==strip.endTick());
                        openStored(replay,clip,(int)strip.startTick(),entities,
                            transition -> (float)(state.clock.apply(transition)-strip.startTick()),
                            tick -> tick>=strip.startTick() && (tick<strip.endTick() || last && tick==strip.endTick()));
                    } catch(RuntimeException invalidMotion) { /* Other strips remain available. */ }
                }
            } catch(RuntimeException invalidMetadata) { /* Source animation still evaluates. */ }
            finally { state.metadata.put(replay,data); }
        }
    }
    private KimodoMainPreview() {}
    static void register() {
        if (registered) return;
        registered = true;
        FormPoseEvents.MODEL_POSE.register(KimodoMainPreview::apply);
        FilmEvents.CREATED.register(controller -> {
            Function<Float,Float> clock=controller instanceof mchorse.bbs_mod.ui.film.controller.FilmEditorController editor
                ? transition -> editor.controller.panel.getCursor(transition)
                : transition -> controller.getTick()+(controller.paused ? 0F : transition);
            syncStored(controller,clock);
        });
        FilmEvents.TICK_BEFORE.register((controller,tick) -> { var state=STORED.get(controller.getEntities()); if(state!=null) reconcile(state); });
        FilmEvents.SHUTDOWN.register(controller -> {
            STATES.removeIf(s -> s.entities == controller.getEntities());
            ROOT_CLOCKS.remove(controller.getEntities());STORED.remove(controller.getEntities());
            if(controller.film!=null && STORED.values().stream().noneMatch(s -> s.controller.film==controller.film))
                controller.film.replays.getList().forEach(CANDIDATES::remove);
        });
    }
    static Object open(Replay replay, MotionClip clip, int start, Map<String, IEntity> entities,
                       Function<Float, Float> clock, DoublePredicate enabled) {
        if (replay == null || clip == null || entities == null || clock == null) return null;
        STATES.removeIf(s -> !s.stored && s.entities == entities && s.replay == replay);
        Object token = new Object();
        STATES.add(0,new State(token, replay, clip, start, entities, clock, enabled));
        previewRevision++;
        return token;
    }
    static boolean contains(Object token) { return token != null && STATES.stream().anyMatch(s -> s.token == token); }
    static Object openStored(Replay replay, MotionClip clip, int start, Map<String,IEntity> entities,
                             Function<Float,Float> clock, DoublePredicate range) {
        Object token = new Object();
        var state=new State(token,replay,clip,start,entities,clock,range); state.stored=true;
        STATES.add(state);
        previewRevision++;
        return token;
    }
    static boolean isBoundTo(Object token, Map<String,IEntity> entities) {
        return token != null && STATES.stream().anyMatch(s -> s.token == token && s.entities == entities);
    }
    static void close(Object token) {
        if (token != null && STATES.removeIf(s -> s.token == token)) previewRevision++;
    }
    static boolean isActive(Object token) { return token != null && STATES.stream().anyMatch(s -> s.token == token && s.enabled); }
    static boolean isActive(Replay replay) { return STATES.stream().anyMatch(s -> s.replay == replay && s.enabled); }
    static void toggle(Replay replay) {
        for (State state : STATES) if (state.replay == replay) {
            state.enabled = !state.enabled;
            previewRevision++;
        }
    }
    static void discard(Replay replay) { if (STATES.removeIf(s -> s.replay == replay)) previewRevision++; }
    static boolean matches(Map<String, IEntity> expected, Map<String, IEntity> context, String id,
                           IEntity entity, ModelForm form) {
        return expected == context && expected.get(id) == entity && entity != null && entity.getForm() == form;
    }
    private static void apply(ModelForm form, IEntity entity, ModelInstance model, float transition,
                              org.joml.Matrix4f base, FormPoseEvents.Pass pass) {
        if (form == null || entity == null || model == null || model.model == null) return;
        FilmControllerContext context = FilmControllerContext.instance;
        var stored=STORED.get(context.entities); if(stored!=null) reconcile(stored);
        // The same actor object must belong to this controller. Both editor viewports
        // evaluate their own clock and entity map; selection never seeks the film.
        if(stored!=null && stored.controller.film!=null) for(var entry:List.copyOf(CANDIDATES.entrySet())) {
            var owner=entry.getKey();var candidate=entry.getValue();
            if(!stored.controller.film.replays.getList().contains(owner) || !matches(context.entities,context.entities,owner.getId(),entity,form)) continue;
            if(!(owner instanceof KimodoReplayAccess access)) continue;
            boolean valid=candidateValid(owner,candidate);
            if(!valid) {closeCandidate(owner);continue;}
            if(!validRig(form,model,candidate.clip()))continue;
            float tick=stored.clock.apply(transition);
            if(tick>=candidate.start() && tick<=candidate.end()) { applyClip(model,candidate.clip(),(float)(tick-candidate.start()),owner,tick,candidate.stripId());return; }
        }
        for (State state : List.copyOf(STATES)) {
            if (!state.enabled || !matches(state.entities, context.entities, state.replay.getId(), entity, form)) continue;
            if(!validRig(form,model,state.clip))continue;
            float tick;
            try { tick = state.clock.apply(transition); } catch (RuntimeException ignored) { continue; }
            if (!Float.isFinite(tick) || tick < state.clip.frames().get(0).tick()
                || tick > state.clip.frames().get(state.clip.frames().size()-1).tick()
                || !state.ranges.test(tick + state.start)) continue;
            applyClip(model,state.clip,tick,state.replay,tick+state.start,null);
            return;
        }
        var replay=context.replay;
        var clock=ROOT_CLOCKS.get(context.entities);
        if(clock!=null && replay instanceof KimodoReplayAccess && matches(context.entities,context.entities,replay.getId(),entity,form)) {
            var root=KimodoRootNodes.sample(replay,clock.apply(transition));
            if(root==null) return;
            try {var profile=RigProfiles.configured(form);if(profile!=null)RigModelAdapter.verify(profile,form.model.get(),model.model);}
            catch(IllegalArgumentException invalid){return;}
            String name=RigProfiles.rootName(form);
            var bone=model.model.getRigBones().stream().filter(b->b.getBoneName().equals(name)).findFirst().orElse(null);
            if(bone!=null) {
                var t=bone.getBoneTransform().translate;
                var restTranslation=bone instanceof mchorse.bbs_mod.cubic.data.model.ModelGroup group?group.initial.translate:new org.joml.Vector3f();
                t.x=restTranslation.x+root.translate.x;t.z=restTranslation.z+root.translate.z;
                model.clearChannels();
            }
        }
    }
    private static boolean candidateValid(Replay owner,CandidatePreview candidate) {
        if(!(owner instanceof KimodoReplayAccess access))return false;
        boolean valid=access.kimodo$timeline().strips().stream().anyMatch(s -> s.id().equals(candidate.stripId()) && s.startTick()==candidate.start() && s.endTick()==candidate.end()
            && s.pending()!=null && s.pending().jobId().equals(candidate.jobId()) && s.pending().selected()==candidate.selected()
            && Objects.equals(s.freeze(),candidate.freeze()));
        if(valid && System.nanoTime()>=candidate.nextCheck()[0]) {
            candidate.nextCheck()[0]=System.nanoTime()+500_000_000L;
            try{valid=candidate.sourceStamp().equals(MotionRange.stamp(owner,(int)candidate.start(),(int)candidate.end()));}
            catch(RuntimeException changed){valid=false;}
        }
        return valid;
    }
    private static boolean canSample(Replay replay,MotionClip clip) {
        if(!(replay.form.get() instanceof ModelForm form))return false;
        var model=mchorse.bbs_mod.BBSModClient.getModels().getModel(form.model.get());
        return model!=null && validRig(form,model,clip);
    }
    private static void applyClip(ModelInstance model,MotionClip clip,float tick,Replay replay,float absoluteTick,String stripId) {
        Pose pose=compose(clip,tick,replay,absoluteTick,stripId);
        model.model.applyPose(pose);model.clearChannels();
    }
    static Pose compose(MotionClip clip,float tick,Replay replay,float absoluteTick,String stripId) {
        MotionClip.Frame frame=MotionClipSampler.sample(clip,tick);Pose pose=new Pose();
        LimbFreeze freeze=null;double origin=0;
        if(replay instanceof KimodoReplayAccess access)for(var strip:access.kimodo$timeline().strips()) {
            boolean last=access.kimodo$timeline().strips().stream().noneMatch(other->other.startTick()==strip.endTick());
            if(stripId!=null?strip.id().equals(stripId):absoluteTick>=strip.startTick() && (absoluteTick<strip.endTick() || last&&absoluteTick==strip.endTick())) {
                freeze=strip.freeze();origin=strip.startTick();break;
            }
        }
        for(String bone:clip.bones()) {
            var value=frame.bones().get(bone);
            var frozen=freeze==null?null:freeze.frozen(bone,absoluteTick-origin);
            if(value!=null || frozen!=null) {var transform=frozen==null?MotionWriter.pose(value):frozen;transform.fix=1F;pose.transforms.put(bone,transform);}
        }
        KimodoPreviewEditing.overlay(replay,clip,tick,absoluteTick,pose);
        // Freeze masks keep their original priority over generated/manual preview layers.
        if(freeze!=null)for(String bone:clip.bones()) {
            var frozen=freeze.frozen(bone,absoluteTick-origin);
            if(frozen!=null){frozen.fix=1F;pose.transforms.put(bone,frozen);}
        }
        return pose;
    }
    /** Pure sample for native key creation and ghosts, without seeking either viewport. */
    static Pose sample(Replay replay,float tick) {
        for(var stored:List.copyOf(STORED.values())) if(stored.controller.film!=null && stored.controller.film.replays.getList().contains(replay)) reconcile(stored);
        var candidate=CANDIDATES.get(replay);
        if(candidate!=null && !candidateValid(replay,candidate)){closeCandidate(replay);candidate=null;}
        if(candidate!=null && canSample(replay,candidate.clip()) && tick>=candidate.start() && tick<=candidate.end())
            return compose(candidate.clip(),(float)(tick-candidate.start()),replay,tick,candidate.stripId());
        for(var state:List.copyOf(STATES)) if(state.replay==replay && state.enabled && canSample(replay,state.clip) && state.ranges.test(tick)
            && tick-state.start>=state.clip.frames().get(0).tick() && tick-state.start<=state.clip.frames().get(state.clip.frames().size()-1).tick())
            return compose(state.clip,tick-state.start,replay,tick,null);
        return null;
    }
    private static boolean validRig(ModelForm form,ModelInstance model,MotionClip clip) {
        try{if(clip.profile()!=null)RigModelAdapter.verify(clip.profile(),form.model.get(),model.model);
            else if(model.model instanceof mchorse.bbs_mod.cubic.data.model.Model cubic)KimodoControls.validateBind(cubic,clip.bind());
            else return false;return true;
        }catch(IllegalArgumentException invalid){return false;}
    }
    private static final class State {
        final Object token;
        final Replay replay;
        final MotionClip clip;
        final int start;
        final Map<String, IEntity> entities;
        final Function<Float, Float> clock;
        final DoublePredicate ranges;
        boolean enabled = true, stored;
        State(Object token, Replay replay, MotionClip clip, int start, Map<String, IEntity> entities,
              Function<Float, Float> clock, DoublePredicate ranges) {
            this.token=token; this.replay=replay; this.clip=clip; this.start=start;
            this.entities=entities; this.clock=clock; this.ranges=ranges;
        }
    }
}
