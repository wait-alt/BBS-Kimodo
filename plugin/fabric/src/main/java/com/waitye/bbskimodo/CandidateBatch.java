package com.waitye.bbskimodo;

import com.google.gson.*;
import java.util.*;

/** Only the pending batch travels with the film. Motion payloads never depend on job directories. */
public record CandidateBatch(String jobId, String profileHash, String sourceHash, String rootHash, String stripId, String film, String actor,
                             double start, double end, GenerationOptions options, List<Candidate> candidates, int selected) {
    public record Candidate(String id, int seed, String motion, String error, String diagnostics) {
        public Candidate(String id,int seed,String motion,String error) { this(id,seed,motion,error,""); }
        public Candidate {
            if(id==null || !id.matches("candidate-\\d{2}") || seed<0 || motion==null || error==null || diagnostics==null)
                throw new IllegalArgumentException("Invalid candidate");
        }
        public boolean usable() { return !motion.isBlank(); }
    }
    public CandidateBatch {
        if(jobId==null || !jobId.matches("[0-9a-f]{32}") || profileHash==null || !profileHash.matches("[0-9a-f]{64}")
            || sourceHash==null || !sourceHash.matches("[0-9a-f]{64}") || rootHash==null || !rootHash.matches("[0-9a-f]{64}") || stripId==null || stripId.isBlank() || film==null || actor==null
            || !Double.isFinite(start) || !Double.isFinite(end) || start<0 || end<=start || options==null
            || candidates==null || candidates.isEmpty() || candidates.size()!=options.numSamples() || selected<0 || selected>=candidates.size())
            throw new IllegalArgumentException("Invalid candidate batch");
        candidates=List.copyOf(candidates);
        if(candidates.stream().map(Candidate::id).distinct().count()!=candidates.size())
            throw new IllegalArgumentException("Duplicate candidate identity");
        for(int i=0;i<candidates.size();i++)
            if(!candidates.get(i).id().equals(String.format(java.util.Locale.ROOT,"candidate-%02d",i+1))
                || candidates.get(i).seed()!=(int)(((long)options.seed()+i)%2147483648L))
                throw new IllegalArgumentException("Candidate sequence differs from generation options");
    }
    public CandidateBatch select(int index) { return new CandidateBatch(jobId,profileHash,sourceHash,rootHash,stripId,film,actor,start,end,options,candidates,index); }
    static String hash(String value) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch(java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    static String rootHash(mchorse.bbs_mod.data.types.BaseType value) { return hash(canonical(value)); }
    private static String canonical(mchorse.bbs_mod.data.types.BaseType value) {
        if(value instanceof mchorse.bbs_mod.data.types.MapType map) {
            var entries=new TreeMap<String,String>();
            for(var entry:map) entries.put(entry.getKey(),canonical(entry.getValue()));
            return new Gson().toJson(entries);
        }
        if(value instanceof mchorse.bbs_mod.data.types.ListType list) {
            var entries=new ArrayList<String>();for(var item:list) entries.add(canonical(item));
            return new Gson().toJson(entries);
        }
        return value.toString();
    }
    static String embeddedProfileHash() {
        try(var stream=CandidateBatch.class.getResourceAsStream("/assets/bbs-kimodo/star_rig.json")) {
            if(stream==null) throw new IllegalArgumentException("Embedded Star profile missing");
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(stream.readAllBytes()));
        } catch(java.io.IOException | java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    void requireOwner(KimodoTimelineModel.PromptStrip strip,String film,String actor,String sourceHash,String rootHash) {
        requireOwner(strip,film,actor,sourceHash,rootHash,embeddedProfileHash());
    }
    void requireOwner(KimodoTimelineModel.PromptStrip strip,String film,String actor,String sourceHash,String rootHash,String expectedProfile) {
        if(!this.film.equals(film) || !this.actor.equals(actor) || !stripId.equals(strip.id()) || start!=strip.startTick() || end!=strip.endTick()
            || !this.sourceHash.equals(sourceHash) || !this.rootHash.equals(rootHash) || !profileHash.equals(expectedProfile))
            throw new IllegalArgumentException("候选来源已变化，请重新生成（影片、人物、条带、源轨道、根轨道或 profile 不匹配）");
    }
    public long bytes() { return candidates.stream().mapToLong(c -> c.motion().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum(); }
    public JsonObject json() {
        var value=new JsonObject(); value.addProperty("schema","bbs-kimodo-candidate-batch/1");
        value.addProperty("job_id",jobId);value.addProperty("profile_sha256",profileHash);value.addProperty("source_sha256",sourceHash);
        value.addProperty("root_sha256",rootHash);value.addProperty("strip_id",stripId);
        value.addProperty("film_id",film);value.addProperty("actor_id",actor);value.addProperty("start_tick",start);value.addProperty("end_tick",end);
        value.add("options",options.stored());value.addProperty("selected",selected);
        var array=new JsonArray();for(var c:candidates) {var item=new JsonObject();item.addProperty("id",c.id());item.addProperty("seed",c.seed());item.addProperty("motion",c.motion());item.addProperty("error",c.error());item.addProperty("diagnostics",c.diagnostics());array.add(item);}
        value.add("candidates",array);return value;
    }
    public static CandidateBatch parse(JsonObject value) {
        if(!"bbs-kimodo-candidate-batch/1".equals(MotionServiceClient.string(value,"schema"))) throw new IllegalArgumentException("Unknown candidate batch schema");
        var candidates=new ArrayList<Candidate>();for(var raw:value.getAsJsonArray("candidates")) {
            var c=raw.getAsJsonObject(); candidates.add(new Candidate(c.get("id").getAsString(),integer(c,"seed"),c.get("motion").getAsString(),c.get("error").getAsString(),MotionServiceClient.string(c,"diagnostics")));
        }
        return new CandidateBatch(value.get("job_id").getAsString(),value.get("profile_sha256").getAsString(),value.get("source_sha256").getAsString(),value.get("root_sha256").getAsString(),value.get("strip_id").getAsString(),
            value.get("film_id").getAsString(),value.get("actor_id").getAsString(),value.get("start_tick").getAsDouble(),value.get("end_tick").getAsDouble(),
            GenerationOptions.parse(value.getAsJsonObject("options")),candidates,integer(value,"selected"));
    }
    private static int integer(JsonObject value,String key) {
        var raw=value.get(key);
        if(raw==null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("Invalid candidate integer: "+key);
        try {return raw.getAsBigDecimal().intValueExact();}
        catch(ArithmeticException invalid) {throw new IllegalArgumentException("Invalid candidate integer: "+key,invalid);}
    }
}
