package com.waitye.bbskimodo;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleToIntFunction;

import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.film.replays.tracks.TrackKind;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.utils.Area;
import mchorse.bbs_mod.utils.colors.Colors;
import mchorse.bbs_mod.ui.utils.icons.Icons;

/**
 * Read-only native Kimodo timeline layer drawn above BBS keyframe sheets.
 *
 * <p>The prompt strips remain metadata on each replay.  The full-body markers are derived from
 * the root mapped bone channels, so this overlay never creates a second BBS track and cannot make
 * the normal keyframe editor lose or overwrite data.</p>
 */
public final class KimodoTimelineOverlay {
    static final int STRIP_HEIGHT = 13;
    static final int STRIP_GAP = 3;
    static final int TOP_PADDING = 2;
    private static final int LABEL_PADDING = 4;
    private static final int MARKER_HEIGHT = 3;

    private KimodoTimelineOverlay() {}

    public record Hit(Replay replay, int stripIndex) {}

    /** Keep both resize handles clear; narrow strips retain the context-menu toggle. */
    static Area eyeArea(Area area,KimodoTimelineModel.PromptStrip strip,DoubleToIntFunction toX) {
        int left=Math.max(area.x,toX.applyAsInt(strip.startTick()));
        int right=Math.min(area.ex(),toX.applyAsInt(strip.endTick()));
        return right-left<24 ? null : new Area(left+6,area.y+TOP_PADDING+1,10,10);
    }

    static boolean isPromptLane(Area area, int mouseY) {
        return area != null && mouseY >= area.y + TOP_PADDING && mouseY < area.y + TOP_PADDING + STRIP_HEIGHT;
    }

    /** Hit test shared by the renderer and the native interaction mixin. */
    public static Hit hit(Replay target, Area area, double absoluteTick, int mouseY) {
        if (target == null || area == null) return null;
        List<Replay> replays = List.of(target);
        for (int replayIndex = 0; replayIndex < replays.size(); replayIndex++) {
            int y = area.y + TOP_PADDING + replayIndex * (STRIP_HEIGHT + STRIP_GAP);
            if (mouseY < y || mouseY >= y + STRIP_HEIGHT) continue;
            Replay replay = replays.get(replayIndex);
            if (!(replay instanceof KimodoReplayAccess access)) return null;
            KimodoTimelineModel model;
            try { model = access.kimodo$timeline(); } catch (RuntimeException ignored) { return null; }
            List<KimodoTimelineModel.PromptStrip> strips = model.strips();
            for (int i = 0; i < strips.size(); i++) {
                KimodoTimelineModel.PromptStrip strip = strips.get(i);
                if (absoluteTick >= strip.startTick() && (absoluteTick < strip.endTick()
                    || absoluteTick==strip.endTick() && (i+1==strips.size() || strips.get(i+1).startTick()>absoluteTick))) return new Hit(replay, i);
            }
            return null;
        }
        return null;
    }

    public static void render(Replay target, UIContext context, Area area, DoubleToIntFunction toX) {
        if (target == null || context == null || area == null || toX == null) return;

        List<Replay> replays = List.of(target);
        for (int replayIndex = 0; replayIndex < replays.size(); replayIndex++) {
            Replay replay = replays.get(replayIndex);
            if (!(replay instanceof KimodoReplayAccess access)) continue;

            KimodoTimelineModel timeline;
            try {
                timeline = access.kimodo$timeline();
            } catch (RuntimeException ignored) {
                /* A damaged optional metadata field must never break the BBS timeline renderer. */
                continue;
            }

            int y = area.y + TOP_PADDING + replayIndex * (STRIP_HEIGHT + STRIP_GAP);
            if (y >= area.ey()) break;
            int stripBottom = Math.min(area.ey(), y + STRIP_HEIGHT);
            if (stripBottom <= y) continue;

            int base = laneColor(replayIndex);
            List<KimodoTimelineModel.PromptStrip> strips = timeline.strips();
            for (int stripIndex = 0; stripIndex < strips.size(); stripIndex++) {
                KimodoTimelineModel.PromptStrip strip = strips.get(stripIndex);
                int x1 = toX.applyAsInt(strip.startTick());
                int x2 = toX.applyAsInt(strip.endTick());
                if (x2 < area.x || x1 > area.ex()) continue;

                int left = Math.max(area.x, Math.min(x1, x2));
                int right = Math.min(area.ex(), Math.max(x1, x2));
                if (right <= left) right = Math.min(area.ex(), left + 1);
                int fill = stateColor(strip.state(), base);
                context.batcher.box(left, y, right, stripBottom, fill);
                boolean selected = KimodoControls.nativeStripSelected(replay, stripIndex);
                if (selected) {
                    context.batcher.box(left + 2, y + 2, Math.max(left + 3, right - 2), Math.max(y + 3, stripBottom - 2),
                        Colors.setA(Colors.WHITE, .24F));
                    context.batcher.outline(left, y, right, stripBottom, Colors.setA(Colors.YELLOW, 1F));
                    context.batcher.outline(left + 1, y + 1, right - 1, stripBottom - 1, Colors.setA(Colors.ORANGE, .95F));
                } else {
                    context.batcher.outline(left, y, right, stripBottom, Colors.setA(Colors.WHITE, .65F));
                }

                String label = strip.prompt();
                if(strip.freeze()!=null) {
                    var freeze=strip.freeze();
                    int a=Math.max(left,toX.applyAsInt(strip.startTick()+freeze.editStart())),b=Math.min(right,toX.applyAsInt(strip.startTick()+freeze.editEnd()));
                    if(a<b)context.batcher.box(a,y,b,y+1,Colors.WHITE);
                    for(var lock:freeze.locks()) {
                        a=Math.max(left,toX.applyAsInt(strip.startTick()+lock.start()));b=Math.min(right,toX.applyAsInt(strip.startTick()+lock.end()));
                        int row=y+3+lock.group().ordinal();if(a<b && row<stripBottom)context.batcher.box(a,row,b,row+1,lock.group().color);
                    }
                }
                var eye=eyeArea(area,strip,toX);
                if(eye!=null) {
                    if(eye.isInside(context)) context.batcher.box(eye.x-1,eye.y,eye.ex()+1,eye.ey(),0x88405060);
                    context.batcher.scaledIcon(strip.previewEnabled()?Icons.VISIBLE:Icons.INVISIBLE,
                        strip.previewEnabled()?Colors.WHITE:0xffa4aab5,eye.x,eye.y,10);
                }
                int textLeft=eye==null?left+LABEL_PADDING:eye.ex()+3;
                int available = right - textLeft - LABEL_PADDING;
                if (available > 8 && !label.isEmpty()) {
                    label = elide(label, available, context.batcher.getFont());
                    context.batcher.text(label, textLeft, y + 2, Colors.WHITE, true);
                }
                var progress=KimodoControls.nativeStripProgress(replay,strip.id());
                if(progress!=null && right-left>2) KimodoGenerationProgress.bar(context,progress,left+1,stripBottom-3,right-1,stripBottom-1);
            }

            /* A small marker row communicates the derived full-body keyframe times without adding
             * a fake track to the replay. */
            List<Double> markerTimes = mappedKeyTimes(replay);
            var view = KimodoControls.constraintView(replay);
            var rootTimes = rootKeyTimes(replay);
            var poseExtras = view == null ? java.util.Set.<Float>of() : view.collisions(markerTimes);
            var rootExtras = view == null ? java.util.Set.<Float>of() : view.collisions(rootTimes);
            String hint = null;
            int markerY = area.y + 21;
            for (double tick : markerTimes) {
                var moving=KimodoTimelineInteraction.movingMarker(replay,tick);
                int x = toX.applyAsInt(moving==null ? tick : moving);
                if (x >= area.x && x <= area.ex()) {
                    int color = view == null ? Colors.setA(Colors.YELLOW,.95F)
                        : view.color(tick,false,poseExtras.contains((float)tick));
                    context.batcher.box(x-1,markerY,x+2,markerY+MARKER_HEIGHT,color);
                    if (view != null) {
                        if (!view.frozen(tick).isEmpty())
                            context.batcher.box(x-2,markerY+4,x+3,markerY+6,KimodoConstraints.FROZEN);
                        if (Math.abs(context.mouseX-x)<=3 && Math.abs(context.mouseY-markerY-1)<=4)
                            hint = KimodoConstraints.hint(replay,tick,false,color,view);
                    }
                }
            }
            /* The independent horizontal root channel belongs to the replay.  Keep its nodes visually distinct
             * from derived full-body markers so each root key remains independently discoverable
             * in the same BBS time coordinate system. */
            for (double tick : rootTimes) {
                int x = toX.applyAsInt(tick);
                if (x >= area.x && x <= area.ex()) {
                    int color = view == null ? Colors.setA(Colors.ORANGE,.98F)
                        : view.color(tick,true,rootExtras.contains((float)tick));
                    context.batcher.box(x - 2, area.y + 34, x + 3, area.y + 39, color);
                    if (view != null && Math.abs(context.mouseX-x)<=4 && Math.abs(context.mouseY-area.y-36)<=4)
                        hint = KimodoConstraints.hint(replay,tick,true,color,view);
                    context.batcher.outline(x - 3, area.y + 33, x + 4, area.y + 40, Colors.setA(Colors.WHITE, .85F));
                }
            }
            if (hint != null && area.w>30) {
                var font = context.batcher.getFont();
                String label = elide(hint,area.w-20,font);
                int left = Math.max(area.x+5,Math.min(context.mouseX+8,area.ex()-font.getWidth(label)-6));
                context.batcher.textCard(label,left,area.y+7);
            }
        }
    }

    static List<Double> mappedKeyTimes(Replay replay) {
        if (!(replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form)) return List.of();
        var mapped = RigProfiles.channels(form);
        List<java.util.Collection<? extends Number>> tracks = new ArrayList<>();
        for (var entry : replay.properties.tracks.entrySet()) {
            TrackId id = entry.getKey();
            if (id == null || id.kind() != TrackKind.BONE || !id.formPath().isEmpty()
                || !mapped.contains(id.subject())) continue;
            List<Number> times = new ArrayList<>();
            for (Object raw : entry.getValue().getKeyframes()) {
                if (raw instanceof mchorse.bbs_mod.utils.keyframes.Keyframe<?> keyframe && !isUneditedGenerated(replay,id.subject(),keyframe)) times.add(keyframe.getTick());
            }
            tracks.add(times);
        }
        return new KimodoTimelineModel().deriveFullBodyMarkers(tracks);
    }

    static List<Double> rootKeyTimes(Replay replay) {
        if (replay instanceof KimodoReplayAccess access)
            return access.kimodo$root().getKeyframes().stream().map(k -> (double)k.getTick()).toList();
        return List.of();
    }

    static List<Double> legacyRootKeyTimes(Replay replay) {
        java.util.Set<Double> times = new java.util.TreeSet<>();
        for (var entry : replay.properties.tracks.entrySet()) {
            TrackId id = entry.getKey();
            if (id == null || id.kind() != TrackKind.BONE || !id.formPath().isEmpty() || !(replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form) || !RigProfiles.rootName(form).equals(id.subject())) continue;
            for (Object raw : entry.getValue().getKeyframes())
                if (raw instanceof mchorse.bbs_mod.utils.keyframes.Keyframe<?> keyframe && !isUneditedGenerated(replay,id.subject(),keyframe)) times.add((double) keyframe.getTick());
        }
        return List.copyOf(times);
    }

    /** Generated samples do not become fresh authored constraints on the next generation.
     * Editing their rotation/translation turns them back into authored keys. */
    private record GeneratedIndex(String metadata, java.util.Map<String, java.util.Map<Float, List<KimodoTimelineModel.GeneratedKey>>> bones) {}
    private static final java.util.Map<Replay,GeneratedIndex> GENERATED = new java.util.WeakHashMap<>();

    static boolean isUneditedGenerated(Replay replay, String bone, mchorse.bbs_mod.utils.keyframes.Keyframe<?> key) {
        if (!(replay instanceof KimodoReplayAccess access)
            || !(key.getValue() instanceof mchorse.bbs_mod.utils.pose.PoseTransform value)) return false;
        String metadata = access.kimodo$timelineData().get();
        GeneratedIndex index = GENERATED.get(replay);
        if (index == null || !java.util.Objects.equals(index.metadata(),metadata)) {
            var bones = new java.util.HashMap<String,java.util.Map<Float,List<KimodoTimelineModel.GeneratedKey>>>();
            for (var strip : access.kimodo$timeline().strips()) for (var generated : strip.generatedKeys()) {
                if (KimodoTimelineModel.GeneratedKey.isBakedCategory(generated.category()))
                    bones.computeIfAbsent(generated.bone(),unused -> new java.util.HashMap<>())
                        .computeIfAbsent((float)generated.tick(),unused -> new ArrayList<>()).add(generated);
            }
            index = new GeneratedIndex(metadata,bones); GENERATED.put(replay,index);
        }
        var generatedKeys = index.bones().getOrDefault(bone,java.util.Map.of()).get(key.getTick());
        if (generatedKeys == null) return false;
        var profile=replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form?RigProfiles.configured(form):null;
        var q = RigProfiles.rotation(profile,bone,value).normalize();
        for (var generated : generatedKeys) {
            float dot = Math.abs(q.x*generated.q().get(0)+q.y*generated.q().get(1)+q.z*generated.q().get(2)+q.w*generated.q().get(3));
            if (1F-dot <= .00001F && Math.abs(value.translate.x-generated.t().get(0)) < .0001
                && Math.abs(value.translate.y-generated.t().get(1)) < .0001 && Math.abs(value.translate.z-generated.t().get(2)) < .0001
                && value.scale.distance(generated.s().get(0),generated.s().get(1),generated.s().get(2))<.0001F) return true;
        }
        return false;
    }

    public record RootHit(Replay replay, float tick) {}

    /** Pixel tolerance matches the painted nodes, even when the timeline is zoomed out. */
    static RootHit hitRoot(Replay target, Area area, int mouseX, int mouseY, DoubleToIntFunction toX) {
        if (target == null || area == null) return null;
        var replays = List.of(target);
        for (int i = 0; i < replays.size(); i++) {
            int y = area.y + 33;
            if (mouseY < y || mouseY >= y + 7) continue;
            Replay replay = replays.get(i);
            Double nearest = null;
            int distance = 5;
            for (double tick : rootKeyTimes(replay)) {
                int delta = Math.abs(mouseX - toX.applyAsInt(tick));
                if (delta < distance) { distance = delta; nearest = tick; }
            }
            return nearest == null ? null : new RootHit(replay, nearest.floatValue());
        }
        return null;
    }

    private static int laneColor(int index) {
        return switch (Math.floorMod(index, 6)) {
            case 0 -> Colors.BLUE;
            case 1 -> Colors.CYAN;
            case 2 -> Colors.MAGENTA;
            case 3 -> Colors.GREEN;
            case 4 -> Colors.ORANGE;
            default -> Colors.PINK;
        };
    }

    private static int stateColor(KimodoTimelineModel.GenerationState state, int base) {
        return switch (state) {
            case QUEUED, RUNNING -> Colors.setA(Colors.YELLOW, .82F);
            case READY -> Colors.setA(Colors.CYAN, .82F);
            case APPLIED -> Colors.setA(Colors.GREEN, .82F);
            case FAILED -> Colors.setA(Colors.RED, .82F);
            case NONE -> Colors.setA(base, .78F);
        };
    }

    private static String elide(String text, int width, mchorse.bbs_mod.ui.framework.elements.utils.FontRenderer font) {
        if (font.getWidth(text) <= width) return text;
        String suffix = "…";
        int end = text.length();
        while (end > 1 && font.getWidth(text.substring(0, end) + suffix) > width) end--;
        return text.substring(0, end) + suffix;
    }
}
