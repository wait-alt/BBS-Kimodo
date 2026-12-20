package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import java.util.*;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackKind;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.keyframes.Keyframe;

/** A view of authored inputs. The stored candidate is already in the target model's local axes. */
final class KimodoConstraints {
    static final int POSE=0xff50e49b, ROOT=0xff58aaff, FROZEN=0xffcb87ff, OFF=0xff949aa8, WARNING=0xffffc857;

    record View(List<KimodoTimelineModel.PromptStrip> strips, boolean poses, boolean roots) {
        boolean contains(double tick) {
            return !strips.isEmpty() && tick>=strips.get(0).startTick() && tick<=strips.get(strips.size()-1).endTick();
        }

        Set<String> frozen(double tick) {
            var result = new LinkedHashSet<String>();
            for (var strip : strips) {
                var freeze = strip.freeze();
                if (freeze == null || tick < strip.startTick() || tick > strip.endTick()) continue;
                float time = (float)tick;
                for (var lock : freeze.locks()) {
                    if (time >= (float)(strip.startTick()+lock.start()) && time <= (float)(strip.startTick()+lock.end()))
                        result.addAll(lock.curves().keySet());
                }
                if (freeze.reference()!=null && (time <= (float)(strip.startTick()+freeze.editStart())
                        || time >= (float)(strip.startTick()+freeze.editEnd())))
                    result.addAll(freeze.reference().curves().keySet());
            }
            return result;
        }

        Set<Float> collisions(List<Double> ticks) {
            if (strips.isEmpty()) return Set.of();
            double start = strips.get(0).startTick(), end = strips.get(strips.size()-1).endTick();
            if (!EditorRangeTiming.isGenerationDuration((end-start)/20D)) return Set.of();
            int last = EditorRangeTiming.modelFrames((end-start)/20D)-1;
            var best = new HashMap<Integer,Double>();
            var extra = new HashSet<Float>();
            for (double tick : ticks) {
                if (!contains(tick)) continue;
                int frame = NativeGenerationConditions.frameIndex(tick,start,end,last);
                Double previous = best.putIfAbsent(frame,tick);
                if (previous == null) continue;
                if (NativeGenerationConditions.closerToFrame(tick,previous,start,end,frame,last)) {
                    extra.add(previous.floatValue());
                    best.put(frame,tick);
                } else extra.add((float)tick);
            }
            return extra;
        }

        int color(double tick, boolean root, boolean collision) {
            if (!contains(tick) || !(root ? roots : poses)) return OFF;
            if (collision) return WARNING;
            return root ? ROOT : POSE;
        }
    }

    static String summary(JsonObject request) {
        int poses=0, roots=0;
        var joints = new HashSet<String>();
        for (var value : request.getAsJsonArray("samples")) {
            var sample = value.getAsJsonObject();
            if (sample.get("root").getAsBoolean()) roots++;
            if (!sample.get("pose").getAsBoolean()) continue;
            poses++;
            for (var semantic : sample.getAsJsonArray("pose_semantics"))
                joints.add(RigSemantics.source(semantic.getAsString()));
            if (sample.has("pose_soma")) joints.addAll(sample.getAsJsonObject("pose_soma").keySet());
        }
        return "姿势 " + poses + " 帧 · 根轨迹 " + roots + " 帧 · 旋转 " + joints.size() + " 关节"
            + (request.has("local_protection") ? " · 局部保护" : "");
    }

    static String role(RigProfile profile, String bone) {
        if (profile == null) return RigSemantics.source(bone);
        for (var entry : profile.mapping().entrySet())
            if (entry.getValue().contains(bone)) return RigSemantics.source(entry.getKey());
        return "跟随辅助骨";
    }

    static String hint(Replay replay, double tick, boolean root, int color, View view) {
        String state = color == OFF ? "未选中或已关闭" : color == WARNING ? "同一模型帧，仅精确写回" : "参与生成";
        if (root) return "根轨迹 · " + tick + " tick · " + state;
        if (!(replay.form.get() instanceof ModelForm form)) return state;
        var frozen = view.frozen(tick);
        var mapped = RigProfiles.channels(form);
        var names = new ArrayList<String>();
        for (var entry : replay.properties.tracks.entrySet()) {
            var id = entry.getKey();
            if (id == null || id.kind()!=TrackKind.BONE || !id.formPath().isEmpty() || !mapped.contains(id.subject())) continue;
            for (Object value : entry.getValue().getKeyframes()) {
                if (value instanceof Keyframe<?> key && key.getTick()==(float)tick
                        && !KimodoTimelineOverlay.isUneditedGenerated(replay,id.subject(),key)) {
                    names.add(id.subject()+" → "+role(RigProfiles.configured(form),id.subject())
                        +(frozen.contains(id.subject()) ? "（冻结）" : ""));
                    break;
                }
            }
        }
        return "全身姿势 · " + tick + " tick · " + state + " · " + String.join("、",names.stream().limit(2).toList())
            + (names.size()>2 ? " 等 "+names.size()+" 条轨道" : "");
    }

    static double angle(float[] a, float[] b) {
        double dot=0, aa=0, bb=0;
        for (int i=0;i<4;i++) {
            dot+=(double)a[i]*b[i];
            aa+=(double)a[i]*a[i];
            bb+=(double)b[i]*b[i];
        }
        return Math.toDegrees(2*Math.acos(Math.min(1,Math.abs(dot)/Math.sqrt(aa*bb))));
    }

    record Input(float tick, Map<String,MotionClip.Value> bones, float[] root, Set<String> frozen) {}
    record Audit(String heading, List<Input> inputs, Map<String,String> names, String root, RigProfile profile, String motion,
                 double start, double length, List<String> notes) {
        String report() {
            StringBuilder text = new StringBuilder(heading).append('\n');
            for (String note : notes) text.append(note).append('\n');
            MotionClip clip = motion.isBlank() ? null : MotionClip.parse(motion);
            if (clip != null && !Objects.equals(clip.profile(), profile)) {
                text.append("已采用动作与当前骨架映射不同，跳过偏差比较。\n");
                clip = null;
            } else if (clip != null) {
                clip = KimodoStoredMotion.fit(clip,length);
                text.append("偏差为当前关键帧与已采用动作的局部旋转夹角，根轨迹按 XZ 平面计算。\n");
            } else text.append("尚未采用动作，以下为当前输入。\n");
            for (Input input : inputs) {
                var frame = clip == null ? null : MotionClipSampler.sample(clip,(float)(input.tick()-start));
                text.append("\n").append(input.tick()).append(" tick\n");
                if (input.root()!=null) {
                    text.append("根轨迹");
                    if (frame!=null && frame.bones().containsKey(root)) {
                        float[] t=frame.bones().get(root).t();
                        text.append(String.format(Locale.ROOT,"  %.3f px",Math.hypot(t[0]-input.root()[0],t[2]-input.root()[1])));
                    }
                    text.append('\n');
                }
                for (var entry : input.bones().entrySet()) {
                    String bone = entry.getKey();
                    if (!names.containsKey(bone)) continue;
                    text.append(bone).append(" → ").append(names.get(bone));
                    if (input.frozen().contains(bone)) text.append(" · 冻结");
                    if (frame!=null) {
                        var actual=frame.bones().get(bone);
                        text.append(actual==null ? " · 缺少输出" : String.format(Locale.ROOT,"  %.3f°",angle(entry.getValue().q(),actual.q())));
                    }
                    text.append('\n');
                }
            }
            return text.toString();
        }
    }

    static Audit capture(Replay replay, KimodoTimelineModel.PromptStrip strip, boolean poses, boolean roots) {
        if (!(replay.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("请选择模型角色");
        var view = new View(List.of(strip),poses,roots);
        var profile = RigProfiles.resolve(form);
        Map<String,String> names = new TreeMap<>();
        for (String bone : RigProfiles.channels(form)) names.put(bone,role(profile,bone));
        var notes = new ArrayList<String>();
        if (profile!=null) notes.addAll(profile.diagnostics());
        if (!poses) notes.add("全身姿势条件已关闭");
        if (!roots) notes.add("根轨迹条件已关闭");
        var unmapped = new TreeSet<String>();
        for (var entry : replay.properties.tracks.entrySet()) {
            var id=entry.getKey();
            if (id==null || id.kind()!=TrackKind.BONE || !id.formPath().isEmpty() || names.containsKey(id.subject())) continue;
            for (Object raw : entry.getValue().getKeyframes()) {
                if (raw instanceof Keyframe<?> key && view.contains(key.getTick())) {
                    unmapped.add(id.subject());
                    break;
                }
            }
        }
        if (!unmapped.isEmpty()) notes.add("有关键帧但未映射的轨道 · "+String.join("、",unmapped));
        var poseTimes=poses ? KimodoTimelineOverlay.mappedKeyTimes(replay) : List.<Double>of();
        var rootTimes=roots ? KimodoTimelineOverlay.rootKeyTimes(replay) : List.<Double>of();
        var poseSet=new TreeSet<Float>();
        var rootSet=new TreeSet<Float>();
        for (double t:poseTimes) if (view.contains(t)) poseSet.add((float)t);
        for (double t:rootTimes) if (view.contains(t)) rootSet.add((float)t);
        var extraPoses = new TreeSet<>(view.collisions(poseTimes));
        var extraRoots = new TreeSet<>(view.collisions(rootTimes));
        if (!extraPoses.isEmpty()) notes.add("同一模型帧中仅做精确写回的姿势 · "+extraPoses);
        if (!extraRoots.isEmpty()) notes.add("同一模型帧中仅做精确写回的根轨迹 · "+extraRoots);
        if (strip.freeze()!=null) for (var lock:strip.freeze().locks())
            notes.add("冻结 · "+lock.group().label+" · "+(strip.startTick()+lock.start())+"–"+(strip.startTick()+lock.end())+" tick");
        var ticks=new TreeSet<>(poseSet);
        ticks.addAll(rootSet);
        float[] times=new float[ticks.size()];
        int i=0;
        for (float tick:ticks) times[i++]=tick;
        var sampled = poseSet.isEmpty() ? List.<Map<String,MotionClip.Value>>of()
            : MotionContinuation.sampleTarget(form,replay.properties,times);
        var inputs = new ArrayList<Input>();
        for (i=0;i<times.length;i++) {
            float tick=times[i];
            var root=rootSet.contains(tick) ? KimodoRootNodes.sample(replay,tick) : null;
            inputs.add(new Input(tick, poseSet.contains(tick) ? sampled.get(i) : Map.of(),
                root==null ? null : new float[]{root.translate.x,root.translate.z},view.frozen(tick)));
        }
        String heading = "当前条带 · 姿势 "+poseSet.size()+" 帧 · 根轨迹 "+rootSet.size()+" 帧 · 映射 "+names.size()+" 根骨骼";
        return new Audit(heading,inputs,names,RigProfiles.rootName(form),profile,strip.motionJson(),
            strip.startTick(),strip.endTick()-strip.startTick(),notes);
    }
}
