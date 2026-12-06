package com.waitye.bbskimodo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import mchorse.bbs_mod.data.types.MapType;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import net.fabricmc.loader.api.FabricLoader;

/** Optional, read-only bridge validated against the available New IK session API. */
final class NewIKCompat {
    private static final class Runtime {
        static final Adapter ADAPTER = discover(FabricLoader.getInstance().getModContainer("bbs-new-ik")
            .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse(null), NewIKCompat.class.getClassLoader());
    }
    static Adapter runtime() { return Runtime.ADAPTER; }

    static Adapter discover(String version, ClassLoader loader) {
        if (version == null) return new Adapter(null, null, null);
        try { return new Adapter(version, null, new Api(loader)); }
        catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            return new Adapter(version, "New IK API unavailable: " + error.getClass().getSimpleName(), null);
        }
    }

    static final class Adapter {
        final String version;
        private final String error;
        private final Api api;
        private Adapter(String version, String error, Api api) { this.version = version; this.error = error; this.api = api; }
        boolean installed() { return version != null; }
        boolean compatible() { return api != null && error == null; }
        private void available() { if (error != null) throw new IllegalArgumentException(error); }

        String state(UIFilmPanel panel) {
            if (error != null) return "unavailable";
            if (api == null) return "absent";
            try { return api.state(api.sessions().get(panel)); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError e) { return "unavailable"; }
        }

        void ensureIdle(UIFilmPanel panel) {
            available();
            String state = state(panel);
            if (!state.equals("absent") && !state.equals("idle"))
                throw new IllegalArgumentException("New IK session busy: " + state);
        }

        MapType configuration(ModelForm form) {
            available();
            if (api == null) return new MapType();
            if (form.get("$new_ik") == null) throw new IllegalArgumentException("New IK persistent data missing");
            try { return (MapType) ((MapType) api.data.invoke(null, form)).copy(); }
            catch (ReflectiveOperationException | RuntimeException e) { throw failure(e); }
        }

        void verifyCopy(ModelForm source, ModelForm copy) {
            if (!configuration(source).equals(configuration(copy)))
                throw new IllegalArgumentException("New IK preview configuration mismatch");
        }

        /** New IK's existing depth guard suppresses its live solve/capture/anchors on this detached view. */
        void renderDetached(Runnable render) {
            available();
            if (api == null) { render.run(); return; }
            try { api.enter.invoke(null); }
            catch (ReflectiveOperationException e) { throw failure(e); }
            try { render.run(); }
            finally {
                try { api.exit.invoke(null); }
                catch (ReflectiveOperationException e) { throw failure(e); }
            }
        }
        private IllegalArgumentException failure(Exception e) {
            return new IllegalArgumentException("New IK API unavailable: " + e.getClass().getSimpleName(), e);
        }
    }

    private static final class Api {
        final Field sessions, continuous, range, single, pendingTick, pendingAnchor, release, selected, transform;
        final Method data, enter, exit, editing;
        Api(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> session = Class.forName("com.waitye.bbsnewik.NewIKFilmSession", false, loader);
            sessions = field(session, "SESSIONS", Map.class);
            continuous = field(session, "continuous", boolean.class);
            range = field(session, "rangeActive", boolean.class);
            single = session.getDeclaredField("singleJob"); single.setAccessible(true);
            if (!single.getType().getName().equals("com.waitye.bbsnewik.bake.NativeIKBakeJob")) throw new NoSuchFieldException("singleJob type");
            pendingTick = field(session, "pendingSingleTick", int.class);
            pendingAnchor = field(session, "pendingAnchorKey", boolean.class);
            release = field(session, "releaseBakeQueued", boolean.class);
            selected = field(session, "anchorSelected", boolean.class);
            transform = session.getDeclaredField("anchorTransform"); transform.setAccessible(true);
            editing = transform.getType().getMethod("isEditing");
            if (editing.getReturnType() != boolean.class) throw new NoSuchMethodException("isEditing type");
            data = Class.forName("com.waitye.bbsnewik.NewIKConfig", false, loader).getMethod("data", ModelForm.class);
            if (data.getReturnType() != MapType.class) throw new NoSuchMethodException("data type");
            Class<?> guard = Class.forName("com.waitye.bbsnewik.NewIKOnionRenderState", false, loader);
            enter = guard.getMethod("enter"); exit = guard.getMethod("exit");
        }
        private static Field field(Class<?> type, String name, Class<?> expected) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name);
            if (!expected.isAssignableFrom(field.getType())) throw new NoSuchFieldException(name + " type");
            field.setAccessible(true); return field;
        }
        Map<?, ?> sessions() throws IllegalAccessException { return (Map<?, ?>) sessions.get(null); }
        String state(Object session) throws ReflectiveOperationException {
            if (session == null) return "idle";
            if (range.getBoolean(session)) return "range";
            if (continuous.getBoolean(session)) return "recording";
            if (single.get(session) != null) return "baking";
            if (pendingTick.getInt(session) >= 0 || pendingAnchor.getBoolean(session) || release.getBoolean(session)) return "pending";
            if ((boolean) editing.invoke(transform.get(session))) return "dragging";
            if (selected.getBoolean(session)) return "selected";
            return "idle";
        }
    }
}
