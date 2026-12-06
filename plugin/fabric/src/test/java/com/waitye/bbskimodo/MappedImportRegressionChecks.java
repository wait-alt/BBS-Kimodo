package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.KeyframeLoop;
import mchorse.bbs_mod.utils.keyframes.KeyframeShape;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.data.types.BaseType;

final class MappedImportRegressionChecks {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static void run(MotionClip clip) {
        var styleBefore = KimodoSettings.style();
        try {
            check(styleBefore.equals(KimodoSettings.defaultStyle()), "default white circle");
            for (boolean clear : new boolean[]{false, true}) {
                var source = new FormProperties("source");
                float end = 10 + clip.frames().get(clip.frames().size()-1).tick();
                TrackId id = TrackId.bone("", "head");
                KeyframeChannel<PoseTransform> original = source.getOrCreate(id);
                for (float t : new float[]{8, 10, 12.5F, end, end+.5F, end+20}) {
                    var key = original.get(original.insert(t, new PoseTransform()));
                    key.setDuration(2); key.setMotionShift(.25F);
                }
                var marker = original.getKeyframes().stream().filter(k->k.getTick()==12.5F).findFirst().orElseThrow().toData();
                var exterior = original.getKeyframes().stream().filter(k->k.getTick()<10 || k.getTick()>end).map(k->k.toData()).toList();
                original.putLoop(new KeyframeLoop("existing", 8, 10, end+30));
                var loops = original.getLoops().toString();
                var other = source.register(TrackId.property("", "unknown_driver"), KeyframeFactories.FLOAT);
                other.insert(12, 7F); var otherData = other.toData();
                var before = source.toData();
                var root = new ValueGroup("film"); root.add(source);
                UndoManager<ValueGroup> history = new UndoManager<>();
                BaseType[] cached = {null};
                source.preCallback((v,f)->cached[0]=source.toData());
                source.postCallback((v,f)->history.pushUndo(new ValueChangeUndo(source.getPath(),cached[0],source.toData()).noMerging()));
                MotionWriter.commit(source,clip,10,new BakeSettings(5,false,true),new ImportSettings(false,1,clear),null);
                KeyframeChannel<PoseTransform> result = source.get(id);
                check(result.getLoops().toString().equals(loops), "mapped loop retained");
                for (var key : exterior) check(result.getKeyframes().stream().anyMatch(k->k.toData().equals(key)), "exterior metadata unchanged");
                check(result.getKeyframes().stream().anyMatch(k->k.toData().equals(marker)) != clear, "unsampled old key follows clear choice");
                check(source.get(TrackId.property("", "unknown_driver")).toData().equals(otherData), "other track byte-for-byte");
                for (var frame : new BakeSettings(5,false,true).frames(clip)) {
                    var key = result.getKeyframes().stream().filter(k->k.getTick()==10+frame.tick()).findFirst().orElseThrow();
                    check(key.getValue().toData().equals(MotionWriter.pose(frame.bones().get("head")).toData()), "new sample at actual tick despite loops");
                    check(key.getStyle().equals(styleBefore), "AI key style");
                    check(key.getDuration()==0 && key.getMotionShift()==0, "sample metadata reset");
                }
                check(result.getKeyframes().stream().noneMatch(k->k.getTick()==end+1), "no reset overwrites exterior animation");
                var after = source.toData();
                check(history.getTotalUndos()==1 && history.undo(root) && source.toData().equals(before), "single atomic undo");
                check(history.redo(root) && source.toData().equals(after), "redo restores styled import");
                var reloaded = new FormProperties("reloaded"); reloaded.fromData(after.copy());
                KeyframeChannel<PoseTransform> loaded = reloaded.get(id);
                check(loaded.getKeyframes().stream().filter(k->k.getTick()==10).findFirst().orElseThrow().getStyle().equals(styleBefore), "style survives film serialization");
            }
            var custom = styleBefore.copy(); custom.setShape(KeyframeShape.DIAMOND);
            custom.setColor(mchorse.bbs_mod.utils.colors.Color.rgb(0x45ab90));
            KimodoSettings.keyframeStyle.set(custom);
            var changed = new FormProperties("custom"); MotionWriter.commit(changed,clip,0);
            KeyframeChannel<PoseTransform> channel = changed.get(TrackId.bone("","head"));
            check(channel.get(0).getStyle().equals(custom), "custom style applied");
            var invalid = new FormProperties("invalid"); invalid.register(TrackId.bone("","head"),KeyframeFactories.FLOAT).insert(2,1F);
            var invalidBefore=invalid.toData(); int[] notifications={0};
            invalid.preCallback((v,f)->notifications[0]++); invalid.postCallback((v,f)->notifications[0]++);
            try { MotionWriter.commit(invalid,clip,0); throw new AssertionError("invalid mapped factory accepted"); }
            catch (IllegalArgumentException expected) { check(notifications[0]==0 && invalid.toData().equals(invalidBefore), "failed import stays atomic"); }
            System.out.println("BBS_KIMODO_MAPPED_IMPORT_STYLE_OK " + checks);
        } finally { KimodoSettings.keyframeStyle.set(styleBefore); }
    }
}
