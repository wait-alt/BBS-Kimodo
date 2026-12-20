package com.waitye.bbskimodo.mixin;

import com.waitye.bbskimodo.KimodoReplayAccess;
import com.waitye.bbskimodo.KimodoTrackHighlight;
import com.waitye.bbskimodo.RigProfiles;
import java.util.Set;
import mchorse.bbs_mod.forms.forms.ModelForm;
import com.waitye.bbskimodo.KimodoTimelineModel;
import com.waitye.bbskimodo.MotionClip;
import com.waitye.bbskimodo.KimodoTimelineHeader;
import mchorse.bbs_mod.ui.film.utils.keyframes.UIFilmKeyframes;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Unique;
import mchorse.bbs_mod.ui.film.replays.UIReplaysEditorUtils;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.film.replays.tracks.TrackKind;
import mchorse.bbs_mod.ui.film.replays.UIReplaysEditor;
import mchorse.bbs_mod.ui.framework.elements.input.keyframes.graphs.UIKeyframeDopeSheet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Applies Kimodo's 4/12 mapping view to the actual BBS DopeSheet rows. */
@Mixin(value = UIReplaysEditor.class, remap = false)
public class KimodoTrackFilterMixin {
    @Shadow @Final private UIElement partHeader;
    @Unique private KimodoTimelineHeader kimodo$header;

    @Inject(method = "updateChannelsList", at = @At("HEAD"), remap = false)
    private void kimodo$removeHeader(CallbackInfo ci) {
        if (kimodo$header != null) kimodo$header.removeFromParent();
        kimodo$header = null;
        partHeader.y(0);
    }

    @Inject(method = "updateChannelsList", at = @At("TAIL"), remap = false)
    private void kimodo$filterMappedTracks(CallbackInfo ci) {
        UIReplaysEditor editor = (UIReplaysEditor) (Object) this;
        Replay replay = editor.getReplay();
        if (!(replay instanceof KimodoReplayAccess access) || editor.keyframeEditor == null) {
            return;
        }
        KimodoTimelineModel.TrackView view;
        try { view = access.kimodo$timeline().trackView(); }
        catch (RuntimeException ignored) { view = KimodoTimelineModel.TrackView.TWELVE_BONES; }
        Set<String> semantics = view == KimodoTimelineModel.TrackView.FOUR_LIMBS
            ? Set.of("Move_X", "left_arm", "right_arm", "left_leg", "right_leg")
            : MotionClip.BONES;
        Set<String> mapped = MotionClip.BONES;
        Set<String> visible = semantics;
        if (replay.form.get() instanceof ModelForm form) {
            try {
                mapped = RigProfiles.channels(form);
                visible = view == KimodoTimelineModel.TrackView.FOUR_LIMBS
                    ? RigProfiles.groupChannels(form, semantics) : mapped;
            } catch (IllegalArgumentException invalid) {
                // Use the canonical channels until the profile can be read.
            }
        }
        final var mappedChannels = mapped;
        final var visibleChannels = visible;
        UIKeyframeDopeSheet dope = editor.keyframeEditor.view.getDopeSheet();
        dope.getSheets().add(0,new mchorse.bbs_mod.ui.framework.elements.input.keyframes.UIKeyframeSheet(
            "kimodo_horizontal_root", mchorse.bbs_mod.l10n.L10n.lang("kimodo.root_track"),
            0xffffa840,access.kimodo$root(),null,true));
        dope.getSheets().removeIf(sheet -> {
            if (!sheet.isBoneTrack || sheet.id == null) return false;
            TrackId id = TrackId.parse(sheet.id, TrackKind.BONE);
            if (id == null || !id.formPath().isEmpty()) return false;
            boolean isMapped = mappedChannels.contains(id.subject());
            ((KimodoTrackHighlight) sheet).kimodo$setMapped(isMapped);
            return isMapped && !visibleChannels.contains(id.subject());
        });
        UIReplaysEditorUtils.pruneTree(dope.getSheets());
        // Rebuild row/section hit-test caches as well as clamping the scroll position.
        dope.setTrackHeight(dope.getTrackHeight());
        if (editor.keyframeEditor.view instanceof UIFilmKeyframes keyframes) {
            editor.keyframeEditor.y(KimodoTimelineHeader.HEIGHT).h(1F, -KimodoTimelineHeader.HEIGHT);
            partHeader.y(KimodoTimelineHeader.HEIGHT);
            kimodo$header = new KimodoTimelineHeader(editor, keyframes);
            kimodo$header.relative(editor.keyframeEditor).x(0).y(-KimodoTimelineHeader.HEIGHT).w(1F).h(KimodoTimelineHeader.HEIGHT);
            editor.add(kimodo$header);
            editor.resize();
        }
    }
}
