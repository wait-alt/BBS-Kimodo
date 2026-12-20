package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.file.*;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.KeyframeLoop;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.pose.Transform;
import mchorse.bbs_mod.settings.values.IValueListener;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

public final class MotionRegressionChecks {
    private static int checks;
    private static void check(boolean pass) {
        checks++;
        if (!pass) throw new AssertionError("Check " + checks + " failed");
    }
    private static void reject(JsonObject root) {
        try { MotionClip.parse(root.toString()); throw new AssertionError("Bad motion accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    private static void preserveUnmappedTrack(MotionClip clip, TrackId track, boolean loopOnly) {
        FormProperties properties = new FormProperties("conflict");
        KeyframeChannel<Float> channel = properties.register(track, KeyframeFactories.FLOAT);
        if (loopOnly) channel.putLoop(new KeyframeLoop("loop", 0, 2, 4));
        else channel.insertInheriting(0, 1F);
        Object before = channel.toData();
        int[] notifications = new int[1];
        properties.preCallback((value, flag) -> notifications[0]++);
        properties.postCallback((value, flag) -> notifications[0]++);
        MotionWriter.commit(properties, clip, 0);
        check(before.equals(properties.get(track).toData()));
        check(notifications[0] == 2);
    }
    private static void checkPublicSponsors() throws java.io.IOException {
        var names = new java.util.LinkedHashMap<String, String>();
        String first = """
            {"ec":200,"data":{"has_more":1,"list":[{"user_id":"1","name":"甲"}]}}
            """;
        check(KimodoSponsors.appendPage(first, names));
        check(!KimodoSponsors.appendPage("""
            {"ec":200,"data":{"has_more":0,"list":[{"user_id":"1","name":"甲"},
              {"user_id":"2","name":"甲"},{"user_id":"3","name":"§a乙\\n"}]}}
            """, names));
        check(java.util.List.copyOf(names.values()).equals(java.util.List.of("甲", "甲", "乙")));
        try {
            KimodoSponsors.appendPage(first, names);
            throw new AssertionError("Repeated Afdian page accepted");
        } catch (java.io.IOException expected) { checks++; }
    }

    public static void main(String[] args) throws Exception {
        checkPublicSponsors();
        LauncherRegressionChecks.run();
        KimodoGhostLayoutChecks.run();
        try (var stream = MotionRegressionChecks.class.getResourceAsStream("/fabric.mod.json")) {
            JsonObject metadata = JsonParser.parseReader(new java.io.InputStreamReader(stream)).getAsJsonObject();
            VersionPredicate bbs = VersionPredicate.parse(metadata.getAsJsonObject("depends").get("bbs").getAsString());
            for (String version : new String[] {"2.7-1.20.1", "2.7", "2.7.1-1.20.1", "2.7.1"})
                check(bbs.test(Version.parse(version)));
            for (String version : new String[] {"2.6.9-1.20.1", "2.8-1.20.1", "2.8", "3.0"})
                check(!bbs.test(Version.parse(version)));
        }
        String text = Files.readString(Path.of(args[0]));
        MotionClip clip = MotionClip.parse(text);
        CandidateRegressionChecks.run(clip);
        RigRegressionChecks.run(clip);
        check(clip.frames().size() == 41);
        JsonObject bad = JsonParser.parseString(text).getAsJsonObject();
        bad.getAsJsonArray("frames").get(1).getAsJsonObject().addProperty("tick", 0);
        reject(bad);
        bad = JsonParser.parseString(text).getAsJsonObject();
        bad.getAsJsonArray("frames").get(1).getAsJsonObject().getAsJsonObject("bones").remove("head");
        reject(bad);
        bad = JsonParser.parseString(text).getAsJsonObject();
        bad.getAsJsonArray("frames").get(1).getAsJsonObject().getAsJsonObject("bones")
            .getAsJsonObject("head").getAsJsonArray("q").set(3, new JsonPrimitive(0));
        reject(bad);
        bad = JsonParser.parseString(text).getAsJsonObject();
        bad.getAsJsonObject("bind").getAsJsonObject("Move_X").getAsJsonArray("origin").set(1, new JsonPrimitive(17));
        reject(bad);
        bad = JsonParser.parseString(text).getAsJsonObject();
        bad.getAsJsonObject("bind").getAsJsonObject("left_elbow").addProperty("parent", "Move_X");
        reject(bad);
        KeyframeFactories.setup();
        LocalProtectionChecks.run();
        FormProperties compatible = new FormProperties("compatible");
        for (TrackId track : new TrackId[] {TrackId.property("", "pose"), TrackId.ikControls(""),
            TrackId.physicsControls(""), TrackId.windControls(""), TrackId.boneConstraint("", "left_elbow")})
            compatible.register(track, KeyframeFactories.FLOAT);
        compatible.register(TrackId.property("", "lighting"), KeyframeFactories.FLOAT).insertInheriting(0, .75F);
        compatible.getOrCreate(TrackId.materialProp("", "skin", "lighting")).insertInheriting(0, .5F);
        compatible.register(TrackId.property("", "visible"), KeyframeFactories.BOOLEAN).insertInheriting(0, true);
        Transform placement = new Transform();
        placement.translate.set(12, 0, 0);
        compatible.register(TrackId.property("", "transform"), KeyframeFactories.TRANSFORM).insertInheriting(0, placement);
        compatible.register(TrackId.property("", "transform_overlay0"), KeyframeFactories.TRANSFORM).insertInheriting(0, placement);
        var savedTracks = new java.util.LinkedHashMap<TrackId, Object>();
        compatible.tracks.forEach((track, channel) -> savedTracks.put(track, channel.toData()));
        MotionWriter.commit(compatible, clip, 0);
        savedTracks.forEach((track, data) -> check(data.equals(compatible.get(track).toData())));
        check(compatible.tracks.size() == savedTracks.size() + 12);
        for (TrackId track : new TrackId[] {TrackId.property("", "pose"), TrackId.property("", "pose_overlay"),
            TrackId.property("", "pose_overlay0"), TrackId.property("", "model"),
            TrackId.property("", "bone_tracks"), TrackId.property("", "actions"), TrackId.property("", "states"),
            TrackId.property("", "unknown_driver"), TrackId.ikControls(""), TrackId.physicsControls(""),
            TrackId.windControls(""), TrackId.ikTarget("", "left_arm"), TrackId.poleTarget("", "left_arm"),
            TrackId.physicsTarget("", "torso"), TrackId.boneConstraint("", "left_elbow"), TrackId.bone("", "anchor")})
            preserveUnmappedTrack(clip, track, false);
        preserveUnmappedTrack(clip, TrackId.property("", "pose"), true);
        preserveUnmappedTrack(clip, TrackId.ikControls(""), true);

        FormProperties properties = new FormProperties("properties");
        KeyframeChannel<PoseTransform> unrelated = properties.getOrCreate(TrackId.bone("", "hat"));
        unrelated.insertInheriting(2, new PoseTransform());
        Object before = unrelated.toData();
        MotionWriter.commit(properties, clip, 10);
        check(before.equals(unrelated.toData()));
        check(properties.tracks.size() == 13);
        for (String bone : MotionClip.BONES) {
            KeyframeChannel<PoseTransform> channel = properties.get(TrackId.bone("", bone));
            check(channel.getKeyframes().size() == 42);
            check(channel.getKeyframes().get(0).getTick() == 9);
            check(channel.getKeyframes().get(1).getTick() == 10);
            check(channel.getKeyframes().get(41).getTick() == 50);
            check(!channel.getKeyframes().get(41).getValue().isDefault());
        }
        Object imported = properties.toData();
        MotionWriter.commit(properties, clip, 20);
        check(!imported.equals(properties.toData()));
        check(properties.get(TrackId.bone("", "hat")).toData().equals(unrelated.toData()));

        FormProperties keepExisting = new FormProperties("keep_existing");
        KeyframeChannel<PoseTransform> kept = keepExisting.getOrCreate(TrackId.bone("", "head"));
        kept.insertInheriting(8, new PoseTransform());
        kept.insertInheriting(12, new PoseTransform());
        kept.insertInheriting(70, new PoseTransform());
        var other = keepExisting.getOrCreate(TrackId.bone("", "hat")); other.insertInheriting(11, new PoseTransform());
        var otherData = other.toData();
        MotionWriter.commit(keepExisting, clip, 10, new BakeSettings(5, false, false), new ImportSettings(false, 1, false), null);
        kept = keepExisting.get(TrackId.bone("", "head"));
        check(kept.getKeyframes().stream().anyMatch(k -> k.getTick() == 8));
        check(kept.getKeyframes().stream().anyMatch(k -> k.getTick() == 12));
        check(kept.getKeyframes().stream().anyMatch(k -> k.getTick() == 70));
        check(keepExisting.get(TrackId.bone("", "hat")).toData().equals(otherData));

        FormProperties clearExisting = new FormProperties("clear_existing");
        KeyframeChannel<PoseTransform> clearChannel = clearExisting.getOrCreate(TrackId.bone("", "head"));
        clearChannel.insertInheriting(8, new PoseTransform()); clearChannel.insertInheriting(12, new PoseTransform());
        clearChannel.insertInheriting(60, new PoseTransform());
        MotionWriter.commit(clearExisting, clip, 10, new BakeSettings(5, false, false), new ImportSettings(false, 1, true), null);
        clearChannel = clearExisting.get(TrackId.bone("", "head"));
        check(clearChannel.getKeyframes().stream().anyMatch(k -> k.getTick() == 8));
        check(!clearChannel.getKeyframes().stream().anyMatch(k -> k.getTick() == 12));
        check(clearChannel.getKeyframes().stream().anyMatch(k -> k.getTick() == 60));

        FormProperties zero = new FormProperties("zero");
        int[] notifications = new int[2];
        zero.preCallback((value, flag) -> {
            check(value == zero && flag == IValueListener.FLAG_UNMERGEABLE);
            check(zero.tracks.isEmpty());
            notifications[0]++;
        });
        zero.postCallback((value, flag) -> {
            check(value == zero && flag == IValueListener.FLAG_UNMERGEABLE);
            check(zero.tracks.size() == 12);
            notifications[1]++;
        });
        MotionWriter.commit(zero, clip, 0);
        check(notifications[0] == 1 && notifications[1] == 1);
        KeyframeChannel<PoseTransform> elbow = zero.get(TrackId.bone("", "left_elbow"));
        check(elbow.getKeyframes().size() == 41);
        check(elbow.getKeyframes().get(0).getTick() == 0);
        check(elbow.getKeyframes().get(0).getValue().fix == 1);
        check(elbow.interpolate(20).quat.x > .49F);
        check(!elbow.interpolate(40).isDefault());

        JsonObject fractional = JsonParser.parseString(text).getAsJsonObject();
        for (int i = 0; i < 41; i++)
            fractional.getAsJsonArray("frames").get(i).getAsJsonObject().addProperty("tick", i * 2F / 3F);
        FormProperties fractionalProperties = new FormProperties("fractional");
        MotionWriter.commit(fractionalProperties, MotionClip.parse(fractional.toString()), 5);
        KeyframeChannel<PoseTransform> channel = fractionalProperties.get(TrackId.bone("", "left_elbow"));
        check(Math.abs(channel.getKeyframes().get(2).getTick() - (5 + 2F / 3F)) < .0001F);
        check(channel.interpolate(5 + 2F / 3F).fix == 1);
        // A clip without full-body markers must keep its generated ending pose;
        // the writer only adds a reset guard when an authored full-body marker exists.
        check(!channel.interpolate(33).isDefault());
        PreviewRegressionChecks.run(MotionClip.parse(fractional.toString()));
        BakeIKRegressionChecks.run(MotionClip.parse(fractional.toString()));
        IntervalRegressionChecks.run(MotionClip.parse(fractional.toString()));
        System.out.println("BBS_KIMODO_REGRESSION_OK " + checks);
        ServiceRegressionChecks.run(args[0]);
        ScenePathRegressionChecks.run();
        PromptTimelineRegressionChecks.run();
        MotionContinuationRegressionChecks.run(MotionClip.parse(fractional.toString()));
        EditorRangeTimingChecks.run();
        MappedImportRegressionChecks.run(clip);
        EditRangeRegressionChecks.run(args[0]);
        FullBodyStyleChecks.run(args[0]);
        RangeCurveChecks.run(args[0], false);
        KimodoTimelineRegressionChecks.run();
        NativeEditingChecks.run(clip);
    }
}
