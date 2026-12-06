package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.data.types.MapType;
import mchorse.bbs_mod.data.storage.DataStorage;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Source-scoped fingerprint and an exact fixed-duration splice. */
final class MotionRange {
    /** Edit identity without resampling a potentially hour-long strip on the render thread. */
    static String stamp(Replay actor,int start,int end) {
        if(!(actor.form.get() instanceof ModelForm form))throw new IllegalArgumentException("Root ModelForm required");
        var state=new MapType();state.putString("model",form.model.get());state.putBool("tracks",form.boneTracks.get());
        var profile=RigProfiles.configured(form);if(profile!=null){state.putString("profile",profile.hash());state.put("drivers",form.bones.toData());}
        for(String bone:new java.util.TreeSet<>(RigProfiles.sampledBones(form))) {
            state.put("base:"+bone,form.pose.getOriginalValue().transforms.getOrDefault(bone,new PoseTransform()).toData());
            var channel=actor.properties.<PoseTransform>get(TrackId.bone("",bone));
            if(channel!=null)state.putString("curve:"+bone,LimbFreeze.guard(channel,start,end));
        }
        if(actor instanceof KimodoReplayAccess access)state.put("root",access.kimodo$root().toData());
        return CandidateBatch.rootHash(state);
    }
    static String hash(Replay actor,int start,int end) {
        if (!(actor.form.get() instanceof ModelForm)) throw new IllegalArgumentException("Root ModelForm required");
        return hash((ModelForm)actor.form.get(),actor.properties,start,end);
    }

    static String hash(ModelForm form,FormProperties properties,int start,int end) {
        MapType snapshot=new MapType();
        snapshot.putString("model",form.model.get());
        snapshot.putBool("bone_tracks",form.boneTracks.get());
        snapshot.putInt("start",start); snapshot.putInt("end",end);
        var profile=RigProfiles.configured(form);
        if(profile!=null){snapshot.putString("profile",profile.hash());snapshot.put("drivers",form.bones.toData().copy());}
        for (String bone : new java.util.TreeSet<>(RigProfiles.sampledBones(form))) {
            KeyframeChannel<PoseTransform> channel=properties.get(TrackId.bone("",bone));
            if (channel!=null && channel.getFactory()!=KeyframeFactories.POSE_TRANSFORM)
                throw new IllegalArgumentException("Invalid bone track type: "+bone);
            PoseTransform base=form.pose.getOriginalValue().transforms.getOrDefault(bone,new PoseTransform());
            if(profile!=null){snapshot.put("base:"+bone,base.toData());if(channel!=null)snapshot.putString("curve:"+bone,LimbFreeze.guard(channel,start,end));}
            var poses=new mchorse.bbs_mod.data.types.ListType();
            int count=(int)Math.floor((end-start)*1.5+.5)+1;
            for (int i=0;i<count;i++) {
                PoseTransform pose=channel==null || channel.isEmpty() ? base : channel.interpolate(start+(end-start)*(float)i/(count-1));
                var sample=new mchorse.bbs_mod.data.types.ListType();
                var q=RigProfiles.rotation(profile,bone,pose).normalize();
                // Quaternion signs encode the same orientation. Canonicalize
                // before hashing so representation-only edits remain valid.
                if(q.w<0 || (q.w==0 && (q.z<0 || (q.z==0 && (q.y<0 || (q.y==0 && q.x<0))))))q.mul(-1);
                for(float v:new float[]{q.x,q.y,q.z,q.w,pose.translate.x,pose.translate.y,pose.translate.z})
                    sample.add(new mchorse.bbs_mod.data.types.FloatType(v==0 ? 0 : v));
                poses.add(sample);
            }
            snapshot.put(bone,poses);
        }
        try {
            var bytes=new ByteArrayOutputStream(); DataStorage.writeToStream(bytes,snapshot);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch(Exception error) { throw new IllegalArgumentException("Cannot fingerprint source range",error); }
    }

    static JsonObject capture(Replay actor,String film,int start,int end) {
        if (!(actor.form.get() instanceof ModelForm)) throw new IllegalArgumentException("Root ModelForm required");
        return capture((ModelForm)actor.form.get(),actor.properties,film,actor.getId(),start,end);
    }

    static JsonObject capture(ModelForm form,FormProperties properties,String film,String actorId,int start,int end) {
        if (film==null || film.isBlank() || actorId==null || actorId.isBlank())
            throw new IllegalArgumentException("Save the film and select an actor before sending a range");
        if (start<0 || end>1000000 || end-start<10 || end-start>200)
            throw new IllegalArgumentException("Editor range must be 10..200 integer ticks");
        String hash=hash(form,properties,start,end);
        int count=(int)Math.floor((end-start)*1.5+.5)+1;
        JsonObject data=new JsonObject();
        data.addProperty("schema","bbs-kimodo-editor-import/1");data.addProperty("rig","star-3.6-welded-thick");
        data.addProperty("snapshot_sha256",hash);data.addProperty("start_tick",start);data.addProperty("fps",30);
        data.add("frames",MotionContinuation.sampleRange(form,properties,start,count,true,(float)(end-start)/(count-1)));
        JsonObject source=new JsonObject(); source.addProperty("film_id",film);source.addProperty("actor_id",actorId);
        source.addProperty("start_tick",start);source.addProperty("end_tick",end);source.addProperty("range_sha256",hash);
        data.add("source",source);
        var indices=new java.util.TreeSet<Integer>();
        for (var entry:properties.tracks.entrySet()) if (MotionContinuation.isMappedTrack(entry.getKey(),form))
            for (Object item:entry.getValue().getKeyframes()) {
                float tick=((mchorse.bbs_mod.utils.keyframes.Keyframe<?>)item).getTick();
                if (tick>=start && tick<=end) {
                    indices.add(Math.min(count-1,Math.max(0,Math.round((tick-start)*(count-1)/(end-start)))));
                }
            }
        JsonArray keys=new JsonArray();indices.forEach(keys::add);data.add("keyframe_indices",keys);
        if (!hash.equals(hash(form,properties,start,end))) throw new IllegalArgumentException("Source range changed during capture");
        return data;
    }

    static void verify(Replay actor,String film,MotionClip.EditRange range) {
        if (actor==null || !(actor.form.get() instanceof ModelForm))
            throw new IllegalArgumentException("Root ModelForm required");
        verify((ModelForm)actor.form.get(),actor.properties,film,actor.getId(),range);
    }

    static void verify(ModelForm form,FormProperties properties,String film,String actorId,MotionClip.EditRange range) {
        verify(form,properties,film,actorId,range,false);
    }

    static void verify(ModelForm form,FormProperties properties,String film,String actorId,MotionClip.EditRange range,boolean overwrite) {
        if (!range.filmId().equals(film) || !range.actorId().equals(actorId))
            throw new IllegalArgumentException("Result belongs to a different film or actor; select its source");
        if (!overwrite && !hash(form,properties,range.start(),range.end()).equals(range.hash()))
            throw new IllegalArgumentException("Source range changed; enable range overwrite and validate/preview again, or resend");
    }

    static void write(FormProperties destination,FormProperties source,MotionClip clip,int start,BakeSettings bake,ModelForm form) {
        var range=clip.editRange();
        boolean nativeStrip = "native-bbs".equals(range.projectId()) || "stored-bbs".equals(range.projectId());
        if (start!=range.start()) throw new IllegalArgumentException("Bound range cannot be moved to another tick");
        boolean protect=false;
        try { MotionInterval.validate(source,range.start(),range.end(),true,clip.bones()); }
        catch(IllegalArgumentException complex) { protect=true; }
        for (String bone:clip.bones()) {
            var old=source.get(TrackId.bone("",bone));
            if (old!=null && old.toData().asMap().has("kimodo_range_curve")) protect=true;
        }
        for (String bone:clip.bones()) {
            TrackId id=TrackId.bone("",bone);
            KeyframeChannel<PoseTransform> channel=protect ? new RangeChannel<>(id.toKey(),KeyframeFactories.POSE_TRANSFORM)
                : new KeyframeChannel<>(id.toKey(),KeyframeFactories.POSE_TRANSFORM);
            KeyframeChannel<PoseTransform> original=source.get(id);
            if (original!=null && original.getFactory()!=KeyframeFactories.POSE_TRANSFORM)
                throw new IllegalArgumentException("Invalid bone track type: "+bone);
            if (original!=null) channel.fromData(original.toData().copy());
            if (channel instanceof RangeChannel<PoseTransform> protectedChannel) {
                var neutral=new KeyframeChannel<PoseTransform>(id.toKey(),KeyframeFactories.POSE_TRANSFORM);
                if (original==null || original.isEmpty()) {
                    var basePose=form==null ? new PoseTransform() : form.pose.getOriginalValue().transforms.getOrDefault(bone,new PoseTransform());
                    MotionWriter.importedKey(neutral,0,(PoseTransform)basePose.copy(),true);
                    channel.fromData(neutral.toData().copy());
                }
                protectedChannel.protect(original==null || original.isEmpty() ? neutral : original,range.start(),range.end());
            }
            PoseTransform base=form==null ? new PoseTransform() : form.pose.getOriginalValue().transforms.getOrDefault(bone,new PoseTransform());
            PoseTransform entry=original==null || original.isEmpty() ? (PoseTransform)base.copy() : original.interpolate(range.start());
            PoseTransform exit=original==null || original.isEmpty() ? (PoseTransform)base.copy() : original.interpolate(range.end());
            // Native strips own their endpoints. Only authored constraints may lock them;
            // the older web range editor intentionally retains its source boundaries.
            if (nativeStrip) {
                entry = MotionWriter.pose(clip.frames().get(0).bones().get(bone));
                exit = MotionWriter.pose(clip.frames().get(clip.frames().size()-1).bones().get(bone));
            }
            var outgoing=original==null ? null : original.find(range.end());
            var interpolation=outgoing==null ? Interpolations.CONST : outgoing.a.getInterpolation().getInterp();
            for (int i=channel.getKeyframes().size()-1;i>=0;i--)
                if (channel.get(i).getTick()>=range.start() && channel.get(i).getTick()<=range.end()) channel.remove(i);
            for (var frame:bake.frames(clip)) {
                float tick=start+frame.tick();
                if (tick<=range.start() || tick>=range.end()) continue;
                boolean authoredFullBody = clip.fullBodyKeyTicks().stream()
                    .anyMatch(value -> Math.abs(value - frame.tick()) < .0001F);
                PoseTransform pose=original==null || original.isEmpty() ? (PoseTransform)base.copy() : original.interpolate(tick);
                // A derived full-body marker is an authored BBS pose, not merely a nearby
                // model sample.  Keep that exact source pose for every mapped channel so a
                // coarse or endpoint-retimed Kimodo result cannot drift at the marker.
                if (!authoredFullBody || clip.source().endsWith("-native-sequence-v2")) {
                    PoseTransform generated=MotionWriter.pose(frame.bones().get(bone));
                    pose.rotationMode=generated.rotationMode;pose.quat.set(generated.quat);pose.translate.set(generated.translate);pose.scale.set(generated.scale);pose.fix=generated.fix;
                }
                MotionWriter.importedKey(channel,tick,pose,false);
            }
            var first=MotionWriter.importedKey(channel,range.start(),entry,false);
            var last=MotionWriter.importedKey(channel,range.end(),exit,false);
            last.getInterpolation().setInterp(protect ? Interpolations.CONST : interpolation);
            if (original!=null) for (var key:original.getKeyframes()) {
                if (!nativeStrip && key.getTick()==range.start()) {first.copy(key);first.getInterpolation().setInterp(Interpolations.LINEAR);first.setDuration(0);first.setMotionShift(0);}
                if (!nativeStrip && key.getTick()==range.end()) last.copy(key);
            }
            first.setStyle(KimodoSettings.style());last.setStyle(KimodoSettings.style());
            if (protect && original!=null) for (var loop:original.getLoops()) channel.putLoop(loop);
            // Removing the last visible key clears the saved evaluator. Rebind
            // after writing so a range containing every old key is protected too.
            if(channel instanceof RangeChannel<PoseTransform> guarded) {
                var fallback=new KeyframeChannel<PoseTransform>(id.toKey(),KeyframeFactories.POSE_TRANSFORM);
                if(original==null || original.isEmpty()) MotionWriter.importedKey(fallback,0,(PoseTransform)base.copy(),true);
                guarded.protect(original==null || original.isEmpty() ? fallback : original,range.start(),range.end());
            }
            destination.put(id,channel);
        }
    }
}
