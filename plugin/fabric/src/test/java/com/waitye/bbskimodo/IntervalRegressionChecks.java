package com.waitye.bbskimodo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import mchorse.bbs_mod.data.storage.DataStorage;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackBehaviours;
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

final class IntervalRegressionChecks {
    private static int checks;
    private static void check(boolean ok, String context) {
        checks++;
        if (!ok) throw new AssertionError("Interval " + checks + ": " + context);
    }
    private static PoseTransform value(float t, boolean quaternion) {
        var p = new PoseTransform();
        p.translate.set(t * .01F, .2F, -.1F);
        p.rotate.set(t * .06F, t * .012F, .15F);
        p.scale.set(1 + t * .001F, .9F, 1.1F);
        p.fix = .6F;
        p.lighting = .3F;
        p.visible = t < 70;
        if (quaternion) p.setModeQuaternion();
        return p;
    }
    private static FormProperties fixture(int scenario, int left, int right) {
        var p = new FormProperties("properties");
        for (String bone : MotionClip.BONES) {
            KeyframeChannel<PoseTransform> c = p.getOrCreate(TrackId.bone("", bone));
            float[] ticks = switch (scenario) {
                case 1, 7 -> new float[]{0, 8.5F, 40.5F, 100};
                case 2 -> new float[]{100, 150};
                case 3 -> new float[]{0, 10};
                case 4 -> new float[]{0, left, 40.5F, right, 100};
                case 5 -> new float[]{};
                default -> new float[]{0, 10, 40.5F, 100};
            };
            for (float t : ticks) {
                var k = c.get(c.insert(t, value(t, scenario == 4 || scenario == 7)));
                k.getInterpolation().setInterp(scenario == 1 || scenario == 7 ? Interpolations.CONST : Interpolations.LINEAR);
                k.lx = 7; k.ry = 3; // metadata must survive outside the affected interval
            }
        }
        p.register(TrackId.property("", "lighting"), KeyframeFactories.FLOAT).insertInheriting(0, .7F);
        p.getOrCreate(TrackId.bone("", "hat")).insertInheriting(0, value(9, false));
        return p;
    }
    private static FormProperties copy(FormProperties source) {
        var p = new FormProperties("properties"); p.fromData(source.toData().copy()); return p;
    }
    private static void close(PoseTransform a, PoseTransform b, String label) {
        if (a == null) a = new PoseTransform();
        if (b == null) b = new PoseTransform();
        check(a.translate.distance(b.translate) < .0001F && a.scale.distance(b.scale) < .0001F
            && 1 - Math.abs(a.createRotation().normalize().dot(b.createRotation().normalize())) < .000001F
            && Math.abs(a.fix - b.fix) < .0001F && Math.abs(a.lighting - b.lighting) < .0001F
            && a.visible == b.visible && a.color.equals(b.color) && a.overlay.equals(b.overlay), label);
    }
    private static void reject(FormProperties source, MotionClip clip, String message) {
        var before = source.toData();
        int[] notices = {0}; source.preCallback((v,f) -> notices[0]++); source.postCallback((v,f) -> notices[0]++);
        try {
            MotionWriter.commit(source, clip, 30, BakeSettings.ORIGINAL, new ImportSettings(true, 5), null);
            throw new AssertionError("Accepted " + message);
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().startsWith(message), expected.getMessage());
            check(before.equals(source.toData()) && notices[0] == 0, "atomic rejection");
        }
    }
    static void run(MotionClip clip) throws Exception {
        var settings = new ImportSettings(true, 5);
        var bake = new BakeSettings(2, false);
        for (int scenario = 0; scenario <= 7; scenario++) {
            int start = scenario == 6 ? 0 : 30;
            int left = settings.left(start), right = settings.right(start, clip);
            var source = fixture(scenario, left, right);
            var original = copy(source);
            BaseType before = source.toData();
            int[] notices = {0}; source.preCallback((v,f) -> notices[0]++); source.postCallback((v,f) -> notices[0]++);
            var preview = new MotionPreview(source, clip, start, bake, settings, null);
            check(source.toData().equals(before) && notices[0] == 0, "preview source isolation");
            check(preview.begin() == left - start && preview.end() == right - start, "preview covers transitions");
            ValueGroup root = new ValueGroup("film"); root.add(source);
            UndoManager<ValueGroup> history = new UndoManager<>(); BaseType[] cache = {null};
            source.preCallback((v,f) -> cache[0] = source.toData());
            source.postCallback((v,f) -> history.pushUndo(new ValueChangeUndo(source.getPath(), cache[0], source.toData()).noMerging()));
            MotionWriter.commit(source, clip, start, bake, settings, null);
            var after = source.toData();
            check(history.getTotalUndos() == 1, "one undo");
            check(history.undo(root) && source.toData().equals(before), "undo original");
            check(history.redo(root) && source.toData().equals(after), "redo result");
            for (String bone : MotionClip.BONES) {
                KeyframeChannel<PoseTransform> a = original.getOrCreate(TrackId.bone("", bone));
                KeyframeChannel<PoseTransform> b = source.get(TrackId.bone("", bone));
                for (float t = 0; t <= 160; t += .25F) {
                    if (t < left || t >= right) close(a.interpolate(t), b.interpolate(t), "outside " + scenario + " @ " + t);
                }
                for (var k : a.getKeyframes()) if (k.getTick() < left || k.getTick() > right) {
                    var preserved = b.getKeyframes().stream().filter(v -> v.getTick() == k.getTick()).findFirst().orElseThrow();
                    check(k.toData().equals(preserved.toData()), "outside key metadata");
                    close(a.interpolate(k.getTick()), b.interpolate(k.getTick()), "exact original key");
                }
                for (var f : bake.frames(clip)) close(MotionWriter.pose(f.bones().get(bone)), b.interpolate(start + f.tick()), "AI sample");
                if (start > 0) close(a.interpolate(left), b.interpolate(left), "entry continuity");
                close(a.interpolate(right), b.interpolate(right), "exit continuity");
                if (start > left) {
                    PoseTransform expected = a.isEmpty() ? new PoseTransform() : a.interpolate(left);
                    PoseTransform ai = MotionWriter.pose(clip.frames().get(0).bones().get(bone));
                    check(Math.abs(b.interpolate((left + start) / 2F).translate.x - (expected.translate.x + ai.translate.x) / 2) < .0001F,
                        "entry is interpolated");
                }
            }
            check(source.get(TrackId.bone("", "hat")).toData().equals(original.get(TrackId.bone("", "hat")).toData()), "unrelated bone");
            var form = new ModelForm(); var actual = new ModelForm();
            for (float relative : new float[]{preview.begin(), -1, 0, 2.5F, preview.end(), preview.begin()}) {
                preview.seek(relative); preview.sample(form, false);
                TrackBehaviours.clearOverrides(actual); source.applyProperties(actual, start + preview.tick());
                check(actual.pose.get().toData().equals(form.pose.get().toData()), "preview equals committed");
                preview.sample(form, true); TrackBehaviours.clearOverrides(actual); original.applyProperties(actual, start + preview.tick());
                check(actual.pose.get().toData().equals(form.pose.get().toData()), "before view");
            }
            var bytes = new ByteArrayOutputStream(); DataStorage.writeToStream(bytes, after);
            var loaded = new FormProperties("properties"); loaded.fromData(DataStorage.readFromStream(new ByteArrayInputStream(bytes.toByteArray())));
            check(loaded.toData().equals(after), "BBS1 roundtrip");
            // Another separated clip may be inserted without damaging the first, including its transitions.
            MotionWriter.commit(loaded, clip, 200, bake, settings, null);
            for (float t = left; t <= right; t += .5F) {
                KeyframeChannel<PoseTransform> a = source.get(TrackId.bone("", "left_elbow"));
                KeyframeChannel<PoseTransform> b = loaded.get(TrackId.bone("", "left_elbow"));
                close(a.interpolate(t), b.interpolate(t), "second insertion preserves first");
            }
        }
        check(new ImportSettings(true, 0).transition() == 0, "zero transition for bound range");
        for (int invalid : new int[]{-1, 101}) {
            try { new ImportSettings(true, invalid); throw new AssertionError("Bad transition accepted"); }
            catch (IllegalArgumentException expected) { checks++; }
        }
        for (int scenario = 0; scenario < 7; scenario++) {
            var source = fixture(0, 25, 62);
            KeyframeChannel<PoseTransform> c = source.get(TrackId.bone("", "left_elbow"));
            String message;
            switch (scenario) {
                case 0 -> { c.putLoop(new KeyframeLoop("loop",0,10,40)); message = "Replacement cannot preserve bone loops"; }
                case 1 -> { c.get(0).getInterpolation().setInterp(Interpolations.AUTO); message = "Replacement requires linear/constant"; }
                case 2 -> { c.get(0).setDuration(8); message = "Replacement requires linear/constant"; }
                case 3 -> { c.get(0).setMotionShift(.2F); message = "Replacement requires linear/constant"; }
                case 4 -> { c.getKeyframes().forEach(k -> k.getValue().setModeQuaternion()); message = "Quaternion boundary needs an existing key"; }
                case 5 -> { c.get(1).getValue().color.r = .2F; message = "Color boundary needs an existing key"; }
                default -> { c.removeAll(); c.insert(0, value(0,false)); c.insert(8.5F,value(8,false)); message = "Replacement cannot extend a fractional final bone key"; }
            }
            reject(source, clip, message);
        }
        var conflicting = new FormProperties("properties");
        conflicting.register(TrackId.property("", "pose"), KeyframeFactories.POSE).insertInheriting(0, new mchorse.bbs_mod.utils.pose.Pose());
        MotionWriter.commit(conflicting, clip, 30, new BakeSettings(0, false, false), settings, null);
        if (conflicting.get(TrackId.property("", "pose")).getKeyframes().size() != 1)
            throw new AssertionError("unmapped pose track changed during mapped interval import");
        // Native IK is off for both transitions too, then restores static controls at the right boundary.
        var ikForm = new ModelForm(); ikForm.bones.getOrCreate("left_elbow").ikTarget.set("target");
        ikForm.bones.getOrCreate("left_elbow").ik.getOriginalValue().weight = .4F;
        var ikSource = fixture(0,25,62);
        MotionWriter.commit(ikSource, clip, 30, new BakeSettings(2,true), settings, ikForm);
        for (float t : new float[]{24.5F,25,29,30,60,settings.right(30,clip)}) {
            TrackBehaviours.clearOverrides(ikForm);
            ikSource.apply(mchorse.bbs_mod.film.replays.tracks.TrackContext.frame(ikForm,0,null), t, 1);
            check(ikForm.bones.getOrCreate("left_elbow").ik.get().enabled == (t < 25 || t >= settings.right(30,clip)), "IK transition coverage @ " + t);
        }
        System.out.println("BBS_KIMODO_INTERVAL_OK " + checks);
    }
}
