package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;

/** Validate a whole batch before any film metadata is changed. */
final class CandidateImporter {
    record Result(String profile, List<CandidateBatch.Candidate> candidates) {}
    static Result read(Path manifest, String taskId, KimodoNativeResult binding, GenerationOptions options, String rootHash, JsonObject targetProfile) throws Exception {
        if(Files.size(manifest)>4*1024*1024) throw new IllegalArgumentException("Candidate manifest is too large");
        var value=JsonParser.parseString(Files.readString(manifest)).getAsJsonObject();
        if(!"bbs-kimodo-candidates/1".equals(MotionServiceClient.string(value,"schema")) || !taskId.equals(MotionServiceClient.string(value,"job_id"))
            || !CandidateBatch.embeddedProfileHash().equals(MotionServiceClient.string(value,"profile_sha256"))
            || !options.json().equals(value.getAsJsonObject("generation_options"))
            || !"sequential-mod-2147483648".equals(MotionServiceClient.string(value,"seed_strategy"))
            || value.get("inference_batch_size").getAsInt()!=1)
            throw new IllegalArgumentException("Candidate manifest options, task or profile mismatch");
        if(!value.has("target_profile") || !targetProfile.equals(value.getAsJsonObject("target_profile")))
            throw new IllegalArgumentException("Candidate target profile mismatch; regenerate for the current actor calibration");
        var source=value.getAsJsonObject("source");
        var ids=new JsonArray();binding.strips().forEach(strip -> ids.add(strip.id()));
        if(!binding.film().equals(MotionServiceClient.string(source,"film_id")) || !binding.actor().equals(MotionServiceClient.string(source,"actor_id"))
            || !binding.sourceHash().equals(MotionServiceClient.string(source,"snapshot_sha256")) || !rootHash.equals(MotionServiceClient.string(source,"root_sha256"))
            || binding.start()!=source.get("start_tick").getAsDouble() || binding.end()!=source.get("end_tick").getAsDouble()
            || !ids.equals(source.getAsJsonArray("strip_ids"))) throw new IllegalArgumentException("Candidate source identity mismatch");
        var entries=value.getAsJsonArray("candidates");
        if(entries.size()!=options.numSamples()) throw new IllegalArgumentException("Candidate count mismatch");
        var result=new ArrayList<CandidateBatch.Candidate>();
        for(int i=0;i<entries.size();i++) {
            var entry=entries.get(i).getAsJsonObject();String id=String.format(java.util.Locale.ROOT,"candidate-%02d",i+1);
            int seed=(int)(((long)options.seed()+i)%2147483648L);
            if(!id.equals(MotionServiceClient.string(entry,"id")) || seed!=entry.get("seed").getAsLong()) throw new IllegalArgumentException("Candidate identity mismatch");
            String motion="",error=MotionServiceClient.string(entry,"error");
            if("complete".equals(MotionServiceClient.string(entry,"status"))) {
                try {
                    Path file=Path.of(entry.get("motion_path").getAsString()).toRealPath();
                    if(!file.startsWith(manifest.toRealPath().getParent())) throw new IllegalArgumentException("Candidate file outside job directory");
                    motion=KimodoStoredMotion.encode(binding.bind(MotionClip.read(file),taskId));
                } catch(Exception failure) { error=MotionServiceClient.errorMessage(failure); }
            }
            if(motion.isBlank() && error.isBlank()) error=MotionServiceClient.string(entry,"status");
            String diagnostics=entry.has("contact_summary")?entry.get("contact_summary").toString():MotionServiceClient.string(entry,"diagnostics_error");
            result.add(new CandidateBatch.Candidate(id,seed,motion,error,diagnostics));
        }
        return new Result(value.get("profile_sha256").getAsString(),List.copyOf(result));
    }
}
