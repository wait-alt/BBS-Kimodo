package com.waitye.bbskimodo;

import com.google.gson.*;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import mchorse.bbs_mod.data.types.*;
import mchorse.bbs_mod.data.storage.DataStorage;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.*;
import mchorse.bbs_mod.forms.FormUtils;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.pose.PoseTransform;

/** A frozen, detached sample of the actual edited film, never of a previous NPZ. */
final class MotionContinuation {
    static final float STEP = 20F / 30F;
    final Replay actor;
    final BaseType formData, propertiesData, placementData;
    final float join;
    final String hash;
    final String profileHash;
    final boolean mappedOnly;
    final JsonObject request;
    private MotionContinuation(Replay actor, float join, BaseType form, BaseType properties, BaseType placement, String hash, JsonObject request, boolean mappedOnly) {
        this.actor = actor; this.join = join; this.formData = form; this.propertiesData = properties;
        this.placementData = placement; this.hash = hash; this.request = request;
        this.mappedOnly = mappedOnly;
        var profile=RigProfiles.configured((ModelForm)actor.form.get());this.profileHash=profile==null?"":profile.hash();
    }
    static double transitionSeconds(JsonObject data) {
        if (!data.has("transition_seconds")) return 10D / 30D;
        var value = data.get("transition_seconds");
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("Continuation transition must be 0..2 seconds");
        double seconds = value.getAsDouble();
        if (!Double.isFinite(seconds) || seconds < 0 || seconds > 2)
            throw new IllegalArgumentException("Continuation transition must be 0..2 seconds");
        return seconds;
    }
    static int transitionFrames(double seconds, int length) {
        return seconds == 0 ? 0 : Math.min(length, Math.max(2, (int)Math.floor(seconds * 30 + .5)));
    }
    static MotionContinuation capture(Replay actor, float join, double transition) {
        JsonObject setting = new JsonObject(); setting.addProperty("transition_seconds", transition);
        transitionSeconds(setting);
        MotionContinuation result = capture(actor, join);
        result.request.addProperty("transition_seconds", transition);
        return result;
    }
    static MotionContinuation capture(Replay actor, float join) {
        return captureSnapshot(actor, join, true);
    }
    static MotionContinuation captureSnapshot(Replay actor, float join, boolean history) {
        return captureSnapshot(actor, join, history, false);
    }
    static MotionContinuation captureSnapshot(Replay actor, float join, boolean history, boolean mappedOnly) {
        if (actor == null || !(actor.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
        if (!Float.isFinite(join) || join < 9 * STEP || join > 1000000) throw new IllegalArgumentException("Continuation needs 10 history frames after tick zero");
        if (!mappedOnly && (actor.relative.get() || form.anchor.get().hasTarget())) throw new IllegalArgumentException("Continuation requires static actor placement");
        if (!mappedOnly) for (var channel : java.util.List.of(actor.keyframes.x, actor.keyframes.y, actor.keyframes.z, actor.keyframes.yaw, actor.keyframes.bodyYaw))
            if (channel.getKeyframes().size() > 1 || !channel.getLoops().isEmpty()) throw new IllegalArgumentException("Continuation requires static actor placement");
        for (var entry : actor.properties.tracks.entrySet()) {
            if (mappedOnly) continue;
            var id = entry.getKey(); var channel = entry.getValue();
            if (channel.isEmpty() && channel.getLoops().isEmpty()) continue;
            if (!id.formPath().isEmpty() || id.kind() == TrackKind.BONE && !RigProfiles.sampledBones(form).contains(id.subject())
                || id.kind() == TrackKind.PROPERTY && (id.subject().startsWith("transform") || id.subject().equals("anchor")))
                throw new IllegalArgumentException("Unsupported continuation track: " + id.toKey());
        }
        BaseType fd = actor.form.toData().copy(), pd = actor.properties.toData().copy(), kd = actor.keyframes.toData().copy();
        MapType snapshot = new MapType(); snapshot.put("form", fd); snapshot.put("properties", pd); snapshot.put("placement", kd); snapshot.putFloat("join", join);
        var profile=RigProfiles.configured(form);if(profile!=null)snapshot.putString("target_profile",profile.hash());
        String hash;
        try {
            var bytes = new ByteArrayOutputStream(); DataStorage.writeToStream(bytes, snapshot);
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (Exception e) { throw new IllegalArgumentException("Cannot freeze continuation snapshot", e); }
        JsonObject request = new JsonObject(); request.addProperty("schema", "bbs-kimodo-continuation/1");
        request.addProperty("rig", "star-3.6-welded-thick"); request.addProperty("snapshot_sha256", hash); request.addProperty("join_tick", join);
        if (history) request.add("frames", sampleReplay(actor,historyTicks(join)));
        return new MotionContinuation(actor, join, fd, pd, kd, hash, request, mappedOnly);
    }
    static JsonArray sample(ModelForm form, FormProperties source, float join) {
        return sampleRange(form, source, join - 9 * STEP, 10);
    }
    private static float[] historyTicks(float join){float[] ticks=new float[10];for(int i=0;i<10;i++)ticks[i]=join-(9-i)*STEP;return ticks;}
    static JsonArray sampleReplay(Replay replay,float[] ticks) {
        return sampleReplay(replay,ticks,false);
    }
    static JsonArray sampleReplay(Replay replay,float[] ticks,boolean includeSoma) {
        var form=(ModelForm)replay.form.get();var profile=RigProfiles.configured(form);
        if(profile==null) {
            var frames=sampleTimes(form,replay.properties,ticks,true);
            for(int i=0;i<ticks.length;i++){var root=KimodoRootNodes.sample(replay,ticks[i]);if(root!=null){var t=frames.get(i).getAsJsonObject().getAsJsonObject("bones").getAsJsonObject("Move_X").getAsJsonArray("t");t.set(0,new JsonPrimitive(root.translate.x));t.set(2,new JsonPrimitive(root.translate.z));}}
            return frames;
        }
        var frames=new JsonArray();var samples=sampleTarget(form,replay.properties,ticks);
        for(int i=0;i<ticks.length;i++) {
            var values=new java.util.LinkedHashMap<>(samples.get(i));var root=KimodoRootNodes.sample(replay,ticks[i]);
            if(root!=null){var old=values.get(profile.root());values.put(profile.root(),new MotionClip.Value(old.q(),new float[]{root.translate.x,old.t()[1],root.translate.z}));}
            var inverse=RigRetarget.inverse(profile,values);
            if(includeSoma)frames.add(jsonSample(inverse));
            else frames.add(jsonCanonicalSample(inverse));
        }return frames;
    }
    static JsonArray sampleRange(ModelForm form, FormProperties source, float start, int count) {
        return sampleRange(form, source, start, count, false);
    }
    static boolean isMappedTrack(TrackId id) {
        return id.formPath().isEmpty() && id.kind() == TrackKind.BONE && MotionClip.BONES.contains(id.subject());
    }
    static boolean isMappedTrack(TrackId id,ModelForm form) {
        return id.formPath().isEmpty() && id.kind()==TrackKind.BONE && RigProfiles.channels(form).contains(id.subject());
    }
    static JsonArray sampleRange(ModelForm form, FormProperties source, float start, int count, boolean mappedOnly) {
        return sampleRange(form,source,start,count,mappedOnly,STEP);
    }
    static JsonArray sampleRange(ModelForm form, FormProperties source, float start, int count, boolean mappedOnly, float step) {
        float[] ticks = new float[count];
        for (int i = 0; i < count; i++) ticks[i] = start + i * step;
        return sampleTimes(form, source, ticks, mappedOnly);
    }
    static JsonArray sampleTimes(ModelForm form, FormProperties source, float[] ticks, boolean mappedOnly) {
        var profile=RigProfiles.configured(form);
        if(profile!=null) {
            var frames=new JsonArray();for(var pose:sampleTarget(form,source,ticks))
                frames.add(jsonSample(RigRetarget.inverse(profile,pose)));
            return frames;
        }
        ModelForm detached = (ModelForm) FormUtils.copy(form);
        if (detached == null) throw new IllegalArgumentException("Cannot copy preview form");
        FormProperties properties = new FormProperties("kimodo_history"); properties.fromData(source.toData().copy());
        if (mappedOnly) for (var id : new java.util.ArrayList<>(properties.tracks.keySet()))
            if (!isMappedTrack(id)) properties.remove(id);
        JsonArray frames = new JsonArray();
        for (float tick : ticks) {
            TrackBehaviours.clearOverrides(detached);
            // Even a range with no bone channels starts from the saved base pose,
            // never from a runtime preview override or the previous sample.
            if (mappedOnly) detached.pose.setRuntimeValue(null);
            properties.apply(TrackContext.frame(detached, 0, null), tick, 1);
            JsonObject bones = new JsonObject();
            for (String bone : MotionClip.BONES) {
                PoseTransform pose = detached.pose.get().transforms.get(bone);
                if (pose == null) pose = new PoseTransform();
                validateLocal(pose,bone);
                var q = pose.createRotation();
                if (!q.isFinite() || Math.abs(q.lengthSquared() - 1) > .01F) throw new IllegalArgumentException("Invalid continuation rotation: " + bone);
                q.normalize();
                JsonObject value = new JsonObject();
                JsonArray rotation = new JsonArray(); for (float f : new float[]{q.x, q.y, q.z, q.w}) rotation.add(f);
                // SOMA conditions do not encode local stretch/scale. These channels
                // remain in BBS and are restored by targetSource for every result.
                JsonArray translation = new JsonArray(); for (float f : bone.equals("Move_X")?new float[]{pose.translate.x, pose.translate.y, pose.translate.z}:new float[3]) translation.add(f);
                value.add("q", rotation); value.add("t", translation); bones.add(bone, value);
            }
            JsonObject frame = new JsonObject(); frame.add("bones", bones); frames.add(frame);
        }
        return frames;
    }
    /** Exact target-space samples, including animated ancestors needed by inverse/forward FK. */
    static java.util.List<java.util.Map<String,MotionClip.Value>> sampleTarget(ModelForm form,FormProperties source,float[] ticks) {
        var profile=RigProfiles.configured(form);var names=RigProfiles.sampledBones(form);String root=RigProfiles.rootName(form);
        ModelForm detached=(ModelForm)FormUtils.copy(form);if(detached==null)throw new IllegalArgumentException("Cannot copy target form");
        FormProperties properties=new FormProperties("kimodo_target");properties.fromData(source.toData().copy());
        for(var id:new java.util.ArrayList<>(properties.tracks.keySet()))if(!id.formPath().isEmpty()||id.kind()!=TrackKind.BONE||!names.contains(id.subject()))properties.remove(id);
        var result=new java.util.ArrayList<java.util.Map<String,MotionClip.Value>>();
        for(float tick:ticks) {
            TrackBehaviours.clearOverrides(detached);detached.pose.setRuntimeValue(null);properties.apply(TrackContext.frame(detached,0,null),tick,1);
            var values=new java.util.LinkedHashMap<String,MotionClip.Value>();
            for(String bone:names) {
                PoseTransform pose=detached.pose.get().transforms.getOrDefault(bone,new PoseTransform());
                validateLocal(pose,bone);
                boolean degrees=profile==null||profile.skeleton().stream().filter(b->b.name().equals(bone)).findFirst().orElseThrow().degrees();
                var q=pose.rotationMode==mchorse.bbs_mod.utils.pose.Transform.RotationMode.QUATERNION||degrees?pose.createRotation():mchorse.bbs_mod.utils.joml.Matrices.toLocalRotationZYXRadians(pose.rotate);
                if(!q.isFinite()||Math.abs(q.lengthSquared()-1)>.01F)throw new IllegalArgumentException("Invalid target rotation: "+bone);q.normalize();
                values.put(bone,new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},new float[]{pose.translate.x,pose.translate.y,pose.translate.z},new float[]{pose.scale.x,pose.scale.y,pose.scale.z}));
            }result.add(java.util.Map.copyOf(values));
        }return java.util.List.copyOf(result);
    }
    private static void validateLocal(PoseTransform pose,String bone) {
        if(!pose.translate.isFinite() || !pose.scale.isFinite() || Math.max(Math.abs(pose.translate.x),Math.max(Math.abs(pose.translate.y),Math.abs(pose.translate.z)))>4096)
            throw new IllegalArgumentException("Invalid local transform: "+bone);
    }
    static JsonObject jsonBones(java.util.Map<String,MotionClip.Value> values) {
        var bones=new JsonObject();values.forEach((bone,v)->bones.add(bone,jsonBone(v)));return bones;
    }
    static JsonObject jsonSample(java.util.Map<String,MotionClip.Value> values) {
        var bones=new java.util.LinkedHashMap<String,MotionClip.Value>();var soma=new JsonObject();
        values.forEach((semantic,value)->{
            if(semantic.startsWith("soma:"))soma.add(semantic.substring(5),jsonBone(value));
            else bones.put(semantic,value);
        });
        var sample=new JsonObject();sample.add("bones",jsonBones(bones));if(soma.size()>0)sample.add("soma",soma);return sample;
    }
    static JsonObject jsonCanonicalSample(java.util.Map<String,MotionClip.Value> values) {
        var bones=new java.util.LinkedHashMap<String,MotionClip.Value>();
        values.forEach((semantic,value)->{if(MotionClip.BONES.contains(semantic))bones.put(semantic,value);});
        var sample=new JsonObject();sample.add("bones",jsonBones(bones));return sample;
    }
    private static JsonObject jsonBone(MotionClip.Value value) {
        var data=new JsonObject();var q=new JsonArray();for(float f:value.q())q.add(f);var t=new JsonArray();for(float f:value.t())t.add(f);
        data.add("q",q);data.add("t",t);return data;
    }
    void verify(Replay current, MotionClip clip) {
        if(!(current.form.get() instanceof ModelForm form))throw new IllegalArgumentException("Model changed; generate again");
        var profile=RigProfiles.configured(form);if(!profileHash.equals(profile==null?"":profile.hash()))throw new IllegalArgumentException("Rig profile changed; generate again");
        if (current != actor || !mappedOnly && actor.relative.get() || !formData.equals(actor.form.toData()) || !propertiesData.equals(actor.properties.toData())
            || !placementData.equals(actor.keyframes.toData())) throw new IllegalArgumentException("Continuation actor changed; generate again");
        if (clip != null && (clip.continuation() == null || !hash.equals(clip.continuation().snapshotHash())
            || Math.abs(join - clip.continuation().join()) > .0001F)) throw new IllegalArgumentException("Continuation result does not match frozen actor");
        if (clip != null && (Math.abs(transitionSeconds(request) - clip.continuation().transitionSeconds()) > 1e-9
            || clip.continuation().transitionFrames() != transitionFrames(transitionSeconds(request), clip.frames().size())))
            throw new IllegalArgumentException("Continuation transition changed; generate again");
    }
}
