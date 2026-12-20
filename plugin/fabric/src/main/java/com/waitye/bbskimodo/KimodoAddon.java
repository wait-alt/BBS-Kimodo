package com.waitye.bbskimodo;

import mchorse.bbs_mod.api.BBSAddonMod;
import mchorse.bbs_mod.api.Subscribe;
import mchorse.bbs_mod.api.client.events.RegisterClientSettingsEvent;
import mchorse.bbs_mod.api.client.events.L10nReloadEvent;
import mchorse.bbs_mod.api.client.events.RegisterFilmToolsEvent;
import mchorse.bbs_mod.api.client.events.RegisterPreviewOverlaysEvent;
import mchorse.bbs_mod.api.client.events.BBSClientReadyEvent;

public final class KimodoAddon implements BBSAddonMod {
    @Subscribe
    public void registerValueWidgets(mchorse.bbs_mod.api.client.events.RegisterValueWidgetsEvent event) {
        event.register(KimodoCacheSettings.Mode.class, (value, ui) -> KimodoCacheSettings.widgets((KimodoCacheSettings.Mode)value));
        event.register(KimodoSupport.Homepage.class, (value, ui) -> KimodoSupport.widgets());
        event.register(KimodoProjectSettingsWidgets.ProjectRoot.class, KimodoProjectSettingsWidgets::projectRoot);
        event.register(KimodoProjectSettingsWidgets.PythonPath.class, KimodoProjectSettingsWidgets::pythonPath);
    }
    @Subscribe
    public void registerRigEditor(mchorse.bbs_mod.api.client.events.RegisterDashboardPanelsEvent event) {
        event.dashboard.getPanels().registerPanel(new KimodoRigEditor.Dashboard(event.dashboard),mchorse.bbs_mod.l10n.keys.IKey.raw("Kimodo 骨架适配器"),KimodoIcons.KIMODO);
    }
    @Subscribe
    public void registerSettings(RegisterClientSettingsEvent event) {
        event.register(KimodoIcons.KIMODO, "kimodo", KimodoSettings::register);
    }
    @Subscribe
    public void registerFilmTools(RegisterFilmToolsEvent event) {
        event.register(KimodoRootGizmoTool::new);
        event.register(KimodoSkeletonTool::new);
    }
    @Subscribe
    public void registerPreviewOverlays(RegisterPreviewOverlaysEvent event) {
        /* TimelineEvents is a shared render hook rather than a preview-overlay factory.  Register
         * it from this one-shot addon callback so it is installed exactly once with the other
         * Kimodo client integrations. */
    }
    @Subscribe
    public void registerRuntimePreview(BBSClientReadyEvent event) {
        KimodoMainPreview.register();
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STARTED.register(
            client -> { if (KimodoSettings.preload.get()) KimodoCacheSettings.preload(); });
        KimodoRootGizmoTool.register();
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(
            client -> KimodoServiceLauncher.stopOwnedServices());
    }
    @Subscribe
    public void reloadLanguage(L10nReloadEvent event) {
        KimodoText.reload(event.l10n);
    }
}
