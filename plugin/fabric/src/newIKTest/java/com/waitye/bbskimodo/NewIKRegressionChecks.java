package com.waitye.bbskimodo;

import com.google.gson.JsonParser;
import com.waitye.bbsnewik.NewIKConfig;
import com.waitye.bbsnewik.NewIKOnionRenderState;
import com.waitye.bbsnewik.bake.IKBakeMath;
import com.waitye.bbsnewik.bake.NewIKBaker;
import com.waitye.bbsnewik.bake.NewIKBakeTarget;
import com.waitye.bbsnewik.solve.NewIKSolverBridge;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import mchorse.bbs_mod.cubic.ModelInstance;
import mchorse.bbs_mod.cubic.data.model.Model;
import mchorse.bbs_mod.cubic.data.model.ModelGroup;
import mchorse.bbs_mod.cubic.ik.ModelIKConfig;
import mchorse.bbs_mod.cubic.ik.ModelIKIO;
import mchorse.bbs_mod.data.types.MapType;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackBehaviours;
import mchorse.bbs_mod.film.replays.tracks.TrackContext;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.pose.Transform;

/** Real Star pivots + real New IK solver/writer. No surrogate IK implementation. */
public final class NewIKRegressionChecks {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError("New IK integration " + checks + ": " + message);
    }
    public static void main(String[] args) throws Exception {
        run(Path.of(args[0]), Path.of(args[1]));
    }
    public static void run(Path clipPath, Path modelPath) throws Exception {
        checks = 0;
        KeyframeFactories.setup();
        MotionClip clip = MotionClip.read(clipPath);
        var missing = NewIKCompat.discover(null, NewIKRegressionChecks.class.getClassLoader());
        check(!missing.installed() && !missing.compatible() && missing.state(null).equals("absent"), "optional dependency absent");
        missing.ensureIdle(null);
        for (String version : List.of("1.3.1", "1.3.2", "1.3.3", "2.0.0", "custom-build")) {
            var other = NewIKCompat.discover(version, NewIKRegressionChecks.class.getClassLoader());
            check(other.compatible() && other.state(null).equals("idle"), "compatible API accepted independently of version " + version);
            other.ensureIdle(null);
        }
        var loader = new ClassLoader(NewIKRegressionChecks.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.waitye.bbsnewik")) throw new ClassNotFoundException(name);
                return super.loadClass(name, resolve);
            }
        };
        for (String version : List.of("1.3.2", "1.3.3", "custom-build")) {
            var unavailable = NewIKCompat.discover(version, loader);
            check(unavailable.installed() && !unavailable.compatible() && unavailable.state(null).equals("unavailable"), "missing API fails closed for " + version);
            try { unavailable.ensureIdle(null); throw new AssertionError("missing API accepted"); }
            catch (IllegalArgumentException expected) { check(expected.getMessage().startsWith("New IK API unavailable:"), "missing API explained"); }
        }
        var compat = NewIKCompat.discover("1.3.2", NewIKRegressionChecks.class.getClassLoader());
        check(compat.state(null).equals("idle"), "actual API resolved");
        compat.ensureIdle(null);
        check(!NewIKOnionRenderState.isRendering(), "render guard starts clear");
        compat.renderDetached(() -> {
            check(NewIKOnionRenderState.isRendering(), "detached render protected");
            compat.renderDetached(() -> check(NewIKOnionRenderState.isRendering(), "nested guard"));
            check(NewIKOnionRenderState.isRendering(), "outer guard retained");
        });
        try { compat.renderDetached(() -> { throw new IllegalStateException("render test"); }); }
        catch (IllegalStateException expected) { check(!NewIKOnionRenderState.isRendering(), "exception restores guard"); }
        var groups = JsonParser.parseString(Files.readString(modelPath)).getAsJsonObject().getAsJsonObject("model").getAsJsonObject("groups");
        for (String side : List.of("left_arm", "right_arm", "left_leg", "right_leg")) {
            for (boolean pole : new boolean[]{false, true}) {
                Model model = new Model(null);
                Map<String, ModelGroup> bones = new LinkedHashMap<>();
                groups.entrySet().forEach(entry -> {
                    var b = new ModelGroup(entry.getKey()); var json = entry.getValue().getAsJsonObject();
                    var origin = json.getAsJsonArray("origin");
                    b.initial.translate.set(origin.get(0).getAsFloat(), origin.get(1).getAsFloat(), origin.get(2).getAsFloat());
                    if (json.has("rotate")) { var r = json.getAsJsonArray("rotate"); b.initial.rotate.set(r.get(0).getAsFloat(),r.get(1).getAsFloat(),r.get(2).getAsFloat()); }
                    bones.put(entry.getKey(), b);
                });
                groups.entrySet().forEach(entry -> {
                    var json = entry.getValue().getAsJsonObject();
                    String parent = json.has("parent") ? json.get("parent").getAsString() : "";
                    if (parent.isEmpty()) model.topGroups.add(bones.get(entry.getKey()));
                    else bones.get(parent).children.add(bones.get(entry.getKey()));
                });
                model.initialize(); model.resetPose();
                var form = new ModelForm(); NewIKConfig.register(form);
                var chain = new ModelIKConfig.Chain(side + "_end", "controller_" + side, 3, true, "pole_" + side, 0, 0, 1, true, false, false, false);
                MapType config = ModelIKIO.toData(new ModelIKConfig(List.of(chain), Map.of()));
                NewIKConfig.setData(form, config);
                var savedConfig = compat.configuration(form);
                var properties = new FormProperties("properties");
                // Replacement mode gives fractional source clips an integer recovery boundary.
                boolean fractionalEnd = clip.frames().get(clip.frames().size()-1).tick() % 1 != 0;
                MotionWriter.commit(properties,clip,10,new BakeSettings(1,true),new ImportSettings(fractionalEnd,5),form);
                check(savedConfig.equals(compat.configuration(form)), "import preserves New IK chain");
                check(properties.get(TrackId.ikControls("")) == null, "New IK chain is not a native control track");
                var copied = new ModelForm(); NewIKConfig.register(copied); NewIKConfig.setData(copied, savedConfig);
                compat.verifyCopy(form, copied);
                NewIKConfig.setData(copied, new MapType());
                try { compat.verifyCopy(form, copied); throw new AssertionError("lost config accepted"); }
                catch (IllegalArgumentException expected) { checks++; }
                int tick = 20;
                TrackBehaviours.clearOverrides(form); properties.apply(TrackContext.frame(form,0,null),tick,1);
                model.resetPose(); model.applyPose(IKBakeMath.totalPose(form));
                var instance = new ModelInstance("star_kimodo_compat", model, null, null); instance.form = form;
                var before = properties.toData().copy();
                var delta = new PoseTransform(); delta.translate.set(.8F,.3F,-.5F);
                var solved = NewIKSolverBridge.solve(instance,config,chain.tip(),pole,delta,tick);
                check(solved != null, "real Star " + side + (pole ? " pole" : " target") + " solves");
                check(properties.toData().equals(before), "solver alone does not write timeline");
                boolean changed = solved.bones().stream().anyMatch(b -> Math.abs(solved.rotationsBefore().get(b).dot(solved.rotationsAfter().get(b))) < .999999F);
                check(changed, "gesture changes actual pose");
                check(NewIKBaker.bake(form, new NewIKBakeTarget(form,properties,tick,null),solved), "actual New IK writer accepts AI FK");
                TrackBehaviours.clearOverrides(form); properties.apply(TrackContext.frame(form,0,null),tick,1);
                model.resetPose(); model.applyPose(IKBakeMath.totalPose(form));
                for (String bone : solved.bones()) {
                    check(Math.abs(model.getBone(bone).evaluatedRotation().dot(solved.rotationsAfter().get(bone))) > 1 - 1E-5F, "FK reproduces solved " + bone);
                    if (MotionClip.BONES.contains(bone)) {
                        KeyframeChannel<PoseTransform> channel = properties.get(TrackId.bone("",bone));
                        check(channel.interpolate(tick).rotationMode == Transform.RotationMode.QUATERNION, "AI quaternion representation preserved");
                    }
                }
                check(properties.get(TrackId.bone("",chain.target())) == null && properties.get(TrackId.bone("",chain.poleTarget())) == null, "no controller tracks generated");
                check(savedConfig.equals(compat.configuration(form)), "gesture preserves chain config");
                var copy = NewIKBaker.copyProperties(properties);
                MotionWriter.commit(copy,clip,200,new BakeSettings(2,true),new ImportSettings(true,5),form);
                check(savedConfig.equals(compat.configuration(form)), "second AI interval preserves chain");
                for (String bone : solved.bones()) {
                    KeyframeChannel<PoseTransform> a=properties.get(TrackId.bone("",bone));
                    KeyframeChannel<PoseTransform> b=copy.get(TrackId.bone("",bone));
                    check(a == null ? b == null : b != null && a.interpolate(tick).toData().equals(b.interpolate(tick).toData()), "second AI interval preserves prior New IK edit");
                }
            }
        }
        System.out.println("BBS_KIMODO_NEW_IK_OK " + checks + " " + clipPath.getFileName());
    }
}
