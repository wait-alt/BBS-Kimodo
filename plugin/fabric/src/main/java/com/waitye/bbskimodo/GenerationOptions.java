package com.waitye.bbskimodo;

import com.google.gson.JsonObject;

/** Shared, versioned options. Null on an old strip means retain its legacy request behavior. */
public record GenerationOptions(int numSamples, boolean cfg, double textWeight, double constraintWeight,
                                int transitionFrames, boolean postprocess, double rootMargin, int seed, int steps) {
    public static final String SCHEMA = "bbs-kimodo-generation-options/1";
    public static GenerationOptions defaults() { return new GenerationOptions(1,true,2,2,5,true,.04,42,50); }
    /** Batch editing one widget must retain every other strip-specific option. */
    public GenerationOptions withField(GenerationOptions source,String field) {
        return new GenerationOptions(field.equals("numSamples")?source.numSamples:numSamples,
            field.equals("cfg")?source.cfg:cfg,field.equals("textWeight")?source.textWeight:textWeight,
            field.equals("constraintWeight")?source.constraintWeight:constraintWeight,
            field.equals("transitionFrames")?source.transitionFrames:transitionFrames,
            field.equals("upstreamPostprocess")?source.postprocess:postprocess,
            field.equals("rootMargin")?source.rootMargin:rootMargin,field.equals("seed")?source.seed:seed,
            field.equals("steps")?source.steps:steps);
    }
    public GenerationOptions {
        if (numSamples<1 || numSamples>10 || transitionFrames<1 || transitionFrames>10
            || !Double.isFinite(textWeight) || textWeight<0 || textWeight>5
            || !Double.isFinite(constraintWeight) || constraintWeight<0 || constraintWeight>5
            || !Double.isFinite(rootMargin) || rootMargin<0 || seed<0 || steps<10 || steps>200)
            throw new IllegalArgumentException("Invalid generation options");
    }
    public JsonObject json() {
        var value=new JsonObject(); value.addProperty("schema",SCHEMA);
        value.addProperty("num_samples",numSamples); value.addProperty("cfg",cfg);
        value.addProperty("text_weight",textWeight); value.addProperty("constraint_weight",constraintWeight);
        value.addProperty("transition_frames",transitionFrames); value.addProperty("postprocess",postprocess);
        value.addProperty("root_margin",rootMargin); return value;
    }
    public JsonObject stored() {
        var value=json(); value.addProperty("seed",seed); value.addProperty("steps",steps); return value;
    }
    public static GenerationOptions parse(JsonObject value) {
        if (!SCHEMA.equals(MotionServiceClient.string(value,"schema"))) throw new IllegalArgumentException("Unknown generation options schema");
        for(String key:java.util.List.of("num_samples","transition_frames","seed","steps"))
            if(value.has(key) && (!value.get(key).isJsonPrimitive() || !value.getAsJsonPrimitive(key).isNumber()
                || !Double.isFinite(value.get(key).getAsDouble()) || value.get(key).getAsDouble()<0
                || value.get(key).getAsDouble()>Integer.MAX_VALUE || value.get(key).getAsDouble()!=Math.rint(value.get(key).getAsDouble())))
                throw new IllegalArgumentException("Invalid integer generation option: "+key);
        for(String key:java.util.List.of("text_weight","constraint_weight","root_margin"))
            if(value.has(key) && (!value.get(key).isJsonPrimitive() || !value.getAsJsonPrimitive(key).isNumber()))
                throw new IllegalArgumentException("Invalid numeric generation option: "+key);
        for(String key:value.keySet()) if(!java.util.Set.of("schema","num_samples","cfg","text_weight","constraint_weight","transition_frames","postprocess","root_margin","seed","steps").contains(key))
            throw new IllegalArgumentException("Unknown generation option: "+key);
        for(String key:java.util.List.of("cfg","postprocess"))
            if(value.has(key) && (!value.get(key).isJsonPrimitive() || !value.getAsJsonPrimitive(key).isBoolean()))
                throw new IllegalArgumentException("Invalid boolean generation option: "+key);
        var d=defaults();
        return new GenerationOptions(value.has("num_samples")?value.get("num_samples").getAsInt():d.numSamples,
            value.has("cfg")?value.get("cfg").getAsBoolean():d.cfg,
            value.has("text_weight")?value.get("text_weight").getAsDouble():d.textWeight,
            value.has("constraint_weight")?value.get("constraint_weight").getAsDouble():d.constraintWeight,
            value.has("transition_frames")?value.get("transition_frames").getAsInt():d.transitionFrames,
            value.has("postprocess")?value.get("postprocess").getAsBoolean():d.postprocess,
            value.has("root_margin")?value.get("root_margin").getAsDouble():d.rootMargin,
            value.has("seed")?value.get("seed").getAsInt():d.seed,
            value.has("steps")?value.get("steps").getAsInt():d.steps);
    }
    public void requireCapabilities(JsonObject health) {
        for(String capability:java.util.List.of("generation_options_v1","multi_candidates_v1","whole_sequence_postprocess"))
            if(!health.has("capabilities") || !health.getAsJsonArray("capabilities").contains(new com.google.gson.JsonPrimitive(capability)))
                throw new IllegalArgumentException("Bridge missing capability: "+capability+"; update the Bridge before using strip options");
        if(postprocess && (!health.has("generation_options") || !health.get("generation_options").isJsonObject()
            || !health.getAsJsonObject("generation_options").has("postprocess_available")
            || !health.getAsJsonObject("generation_options").get("postprocess_available").isJsonPrimitive()
            || !health.getAsJsonObject("generation_options").get("postprocess_available").getAsBoolean()))
            throw new IllegalArgumentException("Upstream postprocessing unavailable; disable it or install motion_correction");
    }
}
