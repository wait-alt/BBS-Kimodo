package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;

/** Persistence, ownership and import checks; no claim of rendered game acceptance. */
final class CandidateRegressionChecks {
    private static int checks;
    private static void check(boolean value,String message) {checks++;if(!value) throw new AssertionError(message);}
    private static void rejects(Runnable action) {
        try {action.run();throw new AssertionError("Invalid candidate data accepted");}
        catch(IllegalArgumentException expected) {checks++;}
    }
    static void run(MotionClip clip) throws Exception {
        var options=new GenerationOptions(2,false,1.3,4.1,8,false,.07,2147483647,10);
        check(GenerationOptions.parse(options.stored()).equals(options),"All strip options round trip");
        for(String field:List.of("num_samples","cfg","text_weight","seed")) {
            var bad=options.stored();bad.addProperty(field,"2");rejects(() -> GenerationOptions.parse(bad));
        }
        var bad=options.stored();bad.addProperty("seed",4294967296L);rejects(() -> GenerationOptions.parse(bad));
        var health=new JsonObject();rejects(() -> options.requireCapabilities(health));
        var capabilities=new JsonArray();for(var name:List.of("generation_options_v1","multi_candidates_v1","whole_sequence_postprocess")) capabilities.add(name);
        health.add("capabilities",capabilities);options.requireCapabilities(health);
        rejects(() -> GenerationOptions.defaults().requireCapabilities(health));
        health.add("generation_options",new JsonObject());rejects(() -> GenerationOptions.defaults().requireCapabilities(health));

        var first=new mchorse.bbs_mod.data.types.MapType(false);first.putInt("b",2);first.putInt("a",1);
        var second=new mchorse.bbs_mod.data.types.MapType(false);second.putInt("a",1);second.putInt("b",2);
        check(CandidateBatch.rootHash(first).equals(CandidateBatch.rootHash(second)),"Root fingerprint ignores map insertion order");
        second.putInt("b",3);check(!CandidateBatch.rootHash(first).equals(CandidateBatch.rootHash(second)),"Root edits change fingerprint");

        var strip=new KimodoTimelineModel.PromptStrip(100,120,"walk").withOptions(options).withMotion(KimodoStoredMotion.encode(clip),"old");
        String old=strip.motionJson(),hash="a".repeat(64),root="b".repeat(64),job="c".repeat(32);
        var candidates=List.of(new CandidateBatch.Candidate("candidate-01",2147483647,KimodoStoredMotion.encode(clip),""),
            new CandidateBatch.Candidate("candidate-02",0,"","sample failed"));
        var batch=new CandidateBatch(job,CandidateBatch.embeddedProfileHash(),hash,root,strip.id(),"film","actor",100,120,options,candidates,0);
        for(String field:List.of("selected","seed")) for(JsonElement invalid:List.of(new JsonPrimitive("0"),new JsonPrimitive(.5),new JsonPrimitive(4294967296L))) {
            var data=batch.json();
            if(field.equals("seed")) data.getAsJsonArray("candidates").get(0).getAsJsonObject().add(field,invalid);
            else data.add(field,invalid);
            rejects(() -> CandidateBatch.parse(data));
        }
        var wrongCount=batch.json();wrongCount.getAsJsonArray("candidates").remove(1);rejects(() -> CandidateBatch.parse(wrongCount));
        var wrongId=batch.json();wrongId.getAsJsonArray("candidates").get(1).getAsJsonObject().addProperty("id","candidate-03");rejects(() -> CandidateBatch.parse(wrongId));
        var wrongSeed=batch.json();wrongSeed.getAsJsonArray("candidates").get(1).getAsJsonObject().addProperty("seed",1);rejects(() -> CandidateBatch.parse(wrongSeed));
        var pending=strip.withPending(batch);
        var legacyBatch=batch.json();legacyBatch.getAsJsonArray("candidates").get(0).getAsJsonObject().addProperty("diagnostics","retired field");
        check(CandidateBatch.parse(legacyBatch).equals(batch),"Legacy candidate diagnostics are ignored");
        check(pending.motionJson().equals(old),"New batch never adopts motion");
        check(pending.withPending(batch.select(1)).motionJson().equals(old),"Selection never adopts motion");
        rejects(() -> pending.withPending(batch.select(1)).adoptCandidate());
        var adopted=pending.adoptCandidate();
        check(adopted.resultVersion().equals(job+"/candidate-01") && adopted.pending().equals(batch),"Adopt records chosen identity and retains current batch");
        check(adopted.withPending(null).motionJson().equals(old),"Clearing candidates preserves adopted motion");
        check(pending.withBounds(101,121).pending()==null && pending.withBounds(101,121).motionJson().equals(old),"Bounds invalidate only pending batch");
        batch.requireOwner(pending,"film","actor",hash,root);
        rejects(() -> batch.requireOwner(pending,"other-film","actor",hash,root));
        rejects(() -> batch.requireOwner(pending,"film","other-actor",hash,root));
        rejects(() -> batch.requireOwner(pending,"film","actor","d".repeat(64),root));
        rejects(() -> batch.requireOwner(pending,"film","actor",hash,"d".repeat(64)));
        rejects(() -> batch.requireOwner(pending.withBounds(100,121),"film","actor",hash,root));
        var timeline=new KimodoTimelineModel();timeline.add(pending);String before=timeline.toJson().toString();
        check(KimodoTimelineModel.fromJson(before).strips().equals(timeline.strips()),"Pending payload and diagnostics survive film metadata round trip");
        timeline.replaceStrips(List.of(adopted));String after=timeline.toJson().toString();
        check(KimodoTimelineModel.fromJson(before).strips().get(0).resultVersion().equals("old"),"Undo snapshot keeps former adoption");
        check(KimodoTimelineModel.fromJson(after).strips().get(0).resultVersion().equals(job+"/candidate-01"),"Redo snapshot restores adoption");
        var legacy=timeline.toJson();var item=legacy.getAsJsonArray("strips").get(0).getAsJsonObject();item.remove("generation_options");item.remove("pending_candidates");
        var restored=KimodoTimelineModel.fromJson(legacy.toString()).strips().get(0);
        check(restored.options()==null && restored.pending()==null && restored.motionJson().equals(old),"Legacy strips retain saved motion and legacy options");

        Path directory=Files.createTempDirectory("kimodo-candidate-import-");
        try {
            timeline.replaceStrips(List.of(strip));timeline.select(0,false);
            var binding=KimodoNativeResult.capture(timeline,"film","actor",hash,List.of());
            Path motion=directory.resolve("motion.json"),manifest=directory.resolve("candidate_manifest.json");
            Files.writeString(motion,KimodoStoredMotion.unpack(KimodoStoredMotion.encode(clip)));
            var value=new JsonObject();value.addProperty("schema","bbs-kimodo-candidates/1");value.addProperty("job_id",job);value.addProperty("profile_sha256",batch.profileHash());
            value.add("generation_options",options.json());value.addProperty("seed_strategy","sequential-mod-2147483648");value.addProperty("inference_batch_size",1);
            var targetProfile=new JsonObject();targetProfile.addProperty("schema","bbs-kimodo-target-profile/1");targetProfile.addProperty("profile_sha256",CandidateBatch.embeddedProfileHash());targetProfile.addProperty("backend","star-cubic");targetProfile.addProperty("mode","canonical-retarget");value.add("target_profile",targetProfile);
            var source=new JsonObject();source.addProperty("film_id","film");source.addProperty("actor_id","actor");source.addProperty("snapshot_sha256",hash);source.addProperty("root_sha256",root);
            source.addProperty("start_tick",100);source.addProperty("end_tick",120);var ids=new JsonArray();ids.add(strip.id());source.add("strip_ids",ids);value.add("source",source);
            var entries=new JsonArray();
            for(int i=0;i<2;i++) {var entry=new JsonObject();entry.addProperty("id","candidate-0"+(i+1));entry.addProperty("seed",i==0?2147483647:0);entry.addProperty("status",i==0?"complete":"failed");entry.addProperty("motion_path",motion.toString());entry.addProperty("error",i==0?"":"fixture failure");entries.add(entry);}
            value.add("candidates",entries);Files.writeString(manifest,value.toString());
            var imported=CandidateImporter.read(manifest,job,binding,options,root,targetProfile);
            check(imported.candidates().get(0).usable() && !imported.candidates().get(1).usable(),"Partial failures remain identifiable");
            check(MotionClip.parse(imported.candidates().get(0).motion()).frames().get(40).tick()==20,"Importer binds exact strip duration");
            source.addProperty("actor_id","other");Files.writeString(manifest,value.toString());
            try {CandidateImporter.read(manifest,job,binding,options,root,targetProfile);throw new AssertionError("Cross actor import accepted");}
            catch(IllegalArgumentException expected) {checks++;}
            source.addProperty("actor_id","actor");targetProfile.addProperty("profile_sha256","d".repeat(64));Files.writeString(manifest,value.toString());
            try {CandidateImporter.read(manifest,job,binding,options,root,new JsonObject());throw new AssertionError("Cross profile import accepted");}
            catch(IllegalArgumentException expected) {checks++;}
        } finally {
            try(var paths=Files.walk(directory)) {for(var file:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);}
        }
        System.out.println("BBS_KIMODO_CANDIDATES_OK "+checks);
    }
}
