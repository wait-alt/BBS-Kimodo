package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import mchorse.bbs_mod.cubic.ik.IKControl;
import mchorse.bbs_mod.cubic.ik.IKControls;
import mchorse.bbs_mod.data.storage.DataStorage;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackBehaviours;
import mchorse.bbs_mod.film.replays.tracks.TrackContext;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.KeyframeLoop;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.undo.UndoManager;

final class BakeIKRegressionChecks {
    private static int checks;
    private static void check(boolean pass, String context) {
        checks++;
        if (!pass) throw new AssertionError("Bake/IK check " + checks + ": " + context);
    }
    private static ModelForm form() {
        ModelForm form = new ModelForm();
        form.bones.getOrCreate("left_elbow").ikTarget.set("hand_target");
        var left = form.bones.getOrCreate("left_elbow").ik.getOriginalValue();
        left.weight = .37F;
        left.softness = .2F;
        left.poleAngle = 31;
        left.pole = false;
        form.bones.getOrCreate("right_elbow").ikTarget.set("other_target");
        form.bones.getOrCreate("left_knee").ikTarget.set("foot_target");
        form.bones.getOrCreate("left_knee").ik.getOriginalValue().enabled = false;
        return form;
    }
    private static void sample(FormProperties properties, ModelForm form, float tick) {
        TrackBehaviours.clearOverrides(form);
        properties.apply(TrackContext.frame(form, 0, null), tick, 1);
    }
    private static BaseType canonical(BaseType data) {
        // BBS drops explicit default controls on load ("ik": {} becomes an empty container).
        FormProperties copy = new FormProperties("canonical");
        copy.fromData(data.copy());
        return copy.toData();
    }
    private static boolean samePose(PoseTransform a, PoseTransform b) {
        return a.translate.distance(b.translate) < .0001F
            && Math.abs(Math.abs(a.createRotation().normalize().dot(b.createRotation().normalize())) - 1) < .0001F
            && a.scale.distance(b.scale) < .0001F;
    }
    private static List<IKControl> controls(FormProperties properties, float tick) {
        ModelForm form = form();
        sample(properties, form, tick);
        return List.of(form.bones.getOrCreate("left_elbow").ik.get().copy(),
            form.bones.getOrCreate("right_elbow").ik.get().copy(),
            form.bones.getOrCreate("left_knee").ik.get().copy());
    }
    private static void key(KeyframeChannel<IKControls> channel, float tick, float weight) {
        IKControls value = new IKControls();
        value.get("left_elbow").weight = weight;
        value.get("left_elbow").poleAngle = tick;
        value.get("unrelated_chain").weight = .8F;
        channel.insertInheriting(tick, value).getInterpolation().setInterp(Interpolations.CONST);
    }
    private static void reject(FormProperties source, MotionClip clip, String name) {
        BaseType before = source.toData();
        int[] notifications = {0};
        source.preCallback((v, f) -> notifications[0]++);
        source.postCallback((v, f) -> notifications[0]++);
        try {
            MotionWriter.commit(source, clip, 10, new BakeSettings(2, true), form());
            throw new AssertionError("Accepted " + name);
        } catch (IllegalArgumentException expected) {
            check(before.equals(source.toData()) && notifications[0] == 0, name + " atomic rejection");
        }
    }
    static void run(MotionClip clip) throws Exception {
        // Compare actual BBS source-channel interpolation against interval sampling.
        FormProperties original = new FormProperties("original");
        MotionWriter.write(original, clip, 0);
        float end = clip.frames().get(clip.frames().size() - 1).tick();
        // Exercise BBS's actual tail sampling, persistence, and undo for both choices.
        for (boolean keep : new boolean[]{true, false}) {
            FormProperties source = new FormProperties("properties");
            ValueGroup root = new ValueGroup("film"); root.add(source);
            UndoManager<ValueGroup> history = new UndoManager<>();
            BaseType before = source.toData().copy();
            BaseType[] cached = {null};
            source.preCallback((v, f) -> cached[0] = source.toData().copy());
            source.postCallback((v, f) -> history.pushUndo(new ValueChangeUndo(source.getPath(), cached[0], source.toData()).noMerging()));
            MotionWriter.commit(source, clip, 10, new BakeSettings(2, true, keep), form());
            BaseType after = source.toData().copy();
            boolean reset = keep && !clip.fullBodyKeyTicks().isEmpty();
            for (String bone : MotionClip.BONES) {
                KeyframeChannel<PoseTransform> keys = source.get(TrackId.bone("", bone));
                check(keys.get(keys.getKeyframes().size() - 1).getTick() == 10 + end + (reset ? 1 : 0), "optional recovery endpoint");
                PoseTransform finalPose = MotionWriter.pose(clip.frames().get(clip.frames().size() - 1).bones().get(bone));
                check(samePose(keys.interpolate(10 + end), finalPose), "last motion frame preserved");
                check(samePose(keys.interpolate(10 + end + 20), reset ? new PoseTransform() : finalPose), "effective tail pose");
            }
            check(controls(source, IKInterval.recovery(10, clip)).equals(controls(new FormProperties("original"), IKInterval.recovery(10, clip))), "IK recovery independent of bone reset");
            check(history.getTotalUndos() == 1 && history.undo(root) && canonical(source.toData()).equals(canonical(before)), "reset option atomic undo");
            check(history.redo(root) && canonical(source.toData()).equals(canonical(after)), "reset option redo");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataStorage.writeToStream(bytes, source.toData());
            FormProperties loaded = new FormProperties("loaded"); loaded.fromData(DataStorage.readFromStream(new ByteArrayInputStream(bytes.toByteArray())));
            check(canonical(loaded.toData()).equals(canonical(after)), "reset option persisted");
        }
        FormProperties exterior = new FormProperties("exterior");
        for (String bone : MotionClip.BONES) {
            exterior.<PoseTransform>getOrCreate(TrackId.bone("", bone)).insertInheriting(0,
                MotionWriter.pose(clip.frames().get(clip.frames().size() - 1).bones().get(bone))).getInterpolation().setInterp(Interpolations.CONST);
        }
        var replaceWithReset = MotionWriter.prepare(exterior, clip, 10, new BakeSettings(2, false, true), new ImportSettings(true, 5), null);
        var replaceWithoutReset = MotionWriter.prepare(exterior, clip, 10, new BakeSettings(2, false, false), new ImportSettings(true, 5), null);
        check(replaceWithReset.toData().equals(replaceWithoutReset.toData()), "interval replacement retains exterior exit boundary");
        for (float interval : new float[]{.25F, .5F, 1, 2, 20}) {
            var frames = new BakeSettings(interval, false).frames(clip);
            check(frames.get(frames.size() - 1).tick() == end, "exact endpoint");
            check(frames.size() == (int) Math.ceil(end / interval) + 1, "grid length");
            for (var frame : frames) {
                for (String bone : MotionClip.BONES) {
                    KeyframeChannel<PoseTransform> channel = original.get(TrackId.bone("", bone));
                    PoseTransform expected = channel.interpolate(frame.tick());
                    var value = frame.bones().get(bone);
                    var q = new org.joml.Quaternionf(value.q()[0], value.q()[1], value.q()[2], value.q()[3]);
                    check(Math.abs(Math.abs(q.dot(expected.quat)) - 1) < .0001F
                        && expected.translate.distance(value.t()[0], value.t()[1], value.t()[2]) < .0001F,
                        "SLERP/translation " + bone + " at " + frame.tick());
                }
            }
        }
        check(BakeSettings.ORIGINAL.frames(clip) == clip.frames(), "original sampling");
        for (float invalid : new float[]{Float.NaN, Float.POSITIVE_INFINITY, -.1F, .1F, 21}) {
            try { new BakeSettings(invalid, false); throw new AssertionError("Interval accepted"); }
            catch (IllegalArgumentException expected) { checks++; }
        }
        // Static IK, a future first key, and an existing step track with changes inside/outside.
        for (int scenario = 0; scenario < 6; scenario++) {
            FormProperties source = new FormProperties("properties");
            int start = scenario == 3 ? 0 : 10;
            float recovery = IKInterval.recovery(start, clip);
            if (scenario > 0) {
                KeyframeChannel<IKControls> channel = source.register(TrackId.ikControls(""), KeyframeFactories.IK);
                if (scenario == 1) key(channel, recovery + 10, .6F);
                else if (scenario == 4) { key(channel, 0, .6F); key(channel, 6, .8F); }
                else if (scenario == 5) {
                    channel.insertInheriting(0, new IKControls()).getInterpolation().setInterp(Interpolations.CONST);
                    key(channel, 15, .4F); key(channel, recovery + 10, .8F);
                } else { key(channel, 0, .6F); key(channel, 15, .4F); key(channel, recovery + 10, .8F); }
            }
            BaseType pristine = source.toData();
            new MotionPreview(source, clip, start, new BakeSettings(2, true), form());
            check(source.toData().equals(pristine), "preview cannot populate defaults on original empty IK values");
            float[] outside = start == 0 ? new float[]{recovery, recovery + .25F, recovery + 9, recovery + 10, recovery + 50}
                : new float[]{0, 4, 5.5F, 6, 9, 9.75F, recovery, recovery + .25F, recovery + 9, recovery + 10, recovery + 50};
            var expected = new ArrayList<List<IKControl>>();
            for (float tick : outside) expected.add(controls(source, tick));
            BaseType before = source.toData();
            BaseType future = scenario == 2 || scenario == 3
                ? source.<IKControls>get(TrackId.ikControls("")).get(2).toData().copy() : null;
            int[] notifications = {0};
            source.preCallback((v, f) -> notifications[0]++);
            source.postCallback((v, f) -> notifications[0]++);
            BakeSettings settings = new BakeSettings(2, true);
            ModelForm actorForm = form();
            BaseType staticBefore = actorForm.bones.toData();
            MotionPreview preview = new MotionPreview(source, clip, start, settings, actorForm);
            ModelForm previewForm = form();
            preview.seek(0);
            preview.sample(previewForm, false);
            check(!previewForm.bones.getOrCreate("left_elbow").ik.get().enabled, "preview disables IK");
            check(source.toData().equals(before) && notifications[0] == 0, "preview isolation");
            ValueGroup root = new ValueGroup("film"); root.add(source);
            UndoManager<ValueGroup> history = new UndoManager<>();
            BaseType[] cached = {null};
            source.preCallback((v, f) -> cached[0] = source.toData());
            source.postCallback((v, f) -> history.pushUndo(new ValueChangeUndo(source.getPath(), cached[0], source.toData()).noMerging()));
            MotionWriter.commit(source, clip, start, settings, actorForm);
            BaseType after = source.toData();
            check(history.getTotalUndos() == 1, "bone and IK edit share undo");
            check(history.undo(root) && canonical(source.toData()).equals(canonical(before)), "undo all");
            for (int i = 0; i < outside.length; i++)
                check(controls(source, outside[i]).equals(expected.get(i)), "undo effective controls");
            check(history.redo(root) && canonical(source.toData()).equals(canonical(after)), "redo all");
            for (int i = 0; i < outside.length; i++)
                check(controls(source, outside[i]).equals(expected.get(i)), "outside preservation scenario " + scenario + " at " + outside[i]);
            for (float tick : new float[]{start, start + .25F, start + 5, start + end, recovery - .25F})
                check(controls(source, tick).stream().noneMatch(c -> c.enabled), "all configured chains off at " + tick);
            if (future != null) {
                KeyframeChannel<IKControls> channel = source.get(TrackId.ikControls(""));
                check(channel.get(channel.getKeyframes().size() - 1).toData().equals(future), "future metadata");
            }
            ModelForm committed = form();
            for (float tick : new float[]{0, .5F, 5.25F, end, 0}) {
                preview.seek(tick); preview.sample(previewForm, false); sample(source, committed, start + tick);
                check(committed.pose.get().toData().equals(previewForm.pose.get().toData())
                    && committed.bones.getOrCreate("left_elbow").ik.get().equals(previewForm.bones.getOrCreate("left_elbow").ik.get()),
                    "preview/commit equality");
            }
            check(actorForm.bones.toData().equals(staticBefore), "original static config untouched");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataStorage.writeToStream(bytes, after);
            FormProperties loaded = new FormProperties("properties");
            loaded.fromData(DataStorage.readFromStream(new ByteArrayInputStream(bytes.toByteArray())));
            check(canonical(loaded.toData()).equals(canonical(after)), "BBS1 roundtrip");
            for (float tick : outside) check(controls(loaded, tick).equals(controls(source, tick)), "stored IK");
        }
        FormProperties invalid = new FormProperties("invalid");
        var channel = invalid.register(TrackId.ikControls(""), KeyframeFactories.IK);
        key(channel, 0, .6F); channel.get(0).getInterpolation().setInterp(Interpolations.LINEAR);
        reject(invalid, clip, "curved controls");
        channel.get(0).getInterpolation().setInterp(Interpolations.CONST);
        channel.putLoop(new KeyframeLoop("loop", 0, 2, 4));
        reject(invalid, clip, "loops");
        FormProperties wrong = new FormProperties("wrong");
        wrong.register(TrackId.ikControls(""), KeyframeFactories.FLOAT).insertInheriting(0, 1F);
        reject(wrong, clip, "wrong factory");
        FormProperties fractionalTail = new FormProperties("fractionalTail");
        var tail = fractionalTail.register(TrackId.ikControls(""), KeyframeFactories.IK);
        key(tail, 0, .6F); key(tail, 5.5F, .8F);
        reject(fractionalTail, clip, "fractional final key before import");
        FormProperties targets = new FormProperties("targets");
        targets.register(TrackId.ikTarget("", "left_elbow"), KeyframeFactories.ANCHOR)
            .insertInheriting(0, new mchorse.bbs_mod.forms.forms.utils.Anchor());
        targets.register(TrackId.poleTarget("", "left_elbow"), KeyframeFactories.ANCHOR)
            .insertInheriting(0, new mchorse.bbs_mod.forms.forms.utils.Anchor());
        var targetBefore = targets.get(TrackId.ikTarget("", "left_elbow")).toData().copy();
        var poleBefore = targets.get(TrackId.poleTarget("", "left_elbow")).toData().copy();
        MotionWriter.commit(targets, clip, 10, new BakeSettings(2, true), form());
        check(targetBefore.equals(targets.get(TrackId.ikTarget("", "left_elbow")).toData())
            && poleBefore.equals(targets.get(TrackId.poleTarget("", "left_elbow")).toData()), "target and pole tracks preserved");
        FormProperties empty = new FormProperties("empty");
        MotionWriter.commit(empty, clip, 0, new BakeSettings(2, true), new ModelForm());
        check(empty.get(TrackId.ikControls("")) == null, "no chains, no extra control track");
        var en = language("en_us"); var zh = language("zh_cn");
        check(en.keySet().equals(zh.keySet()), "locale key parity");
        check(zh.get("kimodo.apply_actor").getAsString().equals("应用到角色"), "UTF8 Chinese");
        KimodoText.errors().values().forEach(name -> check(en.has("kimodo." + name), "error translation " + name));
        for (String name : en.keySet()) {
            var a = en.get(name).getAsString(); var b = zh.get(name).getAsString();
            // Both translations must accept the same number and types of format arguments.
            var pattern = java.util.regex.Pattern.compile("%(?:\\d+\\$)?[.0-9]*([dfs])");
            var matcher = pattern.matcher(a); var args = new ArrayList<Object>();
            while (matcher.find()) args.add(switch (matcher.group(1)) { case "d" -> 1; case "f" -> 1.0; default -> "sample"; });
            String.format(a, args.toArray()); String.format(b, args.toArray()); checks++;
        }
        System.out.println("BBS_KIMODO_BAKE_IK_L10N_OK " + checks);
    }
    private static JsonObject language(String language) throws Exception {
        try (var stream = BakeIKRegressionChecks.class.getResourceAsStream("/assets/bbs-kimodo/lang/" + language + ".json")) {
            return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }
}
