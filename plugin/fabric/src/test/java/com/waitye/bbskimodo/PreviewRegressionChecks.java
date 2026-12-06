package com.waitye.bbskimodo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import mchorse.bbs_mod.data.storage.DataStorage;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.undo.UndoManager;

final class PreviewRegressionChecks {
    private static int checks;
    private static void check(boolean pass) {
        checks++;
        if (!pass) throw new AssertionError("Preview check " + checks + " failed");
    }
    static void run(MotionClip clip) throws Exception {
        FormProperties source = new FormProperties("properties");
        source.register(TrackId.property("", "lighting"), KeyframeFactories.FLOAT).insertInheriting(0, .75F);
        source.getOrCreate(TrackId.bone("", "hat")).insertInheriting(0, new PoseTransform());
        BaseType before = source.toData();
        int[] notifications = {0};
        source.preCallback((value, flag) -> notifications[0]++);
        source.postCallback((value, flag) -> notifications[0]++);
        MotionPreview preview = new MotionPreview(source, clip, 10);
        check(notifications[0] == 0 && source.toData().equals(before));
        ModelForm detached = new ModelForm();
        BaseType formBefore = detached.pose.getOriginalValue().toData();
        preview.seek(20F / 3F);
        preview.sample(detached, false);
        PoseTransform pose = detached.pose.get().transforms.get("left_elbow");
        check(pose != null && pose.fix == 1 && pose.quat.x > .35F);
        BaseType sampled = detached.pose.get().toData();
        for (int i = 0; i < 5; i++) {
            preview.sample(detached, false);
            check(detached.pose.get().toData().equals(sampled));
        }
        check(detached.pose.getOriginalValue().isEmpty());
        check(detached.pose.getOriginalValue().toData().equals(formBefore) && detached.lighting.getOriginalValue() == 1F);
        check(Math.abs(detached.lighting.get() - .75F) < .0001F);
        preview.sample(detached, true);
        check(!detached.pose.get().transforms.containsKey("left_elbow"));
        preview.sample(detached, false);
        check(detached.pose.get().toData().equals(sampled));
        preview.seek(-1);
        check(preview.tick() == 0 && !preview.playing());
        preview.toggle();
        preview.advance(.125);
        check(preview.tick() == 2.5F && preview.playing());
        preview.seek(4.5F);
        preview.advance(1);
        check(preview.tick() == 4.5F && !preview.playing());
        preview.toggle();
        preview.advance(100);
        check(preview.tick() == preview.end() && !preview.playing());
        preview.toggle();
        check(preview.tick() == 0 && preview.playing());
        preview.toggle();
        check(!preview.playing());
        preview.seek(Float.MAX_VALUE);
        check(preview.tick() == preview.end());
        try { preview.seek(Float.NaN); throw new AssertionError("NaN accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
        check(notifications[0] == 0 && source.toData().equals(before));
        // An actor edit after opening cannot change the detached timeline.
        KeyframeChannel<Float> lighting = source.get(TrackId.property("", "lighting"));
        lighting.getKeyframes().get(0).setValue(.1F);
        preview.sample(detached, false);
        check(Math.abs(detached.lighting.get() - .75F) < .0001F);
        source.fromData(before);

        // Use the same BBS snapshot undo entry used by the film UI.
        ValueGroup root = new ValueGroup("film");
        root.add(source);
        UndoManager<ValueGroup> history = new UndoManager<>();
        BaseType[] cached = {null};
        source.preCallback((value, flag) -> cached[0] = source.toData());
        source.postCallback((value, flag) -> history.pushUndo(
            new ValueChangeUndo(source.getPath(), cached[0], source.toData()).noMerging()));
        MotionWriter.commit(source, clip, 10);
        BaseType after = source.toData();
        check(history.getTotalUndos() == 1);
        check(history.undo(root) && source.toData().equals(before));
        check(!history.undo(root));
        check(history.redo(root) && source.toData().equals(after));
        check(!history.redo(root));
        ModelForm committed = new ModelForm();
        for (float tick : new float[]{0, 6.75F, 20F / 3F, preview.end(), 0}) {
            preview.seek(tick);
            preview.sample(detached, false);
            source.applyProperties(committed, 10 + tick);
            check(committed.pose.get().toData().equals(detached.pose.get().toData()));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataStorage.writeToStream(bytes, after);
        FormProperties reload = new FormProperties("properties");
        reload.fromData(DataStorage.readFromStream(new ByteArrayInputStream(bytes.toByteArray())));
        check(reload.toData().equals(after));
        for (String bone : MotionClip.BONES) {
            KeyframeChannel<PoseTransform> original = source.get(TrackId.bone("", bone));
            KeyframeChannel<PoseTransform> loaded = reload.get(TrackId.bone("", bone));
            check(loaded.toData().equals(original.toData()));
            for (float tick : new float[]{9, 10, 10 + 20F / 3F, 10 + preview.end(), 12 + preview.end()})
                check(loaded.interpolate(tick).toData().equals(original.interpolate(tick).toData()));
        }
        System.out.println("BBS_KIMODO_PREVIEW_UNDO_STORAGE_OK " + checks);
    }
}
