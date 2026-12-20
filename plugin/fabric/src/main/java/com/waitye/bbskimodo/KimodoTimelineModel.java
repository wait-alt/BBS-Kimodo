package com.waitye.bbskimodo;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Role-local native Kimodo timeline state. Prompt strips are metadata, while full-body markers are
 * derived from mapped bone key times and therefore are deliberately not stored as a BBS track.
 */
public final class KimodoTimelineModel {
    public static final int SCHEMA = 4;
    /** Metadata category used for generated per-bone keys so a strip can remove its own bake. */
    public static final String BAKED_NON_FULL_BODY = "baked_non_full_body";

    public enum GenerationState { NONE, QUEUED, RUNNING, READY, APPLIED, FAILED }
    public enum TrackView { FOUR_LIMBS, TWELVE_BONES }

    /** A generated non-full-body key written by one native strip application. */
    public record GeneratedKey(String bone, double tick, List<Float> q, List<Float> t, List<Float> s, String category) {
        public GeneratedKey {
            if (bone == null || bone.isBlank() || bone.length()>512 || !Double.isFinite(tick) || tick < 0
                || q == null || q.size() != 4 || t == null || t.size() != 3 || s==null || s.size()!=3
                || category == null || category.isBlank())
                throw new IllegalArgumentException("Invalid generated key record");
            q = List.copyOf(q); t = List.copyOf(t); s=List.copyOf(s); category = category.strip();
        }
        public GeneratedKey(String bone,double tick,List<Float> q,List<Float> t,String category) {this(bone,tick,q,t,List.of(1F,1F,1F),category);}
        public GeneratedKey(String bone, double tick, List<Float> q, List<Float> t) {
            this(bone, tick, q, t, BAKED_NON_FULL_BODY);
        }

        static boolean isBakedCategory(String category) {
            return category != null && category.startsWith("baked_");
        }
    }

    public record PromptStrip(double startTick, double endTick, String prompt,
                              GenerationState state, String resultVersion, List<GeneratedKey> generatedKeys, boolean previewEnabled,
                              String id, String motionJson, GenerationOptions options, CandidateBatch pending, LimbFreeze freeze) {
        public PromptStrip {
            if (!Double.isFinite(startTick) || !Double.isFinite(endTick) || startTick < 0 || endTick <= startTick)
                throw new IllegalArgumentException("Prompt strip must have finite non-negative bounds");
            prompt = prompt == null ? "" : prompt.strip();
            // Newly created strips may be blank until the user enters a prompt. Generation
            // validates the prompt when the request is submitted.
            state = state == null ? GenerationState.NONE : state;
            resultVersion = resultVersion == null ? "" : resultVersion;
            generatedKeys = generatedKeys == null ? List.of() : List.copyOf(generatedKeys);
            id = id == null || id.isBlank() ? java.util.UUID.randomUUID().toString() : id;
            motionJson = motionJson == null ? "" : motionJson;
        }
        public PromptStrip(double startTick,double endTick,String prompt,GenerationState state,String resultVersion,
                           List<GeneratedKey> generatedKeys,boolean previewEnabled,String id,String motionJson,GenerationOptions options,CandidateBatch pending) {
            this(startTick,endTick,prompt,state,resultVersion,generatedKeys,previewEnabled,id,motionJson,options,pending,null);
        }
        public PromptStrip withFreeze(LimbFreeze value) {return new PromptStrip(startTick,endTick,prompt,state,resultVersion,generatedKeys,previewEnabled,id,motionJson,options,null,value);}
        /** Existing constructors keep the pre-options request behavior. */
        public PromptStrip(double startTick, double endTick, String prompt, GenerationState state,
                           String resultVersion, List<GeneratedKey> generatedKeys, boolean previewEnabled, String id, String motionJson) {
            this(startTick,endTick,prompt,state,resultVersion,generatedKeys,previewEnabled,id,motionJson,null,null);
        }
        public PromptStrip(double startTick, double endTick, String prompt, GenerationState state,
                           String resultVersion, List<GeneratedKey> generatedKeys, boolean previewEnabled) {
            this(startTick,endTick,prompt,state,resultVersion,generatedKeys,previewEnabled,null,"");
        }
        public PromptStrip(double startTick, double endTick, String prompt, GenerationState state,
                           String resultVersion, List<GeneratedKey> generatedKeys) {
            this(startTick, endTick, prompt, state, resultVersion, generatedKeys, true);
        }
        public PromptStrip withPreviewEnabled(boolean value) {
            return new PromptStrip(startTick,endTick,prompt,state,resultVersion,generatedKeys,value,id,motionJson,options,pending,freeze);
        }
        public PromptStrip(double startTick, double endTick, String prompt) {
            this(startTick, endTick, prompt, GenerationState.NONE, "", List.of(),true,null,"",GenerationOptions.defaults(),null);
        }
        public PromptStrip withBounds(double start, double end) {
            if(freeze!=null && (start!=startTick || end!=endTick))
                throw new IllegalArgumentException("条带存在选区参考；请先在肢体冻结中清空再移动、裁切或缩放，以免改变原局部轨道");
            // Candidate source binding is no longer valid after a move/resize. Adopted motion
            // retains the established fit-to-strip behavior; pending candidates are discarded.
            return start == startTick && end == endTick ? this : new PromptStrip(start, end, prompt, state, resultVersion, generatedKeys, previewEnabled,id,motionJson,options,null);
        }
        public PromptStrip withPrompt(String value) {
            return prompt.equals(value == null ? "" : value.strip()) ? this : new PromptStrip(startTick, endTick, value, state, resultVersion, generatedKeys, previewEnabled,id,motionJson,options,pending,freeze);
        }
        public PromptStrip withResult(GenerationState next, String version) { return new PromptStrip(startTick, endTick, prompt, next, motionJson.isBlank() ? version : resultVersion, generatedKeys, previewEnabled,id,motionJson,options,pending,freeze); }
        public PromptStrip withGeneratedKeys(List<GeneratedKey> keys) { return new PromptStrip(startTick, endTick, prompt, state, resultVersion, keys, previewEnabled,id,motionJson,options,pending,freeze); }
        public PromptStrip withMotion(String json, String version) { return new PromptStrip(startTick,endTick,prompt,GenerationState.READY,version,generatedKeys,previewEnabled,id,json,options,pending,freeze); }
        public PromptStrip withOptions(GenerationOptions value) { return new PromptStrip(startTick,endTick,prompt,state,resultVersion,generatedKeys,previewEnabled,id,motionJson,value,pending,freeze); }
        public PromptStrip withPending(CandidateBatch value) { return new PromptStrip(startTick,endTick,prompt,state,resultVersion,generatedKeys,previewEnabled,id,motionJson,options,value,freeze); }
        public PromptStrip adoptCandidate() {
            if(pending==null || !pending.candidates().get(pending.selected()).usable()) throw new IllegalArgumentException("No usable candidate selected");
            return withMotion(pending.candidates().get(pending.selected()).motion(),pending.jobId()+"/"+pending.candidates().get(pending.selected()).id());
        }
    }

    private final List<PromptStrip> strips = new ArrayList<>();
    private KimodoTimeUnit displayUnit = KimodoTimeUnit.TICK;
    private TrackView trackView = TrackView.TWELVE_BONES;
    private final Set<Integer> selected = new LinkedHashSet<>();
    private int selectionAnchor = -1;

    public List<PromptStrip> strips() { return List.copyOf(strips); }
    public KimodoTimeUnit displayUnit() { return displayUnit; }
    public void displayUnit(KimodoTimeUnit unit) { displayUnit = unit == null ? KimodoTimeUnit.TICK : unit; }
    public TrackView trackView() { return trackView; }
    public void trackView(TrackView view) { trackView = view == null ? TrackView.TWELVE_BONES : view; }
    public Set<Integer> selected() { return Set.copyOf(selected); }

    public void replaceStrips(Collection<PromptStrip> values) {
        List<PromptStrip> copy = new ArrayList<>(values == null ? List.of() : values);
        copy.sort(Comparator.comparingDouble(PromptStrip::startTick));
        for (int i = 1; i < copy.size(); i++) {
            if (copy.get(i).startTick() < copy.get(i - 1).endTick())
                throw new IllegalArgumentException("Prompt strips cannot overlap");
        }
        strips.clear(); strips.addAll(copy); selected.clear(); selectionAnchor = -1;
    }

    /** Replace metadata while retaining selection for asynchronous generation state updates. */
    public void replaceStripsPreservingSelection(Collection<PromptStrip> values) {
        Set<String> old = selectedIds();
        String anchor = selectionAnchor >= 0 && selectionAnchor < strips.size() ? strips.get(selectionAnchor).id() : null;
        replaceStrips(values);
        for (int index = 0; index < strips.size(); index++) {
            if (old.contains(strips.get(index).id())) selected.add(index);
            if (strips.get(index).id().equals(anchor)) selectionAnchor = index;
        }
    }

    public Set<String> selectedIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (int index : selected) if (index >= 0 && index < strips.size()) ids.add(strips.get(index).id());
        return Set.copyOf(ids);
    }

    public void add(PromptStrip strip) {
        List<PromptStrip> copy = new ArrayList<>(strips); copy.add(strip); replaceStrips(copy);
    }

    /** Add a strip in the gap containing {@code tick}; a short gap is used in full rather than overlapped. */
    public int addAt(double tick, double preferredLength, String prompt) {
        if (!Double.isFinite(tick) || !Double.isFinite(preferredLength) || preferredLength < 1)
            throw new IllegalArgumentException("Prompt strip placement must use finite ticks");
        double anchor = Math.max(0, Math.rint(tick));
        int insertion = 0;
        while (insertion < strips.size() && strips.get(insertion).endTick() <= anchor) insertion++;
        double left = insertion == 0 ? 0 : strips.get(insertion - 1).endTick();
        double right = insertion == strips.size() ? Double.POSITIVE_INFINITY : strips.get(insertion).startTick();
        if (anchor < left || anchor > right || right - left < 1)
            throw new IllegalArgumentException("No free timeline space at this tick");
        double length = Double.isFinite(right) ? Math.min(preferredLength, right - left) : preferredLength;
        double start = Math.max(left, Math.min(anchor, right - length));
        PromptStrip strip = new PromptStrip(start, start + length, prompt);
        List<PromptStrip> copy = new ArrayList<>(strips); copy.add(strip); replaceStrips(copy);
        int index = strips.indexOf(strip);
        select(index, false);
        return index;
    }

    /** Move one strip while preserving its duration and preventing overlap with neighbours. */
    public boolean move(int index, double deltaTick) {
        if (index < 0 || index >= strips.size() || !Double.isFinite(deltaTick)) return false;
        PromptStrip current = strips.get(index);
        double min = index == 0 ? 0 : strips.get(index - 1).endTick();
        double maxStart = index + 1 == strips.size() ? Double.POSITIVE_INFINITY : strips.get(index + 1).startTick() - (current.endTick() - current.startTick());
        double targetStart = Math.max(min, Math.min(maxStart, current.startTick() + deltaTick));
        double delta = targetStart - current.startTick();
        if (Math.abs(delta) < 1e-9) return false;
        return updateBounds(index, current.startTick() + delta, current.endTick() + delta);
    }

    /** Resize a strip edge; the one-tick minimum keeps the strip selectable and serializable. */
    public boolean resize(int index, boolean leftEdge, double tick) {
        if (index < 0 || index >= strips.size() || !Double.isFinite(tick)) return false;
        PromptStrip current = strips.get(index);
        double start = current.startTick(), end = current.endTick();
        if (leftEdge) {
            double min = index == 0 ? 0 : strips.get(index - 1).endTick();
            start = Math.max(min, Math.min(end - 1, tick));
        } else {
            double max = index + 1 == strips.size() ? Double.POSITIVE_INFINITY : strips.get(index + 1).startTick();
            end = Math.min(max, Math.max(start + 1, tick));
        }
        return updateBounds(index, start, end);
    }

    private boolean updateBounds(int index, double start, double end) {
        PromptStrip old = strips.get(index);
        if (Math.abs(old.startTick() - start) < 1e-9 && Math.abs(old.endTick() - end) < 1e-9) return false;
        List<PromptStrip> copy = new ArrayList<>(strips);
        copy.set(index, old.withBounds(start, end));
        replaceStripsPreservingSelection(copy);
        return true;
    }

    public void select(int index, boolean extend) {
        if (index < 0 || index >= strips.size()) { selected.clear(); selectionAnchor = -1; return; }
        if (!extend) selected.clear();
        selected.add(index);
        selectionAnchor = index;
    }

    /** Compatibility entry point: Shift selects the whole range from the anchor. */
    public boolean selectAdjacent(int index, boolean extend) {
        return selectFromCanvas(index, false, extend, false);
    }

    public boolean selectFromCanvas(int index, boolean toggle, boolean range, boolean preserveSelected) {
        if (index < 0 || index >= strips.size()) { select(-1, false); return false; }
        if (range && selectionAnchor >= 0) {
            if (!toggle) selected.clear();
            for (int i = Math.min(selectionAnchor,index); i <= Math.max(selectionAnchor,index); i++) selected.add(i);
        } else if (toggle) {
            if (!selected.remove(index)) selected.add(index);
            selectionAnchor = index;
        } else if (!preserveSelected || !selected.contains(index)) {
            select(index, false);
        }
        return true;
    }

    /** Apply one delta to the selection, clamped against every affected neighbour.
     * Construct the entire replacement first so a frozen strip cannot cause a partial edit. */
    public double transformSelected(int index, int mode, double requested) {
        if (index < 0 || index >= strips.size() || !Double.isFinite(requested)) return 0;
        Set<Integer> targets = selected.contains(index) ? selected() : Set.of(index);
        double min = Double.NEGATIVE_INFINITY, max = Double.POSITIVE_INFINITY;
        for (int i : targets) {
            var strip = strips.get(i);
            if (mode == 0) {
                min = Math.max(min, -strip.startTick());
                if (i > 0 && !targets.contains(i-1)) min = Math.max(min, strips.get(i-1).endTick()-strip.startTick());
                if (i+1 < strips.size() && !targets.contains(i+1)) max = Math.min(max, strips.get(i+1).startTick()-strip.endTick());
            } else if (mode < 0) {
                min = Math.max(min, (i == 0 ? 0 : strips.get(i-1).endTick())-strip.startTick());
                max = Math.min(max, strip.endTick()-strip.startTick()-1);
            } else {
                min = Math.max(min, strip.startTick()+1-strip.endTick());
                if (i+1 < strips.size()) max = Math.min(max, strips.get(i+1).startTick()-strip.endTick());
            }
        }
        double delta = Math.max(min, Math.min(max, requested));
        if (Math.abs(delta) < 1e-9) return 0;
        var copy = new ArrayList<>(strips);
        for (int i : targets) {
            var strip = strips.get(i);
            copy.set(i, strip.withBounds(strip.startTick() + (mode <= 0 ? delta : 0),
                strip.endTick() + (mode >= 0 ? delta : 0)));
        }
        replaceStripsPreservingSelection(copy);
        return delta;
    }

    /** Native generation accepts only one contiguous selection; gaps between strips remain context. */
    public List<PromptStrip> selectedContiguous() {
        if (selected.isEmpty()) return List.of();
        int first = selected.stream().min(Integer::compareTo).orElseThrow();
        int last = selected.stream().max(Integer::compareTo).orElseThrow();
        if (selected.size() != last - first + 1) throw new IllegalArgumentException("Only adjacent prompt strips may be generated together");
        return List.copyOf(strips.subList(first, last + 1));
    }

    public List<Double> deriveFullBodyMarkers(Collection<? extends Collection<? extends Number>> mappedTrackKeyTimes) {
        Set<Double> times = new java.util.TreeSet<>();
        if (mappedTrackKeyTimes != null) for (Collection<? extends Number> track : mappedTrackKeyTimes) {
            if (track == null) continue;
            for (Number tick : track) if (tick != null && Double.isFinite(tick.doubleValue()) && tick.doubleValue() >= 0)
                times.add(tick.doubleValue());
        }
        return List.copyOf(times);
    }

    public JsonObject toJson() {
        JsonObject root = new JsonObject(); root.addProperty("schema", SCHEMA); root.addProperty("display_unit", displayUnit.name()); root.addProperty("track_view", trackView.name());
        JsonArray array = new JsonArray();
        for (PromptStrip strip : strips) {
            JsonObject item = new JsonObject(); item.addProperty("start_tick", strip.startTick()); item.addProperty("end_tick", strip.endTick());
            item.addProperty("prompt", strip.prompt()); item.addProperty("state", strip.state().name()); item.addProperty("result_version", strip.resultVersion());
            item.addProperty("preview_enabled", strip.previewEnabled());
            item.addProperty("id", strip.id());
            if(strip.options()!=null) item.add("generation_options",strip.options().stored());
            if(strip.pending()!=null) item.add("pending_candidates",strip.pending().json());
            if(strip.freeze()!=null)item.add("limb_freeze",strip.freeze().json());
            if (!strip.motionJson().isBlank()) {
                if (strip.motionJson().startsWith("bbs-kimodo-motion/")) item.addProperty("motion", strip.motionJson());
                else item.add("motion", JsonParser.parseString(strip.motionJson()));
            }
            JsonArray generated = new JsonArray();
            for (GeneratedKey key : strip.generatedKeys()) {
                JsonObject value = new JsonObject(); value.addProperty("bone", key.bone()); value.addProperty("tick", key.tick());
                value.addProperty("category", key.category());
                JsonArray q = new JsonArray(); key.q().forEach(q::add); value.add("q", q);
                JsonArray t = new JsonArray(); key.t().forEach(t::add); value.add("t", t);
                JsonArray s = new JsonArray(); key.s().forEach(s::add); value.add("s", s); generated.add(value);
            }
            item.add("generated_keys", generated); array.add(item);
        }
        root.add("strips", array); return root;
    }

    public static KimodoTimelineModel fromJson(String json) {
        KimodoTimelineModel model = new KimodoTimelineModel();
        if (json == null || json.isBlank()) return model;
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            if (root.has("display_unit")) try { model.displayUnit(KimodoTimeUnit.valueOf(root.get("display_unit").getAsString())); } catch (IllegalArgumentException ignored) { }
            if (root.has("track_view")) try { model.trackView(TrackView.valueOf(root.get("track_view").getAsString())); } catch (IllegalArgumentException ignored) { }
            if (root.has("strips")) {
                List<PromptStrip> values = new ArrayList<>();
                for (var element : root.getAsJsonArray("strips")) {
                    JsonObject item = element.getAsJsonObject(); GenerationState state = GenerationState.NONE;
                    if (item.has("state")) try { state = GenerationState.valueOf(item.get("state").getAsString()); } catch (IllegalArgumentException ignored) { }
                    List<GeneratedKey> generated = new ArrayList<>();
                    if (item.has("generated_keys") && item.get("generated_keys").isJsonArray()) for (var raw : item.getAsJsonArray("generated_keys")) {
                        JsonObject key = raw.getAsJsonObject(); List<Float> q = new ArrayList<>(), t = new ArrayList<>();
                        if (key.has("q") && key.get("q").isJsonArray()) for (var value : key.getAsJsonArray("q")) q.add(value.getAsFloat());
                        if (key.has("t") && key.get("t").isJsonArray()) for (var value : key.getAsJsonArray("t")) t.add(value.getAsFloat());
                        List<Float> s=new ArrayList<>();if(key.has("s"))for(var v:key.getAsJsonArray("s"))s.add(v.getAsFloat());else s.addAll(List.of(1F,1F,1F));
                        try { generated.add(new GeneratedKey(key.get("bone").getAsString(), key.get("tick").getAsDouble(), q, t, s,
                            key.has("category") ? key.get("category").getAsString() : "baked_non_full_body")); }
                        catch (RuntimeException ignored) { }
                    }
                    String motion = "";
                    if (item.has("motion")) motion = item.get("motion").isJsonPrimitive() && item.get("motion").getAsJsonPrimitive().isString()
                        ? item.get("motion").getAsString() : item.get("motion").toString();
                    GenerationOptions options=null; CandidateBatch pending=null;
                    // Missing fields retain legacy behavior; malformed present fields fail explicitly.
                    if(item.has("generation_options")) options=GenerationOptions.parse(item.getAsJsonObject("generation_options"));
                    if(item.has("pending_candidates")) pending=CandidateBatch.parse(item.getAsJsonObject("pending_candidates"));
                    values.add(new PromptStrip(item.get("start_tick").getAsDouble(), item.get("end_tick").getAsDouble(), item.get("prompt").getAsString(), state, item.has("result_version") ? item.get("result_version").getAsString() : "", generated, !item.has("preview_enabled") || item.get("preview_enabled").getAsBoolean(), item.has("id") ? item.get("id").getAsString() : java.util.UUID.nameUUIDFromBytes((item.get("start_tick")+":"+item.get("end_tick")+":"+item.get("prompt")).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(), motion,options,pending,item.has("limb_freeze")?LimbFreeze.parse(item.getAsJsonObject("limb_freeze")):null));
                }
                model.replaceStrips(values);
            }
            return model;
        } catch (RuntimeException error) { throw new IllegalArgumentException("Invalid Kimodo timeline data", error); }
    }
}
