package com.waitye.bbskimodo;

import com.google.gson.*;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Strict wire format parser. All validation precedes timeline edits. */
public record MotionClip(Map<String, Bind> bind, List<Frame> frames, String source, String sourceHash, Continuation continuation, EditRange editRange, List<Float> fullBodyKeyTicks, RigProfile profile) {
    public MotionClip(Map<String,Bind> bind,List<Frame> frames,String source,String sourceHash,Continuation continuation,EditRange editRange,List<Float> fullBodyKeyTicks) {
        this(bind,frames,source,sourceHash,continuation,editRange,fullBodyKeyTicks,null);
    }
    public Set<String> bones(){return profile==null?BONES:profile.targetBones();}
    public MotionClip(Map<String, Bind> bind,List<Frame> frames,String source,String sourceHash,Continuation continuation,EditRange editRange) {
        this(bind,frames,source,sourceHash,continuation,editRange,List.of());
    }
    public MotionClip forTarget(boolean followSource) {
        return followSource || editRange == null ? this : new MotionClip(bind,frames,source,sourceHash,continuation,null,fullBodyKeyTicks,profile);
    }
    /** Library actions are reusable; their original generation snapshot belongs to another edit. */
    public MotionClip forLibrary() {
        return new MotionClip(bind,frames,source,"",null,null,fullBodyKeyTicks,profile);
    }
    public MotionClip(Map<String, Bind> bind,List<Frame> frames,String source,String sourceHash,Continuation continuation) {
        this(bind,frames,source,sourceHash,continuation,null);
    }
    public record EditRange(String importId,String filmId,String actorId,int start,int end,String hash,String projectId,int revision) {}
    public MotionClip(Map<String, Bind> bind, List<Frame> frames, String source) { this(bind, frames, source, "", null); }
    public record Continuation(String snapshotHash, float join, double rootDistance, double fitError, double rotationStep, double transitionSeconds, int transitionFrames) {
        public Continuation(String snapshotHash, float join, double rootDistance, double fitError, double rotationStep) {
            this(snapshotHash, join, rootDistance, fitError, rotationStep, 10D / 30D, 10);
        }
        public Continuation(String snapshotHash, float join, double rootDistance, double fitError) {
            this(snapshotHash, join, rootDistance, fitError, 0);
        }
    }
    public static final Set<String> BONES = Set.of("Move_X", "torso_lower", "torso", "head",
        "left_arm", "left_elbow", "right_arm", "right_elbow", "left_leg", "left_knee", "right_leg", "right_knee");
    public record Bind(String parent, float[] origin, float[] rotate) {}
    /** Scale is a BBS local channel, optional in older motion payloads. */
    public record Value(float[] q, float[] t, float[] s) {
        public Value(float[] q,float[] t) {this(q,t,new float[]{1,1,1});}
    }
    public record Frame(float tick, Map<String, Value> bones, Map<String,Value> soma) {
        public Frame(float tick,Map<String,Value> bones){this(tick,bones,Map.of());}
        public Frame {bones=Map.copyOf(bones);soma=soma==null?Map.of():Map.copyOf(soma);}
    }

    static Map<String, Bind> baseline() {
        try (var stream = MotionClip.class.getResourceAsStream("/assets/bbs-kimodo/star_rig.json")) {
            if (stream == null) throw new IllegalStateException("Packaged Star rig is missing");
            JsonObject bones = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
                .getAsJsonObject().getAsJsonObject("bones");
            return readBind(bones);
        } catch (IOException e) { throw new IllegalStateException("Cannot load Star rig", e); }
    }

    private static Map<String, Bind> readBind(JsonObject bones) {
        Map<String, Bind> result = new LinkedHashMap<>();
        for (var entry : bones.entrySet()) {
            JsonObject b = entry.getValue().getAsJsonObject();
            result.put(entry.getKey(), new Bind(b.get("parent").isJsonNull() ? null : b.get("parent").getAsString(),
                vector(b.getAsJsonArray("origin"), 3), vector(b.getAsJsonArray("rotate"), 3)));
        }
        return result;
    }

    public static MotionClip read(Path path) throws IOException {
        if (Files.size(path) > 256 * 1024 * 1024) throw new IllegalArgumentException("Motion exceeds 256 MB");
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static MotionClip parse(String text) {
        text = KimodoStoredMotion.unpack(text);
        JsonObject root = JsonParser.parseString(text).getAsJsonObject();
        boolean dynamic="bbs-kimodo-motion/2".equals(root.get("schema").getAsString());
        RigProfile profile=dynamic?RigProfile.parse(root.getAsJsonObject("profile")):null;
        if(profile!=null)profile.requireComplete();
        Set<String> motionBones=profile==null?BONES:profile.targetBones();
        if (!(dynamic && profile.hash().equals(root.get("rig").getAsString())) && (!"bbs-kimodo-motion/1".equals(root.get("schema").getAsString())
            || !"star-3.6-welded-thick".equals(root.get("rig").getAsString())))
            throw new IllegalArgumentException("Unsupported motion schema or Star rig");
        Map<String, Bind> bind = readBind(root.getAsJsonObject("bind"));
        Map<String, Bind> expected = profile==null?baseline():RigProfiles.retarget(profile,new MotionClip(baseline(),List.of(),"bind")).bind();
        if (!bind.keySet().equals(expected.keySet())) throw new IllegalArgumentException("Incomplete Star bind skeleton");
        for (String bone : expected.keySet()) {
            Bind actual = bind.get(bone), reference = expected.get(bone);
            if (!Objects.equals(actual.parent(), reference.parent()))
                throw new IllegalArgumentException("Invalid Star parent: " + bone);
            for (int i = 0; i < 3; i++) {
                if (Math.abs(actual.origin()[i] - reference.origin()[i]) > .001F
                    || Math.abs(actual.rotate()[i] - reference.rotate()[i]) > .001F)
                    throw new IllegalArgumentException("Invalid Star bind: " + bone);
            }
        }
        JsonArray input = root.getAsJsonArray("frames");
        if (input.size() < 2 || input.size() > EditorRangeTiming.MAX_MODEL_FRAMES)
            throw new IllegalArgumentException("Expected 2.." + EditorRangeTiming.MAX_MODEL_FRAMES + " frames");
        List<Frame> frames = new ArrayList<>();
        Map<String, float[]> previous = new HashMap<>();
        float last = -1;
        for (JsonElement item : input) {
            JsonObject frame = item.getAsJsonObject();
            float tick = finite(frame.get("tick").getAsFloat());
            if (tick <= last || tick > EditorRangeTiming.MAX_GENERATION_TICKS || (last == -1 && tick != 0))
                throw new IllegalArgumentException("Ticks must start at zero, increase, and end within " + EditorRangeTiming.MAX_GENERATION_TICKS);
            last = tick;
            Map<String, Value> values = new LinkedHashMap<>();
            for (var entry : frame.getAsJsonObject("bones").entrySet()) {
                if (!motionBones.contains(entry.getKey())) throw new IllegalArgumentException("Unknown motion bone");
                JsonObject value = entry.getValue().getAsJsonObject();
                float[] q = vector(value.getAsJsonArray("q"), 4);
                float[] t = vector(value.getAsJsonArray("t"), 3);
                double norm = 0;
                for (float component : q) norm += component * component;
                if (Math.abs(norm - 1) > .01) throw new IllegalArgumentException("Quaternion must be normalized");
                for (int i = 0; i < 4; i++) q[i] /= (float)Math.sqrt(norm);
                if (previous.containsKey(entry.getKey())) {
                    float dot = 0;
                    for (int i = 0; i < 4; i++) dot += q[i] * previous.get(entry.getKey())[i];
                    if (dot < 0) for (int i = 0; i < 4; i++) q[i] = -q[i];
                }
                previous.put(entry.getKey(), q);
                for (float component : t) if (Math.abs(component) > 4096) throw new IllegalArgumentException("Translation exceeds limit");
                float[] scale=value.has("s")?vector(value.getAsJsonArray("s"),3):new float[]{1,1,1};
                values.put(entry.getKey(), new Value(q, t, scale));
            }
            if (!values.keySet().equals(motionBones)) throw new IllegalArgumentException("Every frame must contain the profile's mapped motion bones");
            var soma=new LinkedHashMap<String,Value>();
            if(frame.has("soma")&&!frame.get("soma").isJsonNull())for(var e:frame.getAsJsonObject("soma").entrySet()) {
                if(!RigSemantics.REST.containsKey(e.getKey()))throw new IllegalArgumentException("Unknown SOMA joint");
                var v=e.getValue().getAsJsonObject();var q=vector(v.getAsJsonArray("q"),4);var t=vector(v.getAsJsonArray("t"),3);
                double norm=0;for(float c:q)norm+=c*c;if(Math.abs(norm-1)>.01)throw new IllegalArgumentException("Invalid SOMA quaternion");
                for(int i=0;i<4;i++)q[i]/=(float)Math.sqrt(norm);soma.put(e.getKey(),new Value(q,t));
            }
            frames.add(new Frame(tick, Map.copyOf(values),soma));
        }
        Continuation continuation = null;
        if (root.has("continuation")) {
            JsonObject c = root.getAsJsonObject("continuation");
            String hash = c.get("snapshot_sha256").getAsString();
            float join = finite(c.get("join_tick").getAsFloat());
            if (!hash.matches("[0-9a-f]{64}") || join < 0 || join > 1000000 || c.get("added_frames").getAsInt() != frames.size())
                throw new IllegalArgumentException("Invalid continuation metadata");
            // Appending follows the native model's 30 FPS grid regardless of bake density.
            for (int i = 0; i < frames.size(); i++)
                if (Math.abs(frames.get(i).tick() - i * 20F / 30F) > .0001F) throw new IllegalArgumentException("Invalid continuation frame grid");
            var report = c.getAsJsonObject("report");
            double angle = 0;
            if (report.has("join_rotation_delta_degrees")) {
                var deltas = report.getAsJsonObject("join_rotation_delta_degrees");
                if (!deltas.keySet().equals(BONES)) throw new IllegalArgumentException("Invalid continuation metadata");
                for (var delta : deltas.entrySet()) {
                    float step = finite(delta.getValue().getAsFloat());
                    if (step < 0 || step > 180.001F) throw new IllegalArgumentException("Invalid continuation metadata");
                    angle = Math.max(angle, step);
                }
            }
            double seconds = MotionContinuation.transitionSeconds(c);
            int transitionFrames = Math.min(10, frames.size());
            if (report.has("transition")) {
                var transition = report.get("transition");
                if (transition.isJsonNull()) transitionFrames = 0;
                else {
                    var t = transition.getAsJsonObject();
                    var count = t.get("frames");
                    if (count == null || !count.isJsonPrimitive() || !count.getAsJsonPrimitive().isNumber()
                        || !Double.isFinite(count.getAsDouble()) || count.getAsDouble() != count.getAsInt())
                        throw new IllegalArgumentException("Invalid continuation metadata");
                    transitionFrames = count.getAsInt();
                    double effective = t.get("duration_seconds").getAsDouble();
                    if (transitionFrames < 0 || transitionFrames > frames.size() || transitionFrames > 60
                        || !Double.isFinite(effective) || Math.abs(effective - transitionFrames / 30D) > 1e-9
                        || c.has("transition_seconds") && (Math.abs(MotionContinuation.transitionSeconds(requestedTransition(t)) - seconds) > 1e-9
                            || transitionFrames != MotionContinuation.transitionFrames(seconds, frames.size())))
                        throw new IllegalArgumentException("Invalid continuation metadata");
                }
            } else if (c.has("transition_seconds")) throw new IllegalArgumentException("Invalid continuation metadata");
            continuation = new Continuation(hash, join, finite(report.get("join_root_distance_pixels").getAsFloat()),
                finite(report.get("max_rotation_error_degrees").getAsFloat()), angle, seconds, transitionFrames);
            if (continuation.rootDistance() < 0 || continuation.fitError() < 0)
                throw new IllegalArgumentException("Invalid continuation metadata");
        }
        String sourceHash = root.has("source_npz_sha256") ? root.get("source_npz_sha256").getAsString() : "";
        if (!sourceHash.isEmpty() && !sourceHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid source SHA256");
        EditRange range=null;
        if (root.has("edit_range")) {
            if (continuation!=null) throw new IllegalArgumentException("Range result cannot also be a continuation");
            var r=root.getAsJsonObject("edit_range");var s=r.getAsJsonObject("source");
            int start=integer(s.get("start_tick")),end=integer(s.get("end_tick"));
            int revision=integer(r.get("edit_revision"));
            String film=s.get("film_id").getAsString(),actor=s.get("actor_id").getAsString(),hash=s.get("range_sha256").getAsString();
            String identity=r.get("import_id").getAsString(),project=r.get("project_id").getAsString();
            if (!"bbs-kimodo-edit-range/1".equals(r.get("schema").getAsString())
                || !"fixed".equals(r.get("duration_policy").getAsString())
                || !"preserve-star".equals(r.get("endpoint_policy").getAsString())
                || !identity.matches("[0-9a-f]{32}") || !project.matches("[0-9a-f]{32}") || !hash.matches("[0-9a-f]{64}")
                || film.isBlank() || actor.isBlank() || film.length()>512 || actor.length()>512 || revision<1
                || start<0 || end>1000000 || end-start<10 || end-start>200
                || frames.size()!=(int)Math.floor((end-start)*1.5+.5)+1)
                throw new IllegalArgumentException("Invalid fixed range binding");
            for (String key:List.of("context_range","target_range")) {
                var pair=r.getAsJsonArray(key);
                if (pair.size()!=2 || integer(pair.get(0))!=start || integer(pair.get(1))!=end)
                    throw new IllegalArgumentException("Range context/target mismatch");
            }
            var pair=r.getAsJsonArray("project_range");
            if (pair.size()!=2 || integer(pair.get(0))<0 || integer(pair.get(1))>=1800 || integer(pair.get(1))-integer(pair.get(0))+1!=frames.size())
                throw new IllegalArgumentException("Invalid project range");
            for (int i=0;i<frames.size();i++)
                if (Math.abs(frames.get(i).tick()-(end-start)*(double)i/(frames.size()-1))>.0001)
                    throw new IllegalArgumentException("Fixed range time grid mismatch");
            range=new EditRange(identity,film,actor,start,end,hash,project,revision);
        }
        List<Float> keyTicks = new ArrayList<>();
        if(root.has("full_body_key_ticks")) {
            var ticks=root.getAsJsonArray("full_body_key_ticks");
            if(ticks.size()>EditorRangeTiming.MAX_MODEL_FRAMES) throw new IllegalArgumentException("Too many full-body keys");
            float previousTick=-1;
            for(var value:ticks) {
                if(!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
                    throw new IllegalArgumentException("Invalid full-body key time");
                float tick=finite(value.getAsFloat());
                if(tick<0 || tick>last || tick<=previousTick
                    || frames.stream().noneMatch(f->Math.abs(f.tick()-tick)<.0001F))
                    throw new IllegalArgumentException("Invalid full-body key time");
                previousTick=tick; keyTicks.add(tick);
            }
        }
        return new MotionClip(Map.copyOf(expected), List.copyOf(frames), root.get("source").getAsString(), sourceHash, continuation,range,List.copyOf(keyTicks),profile);
    }

    private static int integer(JsonElement value) {
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
            || !Double.isFinite(value.getAsDouble()) || value.getAsDouble()!=value.getAsInt())
            throw new IllegalArgumentException("Range times/revision must be integers");
        return value.getAsInt();
    }

    private static JsonObject requestedTransition(JsonObject t) {
        JsonObject result = new JsonObject();
        if (!t.has("requested_seconds")) throw new IllegalArgumentException("Invalid continuation metadata");
        result.add("transition_seconds", t.get("requested_seconds"));
        return result;
    }
    private static float[] vector(JsonArray array, int length) {
        if (array == null || array.size() != length) throw new IllegalArgumentException("Invalid vector size");
        float[] result = new float[length];
        for (int i = 0; i < length; i++) result[i] = finite(array.get(i).getAsFloat());
        return result;
    }
    private static float finite(float value) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException("Non-finite motion value");
        return value;
    }
}
