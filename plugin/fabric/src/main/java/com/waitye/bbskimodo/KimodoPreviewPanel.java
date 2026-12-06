package com.waitye.bbskimodo;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.FormUtils;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.ui.forms.editors.utils.UIFormRenderer;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlayPanel;
import mchorse.bbs_mod.ui.utils.UI;

/** One temporary character, switchable between the existing pose and proposed motion. */
public final class KimodoPreviewPanel extends UIOverlayPanel {
    private final MotionPreview motion;
    private final UIFormRenderer renderer;
    private final ModelForm original, result;
    private final UITrackpad position;
    private boolean showOriginal;
    private final Replay mainReplay;
    private long lastTime = System.nanoTime();

    public KimodoPreviewPanel(ModelForm source, FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                              BooleanSupplier apply, Supplier<String> status) {
        this(source, properties, clip, start, settings, ImportSettings.EMPTY, apply, status);
    }
    public KimodoPreviewPanel(ModelForm source, FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                              ImportSettings imports, BooleanSupplier apply, Supplier<String> status) {
        this(source, properties, clip, start, settings, imports, null, apply, status);
    }
    public KimodoPreviewPanel(ModelForm source, FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                              ImportSettings imports, Float join, BooleanSupplier apply, Supplier<String> status) {
        this(source, properties, clip, start, settings, imports, join, null, apply, status);
    }
    public KimodoPreviewPanel(ModelForm source, FormProperties properties, MotionClip clip, int start, BakeSettings settings,
                              ImportSettings imports, Float join, Replay replay, BooleanSupplier apply, Supplier<String> status) {
        super(KimodoText.key("preview_title"));
        motion = join == null ? new MotionPreview(properties, clip, start, settings, imports, source)
            : new MotionPreview(properties, clip, join.floatValue(), settings, source);
        motion.direct(motion.supportsDirect());
        this.mainReplay = replay;
        original = (ModelForm) FormUtils.copy(source);
        result = (ModelForm) FormUtils.copy(source);
        if (original == null || result == null) throw new IllegalArgumentException("Cannot copy preview form");
        NewIKCompat.runtime().verifyCopy(source, original);
        NewIKCompat.runtime().verifyCopy(source, result);
        renderer = new UIFormRenderer() {
            @Override public void render(UIContext context) {
                NewIKCompat.runtime().renderDetached(() -> super.render(context));
            }
        };
        renderer.relative(content).xy(0, 0).w(1F).h(1F, -132);
        var sampling = new UIButton((IKey) () -> KimodoText.text(motion.direct() ? "preview_direct" : "preview_written"),
            b -> {
                motion.direct(!motion.direct());
            });
        sampling.setEnabled(motion.supportsDirect());
        sampling.tooltip(KimodoText.key("preview_sampling_hint"));
        UIButton mainPreview = new UIButton((IKey) () -> KimodoText.text(
            KimodoMainPreview.isActive(mainReplay) ? "preview_main_stop" : "preview_main"), b -> {
                if (mainReplay != null) KimodoMainPreview.toggle(mainReplay);
            });
        mainPreview.setEnabled(mainReplay != null && motion.supportsDirect());
        mainPreview.tooltip(KimodoText.key("preview_main_hint"));
        var samplingRow = UI.row(sampling, mainPreview);
        samplingRow.relative(content).x(4).y(1F, -128).w(1F, -8).h(20);
        position = new UITrackpad(value -> motion.seek(value.floatValue())).limit(motion.begin(), motion.end());
        var playback = UI.row(
            new UIButton((IKey) () -> KimodoText.text(motion.playing() ? "pause" : "play"), b -> {
                motion.toggle(); lastTime = System.nanoTime();
            }),
            new UIButton(KimodoText.key("rewind"), b -> motion.seek(motion.begin())),
            new UIButton((IKey) () -> KimodoText.text(showOriginal ? "show_result" : "show_before"), b -> showOriginal = !showOriginal),
            new UIButton(KimodoText.key("reset_view"), b -> renderer.reset()));
        playback.relative(content).x(4).y(1F, -104).w(1F, -8).h(20);
        var time = UI.labelRow(KimodoText.key("tick"), position);
        time.relative(content).x(4).y(1F, -80).w(1F, -8).h(20);
        var caption = UI.label(() -> join != null
            ? KimodoText.text("continuation_caption", KimodoText.text(showOriginal ? "before" : "result"), motion.absoluteTick(), join)
            : imports.replace()
            ? KimodoText.text("replacement_caption", KimodoText.text(showOriginal ? "before" : "result"),
                motion.absoluteTick(), imports.left(start), imports.right(start, clip))
            : KimodoText.text("caption", KimodoText.text(showOriginal ? "before" : "result"), motion.tick() / 20, motion.end() / 20));
        caption.relative(content).x(4).y(1F, -56).w(1F, -8).h(16);
        var actions = UI.row(new UIButton(KimodoText.key("apply_actor"), b -> {
            motion.seek(motion.tick());
            if (apply.getAsBoolean()) close();
        }), new UIButton(KimodoText.key("cancel"), b -> close()));
        actions.relative(content).x(4).y(1F, -38).w(1F, -8).h(20);
        var message = UI.label((IKey) status::get).tooltip((IKey) status::get);
        message.relative(content).x(4).y(1F, -16).w(1F, -8).h(16);
        content.add(renderer, samplingRow, playback, time, caption, actions, message);
    }

    @Override
    public void render(UIContext context) {
        long now = System.nanoTime();
        motion.advance(Math.min(.25, (now - lastTime) / 1_000_000_000D));
        lastTime = now;
        if (!position.textbox.isFocused() && !position.isDraggingTime()) position.setValue(motion.tick());
        ModelForm form = showOriginal ? original : result;
        motion.sample(form, showOriginal);
        renderer.form = form;
        super.render(context);
    }

    @Override
    public void onClose() {

        motion.seek(motion.tick());
        DetachedPose.clear(original);DetachedPose.clear(result);
        original.pose.setRuntimeValue(null);result.pose.setRuntimeValue(null);
        renderer.form = null;
        super.onClose();
    }
}
