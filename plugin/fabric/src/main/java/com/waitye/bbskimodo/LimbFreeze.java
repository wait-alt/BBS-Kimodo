package com.waitye.bbskimodo;

import com.google.gson.*;
import java.util.*;
import java.io.*;
import mchorse.bbs_mod.data.storage.DataStorage;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;

/** Immutable local-track snapshots. Times are relative BBS ticks, never rounded to model frames. */
record LimbFreeze(double editStart, double editEnd, double seamTicks, List<LimbFreeze.Lock> locks, Lock reference) {
    static final String SCHEMA="bbs-kimodo-limb-freeze/1";
    enum Group {
        ROOT("根运动",0xffed9e35,"Move_X"), TORSO("躯干",0xffd9be38,"torso_lower","torso"),
        HEAD("头",0xffb788e7,"head"), LEFT_ARM("左臂",0xff57b3df,"left_arm","left_elbow"),
        RIGHT_ARM("右臂",0xffe17c97,"right_arm","right_elbow"), LEFT_LEG("左腿",0xff58bf8a,"left_leg","left_knee"),
        RIGHT_LEG("右腿",0xffd18b54,"right_leg","right_knee"),
        ALL("全身",0xffdddddd,MotionClip.BONES.toArray(String[]::new));
        final String label; final int color; final Set<String> bones;
        Group(String label,int color,String... bones) {this.label=label;this.color=color;this.bones=Set.of(bones);}
    }
    record Lock(String id,Group group,double start,double end,String film,String actor,String strip,String model,
                String profile,String source,Map<String,String> curves,Map<String,String> guards,double origin,String root,RigProfile rig) {
        Lock(String id,Group group,double start,double end,String film,String actor,String strip,String model,String profile,String source,Map<String,String> curves,Map<String,String> guards,double origin,String root) {
            this(id,group,start,end,film,actor,strip,model,profile,source,curves,guards,origin,root,null);
        }
        Set<String> bones(){return rig==null?group.bones:rig.groupBones(group.bones);}
        String rootBone(){return rig==null?"Move_X":rig.root();}
        Lock {
            if(group==null)throw new IllegalArgumentException("Invalid freeze group");
            var expected=rig==null?group.bones:group==Group.ALL?rig.sampledBones():rig.groupBones(group.bones);
            if(rig!=null){rig.requireComplete();if(!rig.hash().equals(profile)||!rig.model().equals(model))throw new IllegalArgumentException("Freeze profile mismatch");}
            if(id==null || id.isBlank() || group==null || !Double.isFinite(start) || !Double.isFinite(end) || start<0 || end<=start
                || film==null || film.isBlank() || actor==null || actor.isBlank() || strip==null || strip.isBlank()
                || model==null || model.isBlank() || profile==null || !profile.matches("[0-9a-f]{64}")
                || !Set.of("adopted-motion","bbs-tracks").contains(source) || curves==null || !curves.keySet().equals(expected)
                || guards==null || !guards.keySet().equals(expected) || !Double.isFinite(origin) || origin<0 || root==null) throw new IllegalArgumentException("Invalid limb freeze snapshot");
            curves=Map.copyOf(curves); guards=Map.copyOf(guards);
        }
    }
    LimbFreeze(double start,double end,double seam,List<Lock> locks) {this(start,end,seam,locks,null);}
    LimbFreeze {
        if(!Double.isFinite(editStart) || !Double.isFinite(editEnd) || editStart<0 || editEnd<=editStart
            || !Double.isFinite(seamTicks) || seamTicks<0 || seamTicks>40 || locks==null || locks.size()>256)
            throw new IllegalArgumentException("Invalid local regeneration range");
        locks=List.copyOf(locks);
        if(locks.stream().map(Lock::id).distinct().count()!=locks.size()) throw new IllegalArgumentException("Duplicate freeze identity");
        if(locks.stream().anyMatch(l -> l.group==Group.ALL))throw new IllegalArgumentException("ALL is reserved for the reference snapshot");
        if(reference!=null && reference.group!=Group.ALL)throw new IllegalArgumentException("Invalid reference group");
        if(reference!=null && locks.stream().anyMatch(l -> !l.profile.equals(reference.profile)||!l.model.equals(reference.model)))throw new IllegalArgumentException("冻结和参考动作的骨架适配不一致，请重新捕获");
        for(int i=0;i<locks.size();i++)for(int j=0;j<i;j++) {
            var a=locks.get(i);var b=locks.get(j);
            if(a.group==b.group && a.start<b.end && b.start<a.end)throw new IllegalArgumentException("Overlapping protected channels; unfreeze before recapturing");
        }
    }
    static LimbFreeze empty(double length) { return new LimbFreeze(0,length,3,List.of()); }
    LimbFreeze wholeStrip(double length) { return selection(0,length,seamTicks,length); }
    LimbFreeze selection(double start,double end,double seam,double length) {
        if(end>length) throw new IllegalArgumentException("选区超出条带");
        return new LimbFreeze(start,end,seam,locks,reference);
    }
    boolean protectedAt(String bone,double tick) {
        return tick<=editStart || tick>=editEnd || locks.stream().anyMatch(l -> l.bones().contains(bone) && tick>=l.start && tick<=l.end);
    }
    List<double[]> editable(String bone) {
        var ranges=new ArrayList<double[]>(); ranges.add(new double[]{editStart,editEnd});
        for(var lock:locks) if(lock.bones().contains(bone)) {
            var next=new ArrayList<double[]>();
            for(var r:ranges) {
                if(lock.end<=r[0] || lock.start>=r[1]) next.add(r);
                else {if(lock.start>r[0])next.add(new double[]{r[0],lock.start});if(lock.end<r[1])next.add(new double[]{lock.end,r[1]});}
            }
            ranges=next;
        }
        return List.copyOf(ranges);
    }
    boolean allFrozen() {return (reference==null?MotionClip.BONES:reference.bones()).stream().allMatch(b -> editable(b).isEmpty());}
    LimbFreeze unlock(Set<Group> groups) {
        var result=new ArrayList<Lock>();
        for(var l:locks) {
            if(!groups.contains(l.group) || l.end<=editStart || l.start>=editEnd) {result.add(l);continue;}
            if(l.start<editStart)result.add(part(l,l.start,editStart));
            if(l.end>editEnd)result.add(part(l,editEnd,l.end));
        }
        return new LimbFreeze(editStart,editEnd,seamTicks,result,reference);
    }
    private static Lock part(Lock l,double start,double end) {
        return new Lock(UUID.randomUUID().toString(),l.group,start,end,l.film,l.actor,l.strip,l.model,l.profile,l.source,l.curves,l.guards,l.origin,l.root,l.rig);
    }
    static KeyframeChannel<PoseTransform> channel(String bone,String data) {
        var channel=new RangeChannel<PoseTransform>(TrackId.bone("",bone).toKey(),KeyframeFactories.POSE_TRANSFORM);
        channel.fromData(unpack(data));return channel;
    }
    static String pack(BaseType data) {
        try {var out=new ByteArrayOutputStream();try(var gzip=new java.util.zip.GZIPOutputStream(out)){DataStorage.writeToStream(gzip,data);}
            return Base64.getEncoder().encodeToString(out.toByteArray());}
        catch(IOException e){throw new IllegalArgumentException("Cannot capture local curve",e);}
    }
    static BaseType unpack(String data) {
        try(var input=new java.util.zip.GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(data)))) {
            byte[] bytes=input.readNBytes(16*1024*1024+1);
            if(bytes.length>16*1024*1024)throw new IllegalArgumentException("Freeze curve too large");
            return DataStorage.readFromStream(new ByteArrayInputStream(bytes));
        } catch(IOException e){throw new IllegalArgumentException("Invalid local curve snapshot",e);}
    }
    static KeyframeChannel<PoseTransform> source(Replay replay,String bone) {
        if(!(replay.form.get() instanceof ModelForm form))throw new IllegalArgumentException("Root ModelForm required");
        var source=replay.properties.<PoseTransform>get(TrackId.bone("",bone));
        var copy=new RangeChannel<PoseTransform>(TrackId.bone("",bone).toKey(),KeyframeFactories.POSE_TRANSFORM);
        if(source!=null && !source.isEmpty())copy.fromData(source.toData().copy());
        else MotionWriter.importedKey(copy,0,(PoseTransform)form.pose.getOriginalValue().transforms.getOrDefault(bone,new PoseTransform()).copy(),true);
        return copy;
    }
    /** Only protected curve/support data contributes; unrelated bone edits never invalidate a lock. */
    static String guard(KeyframeChannel<PoseTransform> source,double start,double end) {
        if(source instanceof RangeChannel<PoseTransform> range)return CandidateBatch.rootHash(range.projected((float)start,(float)end));
        var data=source.toData().asMap().copy().asMap();
        var keys=new mchorse.bbs_mod.data.types.ListType();
        var frames=source.getKeyframes();
        for(int i=0;i<frames.size();i++) {
            var k=frames.get(i);
            if(k.getTick()>=start && k.getTick()<=end || k.getTick()<start && (i+2>=frames.size() || frames.get(i+2).getTick()>=start)
                || k.getTick()>end && (i<2 || frames.get(i-2).getTick()<=end))keys.add(k.toData().copy());
        }
        data.put("keyframes",keys);
        return CandidateBatch.rootHash(data);
    }
    LimbFreeze capture(Replay replay,KimodoTimelineModel.PromptStrip strip,String film,Collection<Group> groups,boolean bbs) {
        if(editEnd>strip.endTick()-strip.startTick())throw new IllegalArgumentException("选区超出条带");
        if(!(replay.form.get() instanceof ModelForm form))throw new IllegalArgumentException("Root ModelForm required");
        KimodoControls.validateFreeze(replay);
        var rig=RigProfiles.resolve(form);
        MotionClip adopted=bbs?null:strip.motionJson().isBlank()?null:KimodoStoredMotion.fit(MotionClip.parse(strip.motionJson()),strip.endTick()-strip.startTick());
        if(adopted!=null)RigProfiles.validateClip(form,adopted);
        if(!bbs && adopted==null)throw new IllegalArgumentException("请先采用条带动作，或明确选择捕获 BBS 轨道；临时候选不作为冻结来源");
        var result=new ArrayList<>(locks);
        for(var group:groups) {
            var curves=new TreeMap<String,String>();var guards=new TreeMap<String,String>();
            for(String bone:rig==null?group.bones:group==Group.ALL?rig.sampledBones():rig.groupBones(group.bones)) {
                var original=source(replay,bone);
                guards.put(bone,guard(original,strip.startTick()+editStart,strip.startTick()+editEnd));
                KeyframeChannel<PoseTransform> captured=original;
                if(!bbs && adopted.bones().contains(bone)) {
                    captured=new KeyframeChannel<>(TrackId.bone("",bone).toKey(),KeyframeFactories.POSE_TRANSFORM);
                    for(var frame:adopted.frames())MotionWriter.importedKey(captured,(float)strip.startTick()+frame.tick(),MotionWriter.pose(frame.bones().get(bone)),false);
                }
                curves.put(bone,pack(captured.toData()));
            }
            // Recapturing replaces only the selected part; retain snapshots outside it.
            var previous=new ArrayList<>(result);result.clear();
            for(var lock:previous) {
                if(lock.group!=group||lock.end<=editStart||lock.start>=editEnd){result.add(lock);continue;}
                if(lock.start<editStart)result.add(part(lock,lock.start,editStart));
                if(lock.end>editEnd)result.add(part(lock,editEnd,lock.end));
            }
            result.add(new Lock(UUID.randomUUID().toString(),group,editStart,editEnd,film,replay.getId(),strip.id(),form.model.get(),
                RigProfiles.hash(form),bbs?"bbs-tracks":"adopted-motion",curves,guards,strip.startTick(),
                bbs && group.bones.contains("Move_X") && replay instanceof KimodoReplayAccess access && !access.kimodo$root().isEmpty()?pack(access.kimodo$root().toData()):"",rig));
        }
        if(groups.size()==1 && groups.contains(Group.ALL))return new LimbFreeze(editStart,editEnd,seamTicks,locks,result.get(result.size()-1));
        return new LimbFreeze(editStart,editEnd,seamTicks,result,reference);
    }
    LimbFreeze captureReference(Replay replay,KimodoTimelineModel.PromptStrip strip,String film,boolean bbs) {
        var captured=new LimbFreeze(0,strip.endTick()-strip.startTick(),seamTicks,List.of()).capture(replay,strip,film,List.of(Group.ALL),bbs);
        return new LimbFreeze(editStart,editEnd,seamTicks,locks,captured.reference);
    }
    void verify(Replay replay,KimodoTimelineModel.PromptStrip strip,String film) {
        if(reference==null || editEnd>strip.endTick()-strip.startTick())throw new IllegalArgumentException("请重新捕获选区参考动作");
        if(!(replay.form.get() instanceof ModelForm form))throw new IllegalArgumentException("Root ModelForm required");
        KimodoControls.validateFreeze(replay);
        var all=new ArrayList<>(locks);if(reference!=null)all.add(reference);
        for(var lock:all) {
            if(!lock.film.equals(film) || !lock.actor.equals(replay.getId()) || !lock.strip.equals(strip.id()) || !lock.model.equals(form.model.get())
                || lock.origin!=strip.startTick() || lock.end>strip.endTick()-strip.startTick()
                || !lock.profile.equals(RigProfiles.hash(form)))throw new IllegalArgumentException("冻结来源的影片、人物或骨架已变更，请解冻并重新捕获");
            if(lock.source.equals("bbs-tracks"))for(String bone:lock.curves.keySet())for(var r:verifiedRanges(lock,bone,strip.endTick()-strip.startTick()))if(r[1]>=r[0]) {
                if(!guard(channel(bone,lock.curves.get(bone)),lock.origin+r[0],lock.origin+r[1]).equals(guard(source(replay,bone),lock.origin+r[0],lock.origin+r[1])))
                    throw new IllegalArgumentException("受保护 BBS 曲线已修改，请解冻并重新捕获："+bone);
                if(bone.equals(lock.rootBone()) && lock.root.isBlank() && replay instanceof KimodoReplayAccess access && !access.kimodo$root().isEmpty())
                    throw new IllegalArgumentException("捕获后新增了独立根轨道，请重新捕获根运动");
                if(bone.equals(lock.rootBone()) && !lock.root.isBlank() && replay instanceof KimodoReplayAccess access
                    && !guard(channel(bone,lock.root),lock.origin+r[0],lock.origin+r[1]).equals(guard(access.kimodo$root(),lock.origin+r[0],lock.origin+r[1])))
                    throw new IllegalArgumentException("受保护根节点已修改，请重新捕获");
            }
        }
    }
    /** Explicit limb snapshots take precedence over the outside-selection reference. */
    List<double[]> verifiedRanges(Lock lock,String bone,double length) {
        if(lock!=reference)return List.of(new double[]{lock.start,lock.end});
        List<double[]> ranges=List.of(new double[]{0,editStart},new double[]{editEnd,length});
        for(var explicit:locks)if(explicit.bones().contains(bone)) {
            var next=new ArrayList<double[]>();
            for(var r:ranges) {
                if(explicit.end<r[0]||explicit.start>r[1]){next.add(r);continue;}
                // BBS evaluates floats; exclude both closed explicit endpoints without rounding a tick.
                double a=Math.nextDown((float)(explicit.origin+explicit.start))-explicit.origin;
                double b=Math.nextUp((float)(explicit.origin+explicit.end))-explicit.origin;
                if(a>=r[0])next.add(new double[]{r[0],Math.min(a,r[1])});
                if(b<=r[1])next.add(new double[]{Math.max(b,r[0]),r[1]});
            }
            ranges=next;
        }
        return ranges;
    }
    private static final Map<String,KeyframeChannel<PoseTransform>> CACHE=Collections.synchronizedMap(new LinkedHashMap<>(128,.75F,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,KeyframeChannel<PoseTransform>> entry){return size()>128;}
    });
    private static KeyframeChannel<PoseTransform> sampled(String bone,String packed) {return CACHE.computeIfAbsent(packed,key -> channel(bone,key));}
    PoseTransform frozen(String bone,double tick) {
        Lock chosen=null;
        // Playback and authored keys use absolute float ticks. Compare in that same
        // domain so e.g. 12.1F remains the closed endpoint of a 12.1 selection.
        if(reference!=null && ((float)(reference.origin+tick)<=(float)(reference.origin+editStart)
            ||(float)(reference.origin+tick)>=(float)(reference.origin+editEnd)))chosen=reference;
        for(var l:locks)if(l.curves.containsKey(bone)&&(float)(l.origin+tick)>=(float)(l.origin+l.start)
            &&(float)(l.origin+tick)<=(float)(l.origin+l.end)
            &&(chosen==null||chosen==reference||l.start>=chosen.start))chosen=l;
        if(chosen==null||!chosen.curves.containsKey(bone))return null;
        var value=(PoseTransform)sampled(bone,chosen.curves.get(bone)).interpolate((float)(chosen.origin+tick)).copy();
        if(bone.equals(chosen.rootBone())&&!chosen.root.isBlank()) {var root=sampled(bone,chosen.root).interpolate((float)(chosen.origin+tick));value.translate.x=root.translate.x;value.translate.z=root.translate.z;}
        return value;
    }
    private static MotionClip.Value localValue(RigProfile rig, String bone, PoseTransform pose) {
        var q = RigProfiles.rotation(rig,bone,pose).normalize();
        return new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},
            new float[]{pose.translate.x,pose.translate.y,pose.translate.z},
            new float[]{pose.scale.x,pose.scale.y,pose.scale.z});
    }

    /** Store the protected local values in the adopted clip as well as the live preview.
     * This keeps hands, feet and auxiliary channels intact when the mask is later removed. */
    MotionClip restoreTarget(MotionClip clip) {
        var frames = new ArrayList<MotionClip.Frame>(clip.frames().size());
        var bones = clip.bones();
        for (var frame : clip.frames()) {
            var values = new LinkedHashMap<>(frame.bones());
            for (String bone : bones) {
                var pose = frozen(bone, frame.tick());
                if (pose == null) continue;
                values.put(bone,localValue(clip.profile(),bone,pose));
            }
            frames.add(new MotionClip.Frame(frame.tick(),Map.copyOf(values),frame.soma()));
        }
        return new MotionClip(clip.bind(),List.copyOf(frames),clip.source(),clip.sourceHash(),
            clip.continuation(),clip.editRange(),clip.fullBodyKeyTicks(),clip.profile());
    }

    /** Restore the exact target evaluator after ordinary generation/bake preparation. */
    void protect(FormProperties prepared,KimodoTimelineModel.PromptStrip strip) {
        if(reference==null)throw new IllegalArgumentException("请先捕获选区外的参考动作");
        for(String bone:reference.bones()) {
            var id=TrackId.bone("",bone);KeyframeChannel<PoseTransform> generated=prepared.get(id);
            if(generated==null)throw new IllegalArgumentException("Missing generated target channel: "+bone);
            var target=new RangeChannel<PoseTransform>(id.toKey(),KeyframeFactories.POSE_TRANSFORM);
            target.fromData(generated.toData().copy());
            var all=new ArrayList<>(locks);all.add(0,reference);
            var sources=new ArrayList<KeyframeChannel<PoseTransform>>();var intervals=new ArrayList<float[]>();
            for(var lock:all)if(lock.bones().contains(bone)) {
                var ranges=lock==reference?List.of(new double[]{0,editStart},new double[]{editEnd,strip.endTick()-strip.startTick()}):List.of(new double[]{lock.start,lock.end});
                var captured=channel(bone,lock.curves.get(bone));
                for(var r:ranges) {
                    float a=(float)(strip.startTick()+r[0]),b=(float)(strip.startTick()+r[1]);
                    for(int i=target.getKeyframes().size()-1;i>=0;i--) {float t=target.get(i).getTick();if(t>=a&&t<=b)target.remove(i);}
                    for(var k:captured.getKeyframes())if(k.getTick()>=a&&k.getTick()<=b) {var copy=new mchorse.bbs_mod.utils.keyframes.Keyframe<PoseTransform>("",KeyframeFactories.POSE_TRANSFORM);copy.fromData(k.toData().copy());target.add(copy);}
                    target.sort();sources.add(captured);intervals.add(new float[]{a,b});
                }
            }
            // BBS skips an empty channel before evaluating it. Keep one visible support key
            // when a protected interval has no authored keys within the strip.
            if(target.isEmpty()&&!sources.isEmpty())MotionWriter.importedKey(target,intervals.get(0)[0],
                (PoseTransform)sources.get(0).interpolate(intervals.get(0)[0]).copy(),false);
            for(int i=0;i<sources.size();i++)target.keep(sources.get(i),intervals.get(i)[0],intervals.get(i)[1]);
            prepared.put(id,target);
        }
    }
    /** Fully protected ranges are valid previews, without sending a contradictory AI request. */
    MotionClip snapshot(double length) {
        if(reference==null)throw new IllegalArgumentException("请先捕获参考动作");
        var times=new TreeSet<Float>();int count=EditorRangeTiming.modelFrames(length/20);
        for(int i=0;i<count;i++)times.add((float)(length*i/(count-1)));
        var all=new ArrayList<>(locks);all.add(reference);
        times.add((float)editStart);times.add((float)editEnd);
        for(var lock:locks){times.add((float)lock.start);times.add((float)lock.end);}
        for(var lock:all)for(var entry:lock.curves.entrySet())for(var key:sampled(entry.getKey(),entry.getValue()).getKeyframes()) {
            float tick=(float)(key.getTick()-reference.origin);if(tick>=0&&tick<=length)times.add(tick);
        }
        var frames=new ArrayList<MotionClip.Frame>();
        for(float tick:times){var values=new LinkedHashMap<String,MotionClip.Value>();for(String bone:reference.bones()) {
            var v=frozen(bone,tick);if(v==null)v=(PoseTransform)sampled(bone,reference.curves.get(bone)).interpolate((float)(reference.origin+tick)).copy();
            values.put(bone,localValue(reference.rig,bone,v));
        }frames.add(new MotionClip.Frame(tick,values));}
        var bind=reference.rig==null?MotionClip.baseline():RigProfiles.retarget(reference.rig,new MotionClip(MotionClip.baseline(),List.of(),"bind")).bind();
        return new MotionClip(bind,frames,"frozen-local-snapshot","",null,null,List.of(),reference.rig);
    }
    JsonObject request(Replay replay,KimodoTimelineModel.PromptStrip strip) {
        if(reference==null)throw new IllegalArgumentException("请先捕获参考动作");
        double length=strip.endTick()-strip.startTick();var times=new TreeSet<Double>();
        int last=EditorRangeTiming.modelFrames(length/20)-1;
        for(int i=0;i<=last;i++)times.add(length*i/last);
        times.add(editStart);times.add(editEnd);for(var l:locks){times.add(l.start);times.add(l.end);}
        var out=new JsonObject();out.addProperty("schema","bbs-kimodo-local-protection/1");out.addProperty("seam_ticks",seamTicks);
        var frames=new JsonArray();
        var channels=new TreeMap<String,KeyframeChannel<PoseTransform>>();for(var b:reference.curves.keySet())channels.put(b,channel(b,reference.curves.get(b)));
        for(var lock:locks)for(var entry:lock.curves.entrySet())for(var key:sampled(entry.getKey(),entry.getValue()).getKeyframes()) {
            double t=key.getTick()-strip.startTick();if(t>=0&&t<=length)times.add(t);
        }
        for(var c:channels.values())for(var key:c.getKeyframes()){double t=key.getTick()-strip.startTick();if(t>=0&&t<=length)times.add(t);}
        var roots=new ArrayList<Lock>(locks);roots.add(reference);
        for(var lock:roots)if(!lock.root.isBlank())for(var key:sampled("Move_X",lock.root).getKeyframes()) {
            double t=key.getTick()-strip.startTick();if(t>=0&&t<=length)times.add(t);
        }
        for(double tick:times) {
            var target = new LinkedHashMap<String,MotionClip.Value>();
            for(String bone:reference.curves.keySet()) {
                var v=frozen(bone,tick);if(v==null) {
                    v=(PoseTransform)channels.get(bone).interpolate((float)(strip.startTick()+tick)).copy();
                    if(bone.equals(reference.rootBone())&&!reference.root.isBlank()) {var root=sampled(bone,reference.root).interpolate((float)(strip.startTick()+tick));v.translate.x=root.translate.x;v.translate.z=root.translate.z;}
                }
                target.put(bone,localValue(reference.rig,bone,v));
            }
            // Only the twelve canonical channels belong in the Bridge protection mask.
            // BBS retains the complete local curves for the mapped rig.
            var canonical = reference.rig==null ? target : RigRetarget.inverse(reference.rig,target);
            var frame = MotionContinuation.jsonCanonicalSample(canonical);
            frame.addProperty("tick",tick);
            frames.add(frame);
        }
        out.add("reference",frames);var windows=new JsonObject();
        for(String bone:MotionClip.BONES) {var ranges=new JsonArray();String target=reference.rig==null?bone:reference.rig.last(bone);
            // Absent target joints have no authored curve to freeze. Keep canonical inference
            // editable inside the selection, without querying immutable sets with null.
            var editable=target==null?List.of(new double[]{editStart,editEnd}):editable(target);
            for(var r:editable){var pair=new JsonArray();pair.add(r[0]);pair.add(r[1]);ranges.add(pair);}windows.add(bone,ranges);}
        out.add("windows",windows);return out;
    }
    /** Join selected strips without dropping masks on any member. Shared boundaries use the right strip. */
    static JsonObject request(Replay replay,List<KimodoTimelineModel.PromptStrip> strips,String film) {
        if(strips.stream().noneMatch(s -> s.freeze()!=null))return null;
        double seam=strips.stream().filter(s -> s.freeze()!=null).findFirst().orElseThrow().freeze().seamTicks;
        if(strips.stream().anyMatch(s -> s.freeze()!=null && s.freeze().seamTicks!=seam))throw new IllegalArgumentException("联合生成的冻结接缝长度须一致");
        var frames=new TreeMap<Double,JsonObject>();var windows=new JsonObject();for(var b:MotionClip.BONES)windows.add(b,new JsonArray());
        double origin=strips.get(0).startTick();
        for(var strip:strips) {
            var freeze=strip.freeze();
            if(freeze==null)freeze=empty(strip.endTick()-strip.startTick()).captureReference(replay,strip,film,true);
            else freeze.verify(replay,strip,film);
            var part=freeze.request(replay,strip);double offset=strip.startTick()-origin;
            for(var raw:part.getAsJsonArray("reference")) {var frame=raw.getAsJsonObject();double tick=offset+frame.get("tick").getAsDouble();frame.addProperty("tick",tick);frames.put(tick,frame);}
            for(var bone:MotionClip.BONES)for(var raw:part.getAsJsonObject("windows").getAsJsonArray(bone)) {
                var r=raw.getAsJsonArray();var pair=new JsonArray();pair.add(offset+r.get(0).getAsDouble());pair.add(offset+r.get(1).getAsDouble());windows.getAsJsonArray(bone).add(pair);
            }
        }
        var result=new JsonObject();result.addProperty("schema","bbs-kimodo-local-protection/1");result.addProperty("seam_ticks",seam);
        var reference=new JsonArray();frames.values().forEach(reference::add);result.add("reference",reference);result.add("windows",windows);return result;
    }
    JsonObject json() {var out=new Gson().toJsonTree(this).getAsJsonObject();out.addProperty("schema",SCHEMA);return out;}
    static LimbFreeze parse(JsonObject data) {
        fields(data,Set.of("schema","editStart","editEnd","seamTicks","locks","reference"));
        string(data,"schema");
        if(!SCHEMA.equals(data.get("schema").getAsString()))throw new IllegalArgumentException("Unsupported limb freeze schema");
        for(String key:List.of("editStart","editEnd","seamTicks"))number(data,key);
        if(!data.has("locks")||!data.get("locks").isJsonArray()||data.getAsJsonArray("locks").size()>256)throw new IllegalArgumentException("Invalid saved freeze locks");
        for(var lock:data.getAsJsonArray("locks"))checkLock(lock);
        if(data.has("reference")&&!data.get("reference").isJsonNull())checkLock(data.get("reference"));
        return new Gson().fromJson(data,LimbFreeze.class);
    }
    private static void checkLock(JsonElement raw) {
        if(!raw.isJsonObject())throw new IllegalArgumentException("Invalid freeze snapshot");
        var data=raw.getAsJsonObject();
        fields(data,Set.of("id","group","start","end","film","actor","strip","model","profile","source","curves","guards","origin","root","rig"));
        if(data.has("rig")&&!data.get("rig").isJsonNull())RigProfile.parse(data.getAsJsonObject("rig")).requireComplete();
        for(String key:List.of("id","group","film","actor","strip","model","profile","source","root"))string(data,key);
        for(String key:List.of("start","end","origin"))number(data,key);
        for(String key:List.of("curves","guards")) {
            if(!data.has(key)||!data.get(key).isJsonObject())throw new IllegalArgumentException("Invalid freeze channel map");
            var map=data.getAsJsonObject(key);if(map.size()>1024)throw new IllegalArgumentException("Invalid freeze channels");
            for(String bone:map.keySet()){string(map,bone);if(map.get(bone).getAsString().length()>8*1024*1024)throw new IllegalArgumentException("Freeze channel too large");}
        }
    }
    private static void fields(JsonObject data,Set<String> allowed) {
        if(!allowed.containsAll(data.keySet()))throw new IllegalArgumentException("Unknown freeze field");
    }
    private static void string(JsonObject data,String key) {
        if(!data.has(key)||!data.get(key).isJsonPrimitive()||!data.getAsJsonPrimitive(key).isString())throw new IllegalArgumentException("Invalid freeze string: "+key);
    }
    private static void number(JsonObject data,String key) {
        if(!data.has(key)||!data.get(key).isJsonPrimitive()||!data.getAsJsonPrimitive(key).isNumber()||!Double.isFinite(data.get(key).getAsDouble()))throw new IllegalArgumentException("Invalid freeze number: "+key);
    }

}
