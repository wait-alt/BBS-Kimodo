package com.waitye.bbskimodo;

import mchorse.bbs_mod.settings.SettingsBuilder;
import mchorse.bbs_mod.settings.values.core.ValueString;
import mchorse.bbs_mod.settings.values.numeric.ValueBoolean;
import mchorse.bbs_mod.settings.values.numeric.ValueFloat;
import mchorse.bbs_mod.settings.values.numeric.ValueInt;
import mchorse.bbs_mod.settings.values.ui.ValueKeyframeStyle;
import mchorse.bbs_mod.utils.colors.Color;
import mchorse.bbs_mod.utils.keyframes.KeyframeShape;
import mchorse.bbs_mod.utils.keyframes.KeyframeStyle;

/** Persistent BBS settings. Panel defaults are read once per film session. */
final class KimodoSettings {
    static final ValueString editorEndpoint = new ValueString("editor_endpoint", "http://127.0.0.1:8768");
    static final ValueString bridgeEndpoint = new ValueString("bridge_endpoint", "http://127.0.0.1:8765");
    static final ValueString projectRoot = new ValueString("project_root", System.getProperty("user.dir", "."));
    static final ValueString pythonPath = new ValueString("python_path", "");
    static final ValueString motionFile = new ValueString("motion_file", "");
    static final ValueInt editorWebPort = new ValueInt("editor_web_port",18090,1024,65535);
    static final ValueBoolean skeleton = new ValueBoolean("skeleton",true);
    static final ValueBoolean skeletonGhosts = new ValueBoolean("skeleton_ghosts",false);
    static final ValueFloat skeletonWidth = new ValueFloat("skeleton_width",2F,1F,8F);
    static final ValueBoolean skeletonNodes = new ValueBoolean("skeleton_nodes",true);
    static final ValueBoolean skeletonNodesFixed = new ValueBoolean("skeleton_nodes_fixed",true);
    static final ValueFloat skeletonNodeSize = new ValueFloat("skeleton_node_size",5F,2F,16F);
    static final ValueInt returnTicks = new ValueInt("return_ticks", 40, 10, 200);
    static final ValueFloat bakeInterval = new ValueFloat("bake_interval", 1F, .25F, 20F);
    static final ValueBoolean originalSampling = new ValueBoolean("original_sampling", false);
    static final ValueBoolean clearMappedKeys = new ValueBoolean("clear_mapped_keys", false);
    static final ValueBoolean keepEndReset = new ValueBoolean("keep_end_reset", false);
    static final ValueBoolean disableIK = new ValueBoolean("disable_ik", false);
    static final ValueBoolean followSourceRange = new ValueBoolean("follow_source_range", true);
    static final ValueBoolean preserveFullBodyStyle = new ValueBoolean("preserve_full_body_style", true);
    static final ValueBoolean fillMissingFullBodyKeys = new ValueBoolean("fill_missing_full_body_keys", true);
    static final ValueBoolean nativePoseConditions = new ValueBoolean("native_pose_conditions", true);
    static final ValueBoolean nativeRootConditions = new ValueBoolean("native_root_conditions", true);
    static final ValueBoolean rootGizmo = new ValueBoolean("root_gizmo", true);
    static final ValueBoolean rootTrajectory = new ValueBoolean("root_trajectory", true);
    static final ValueKeyframeStyle keyframeStyle = createStyleValue();

    private static ValueKeyframeStyle createStyleValue() {
        // BBS UI factories dispatch by exact class: retain the native value class.
        var value = new ValueKeyframeStyle("keyframe_style");
        value.getDefaultValue().copy(defaultStyle());
        value.set(defaultStyle());
        return value;
    }
    static KeyframeStyle defaultStyle() {
        var style = new KeyframeStyle();
        style.setShape(KeyframeShape.CIRCLE);
        style.setColor(Color.rgb(0xffffff));
        style.setFilled(true);
        return style;
    }
    static KeyframeStyle style() { return keyframeStyle.get().copy(); }
    static void register(SettingsBuilder builder) {
        builder.category("connection");
        builder.register(editorEndpoint).register(bridgeEndpoint).register(projectRoot).register(pythonPath).register(editorWebPort);
        builder.category("files");
        builder.register(motionFile);
        builder.category("generation");
        builder.register(nativePoseConditions).register(nativeRootConditions);
        builder.category("import");
        builder.register(returnTicks).register(bakeInterval).register(originalSampling)
            .register(clearMappedKeys).register(keepEndReset).register(disableIK)
            .register(followSourceRange).register(preserveFullBodyStyle).register(fillMissingFullBodyKeys);
        builder.category("appearance");
        builder.register(rootGizmo).register(rootTrajectory).register(skeleton).register(skeletonGhosts).register(skeletonWidth).register(skeletonNodes).register(skeletonNodesFixed).register(skeletonNodeSize).register(keyframeStyle);
        builder.category("support");
        builder.register(new KimodoSupport.Homepage());
    }
}
