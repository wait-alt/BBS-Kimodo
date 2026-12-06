package com.waitye.bbskimodo;

import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.UIFilmPreview;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UIElement;

/** Native preview overlay receives route input before viewport orbit/placement tools. */
public final class ScenePathOverlay extends UIElement {
    private final UIFilmPreview preview;
    public ScenePathOverlay(UIFilmPreview preview) {
        this.preview = preview;
        relative(preview).w(1F).h(1F);
    }
    private UIFilmPanel panel() {
        for (UIElement element = getParent(); element != null; element = element.getParent())
            if (element instanceof UIFilmPanel panel) return panel;
        return null;
    }
    @Override protected boolean subMouseClicked(UIContext context) {
        UIFilmPanel panel = panel();
        if (panel == null || preview.icons.isVisible() && preview.icons.area.isInside(context)) return false;
        for (ScenePathTool tool : panel.getController().getChildren(ScenePathTool.class))
            if (tool.click(context)) return true;
        return false;
    }
    @Override protected boolean subMouseReleased(UIContext context) {
        UIFilmPanel panel = panel();
        if (panel != null) for (ScenePathTool tool : panel.getController().getChildren(ScenePathTool.class))
            if (tool.release(context)) return true;
        return false;
    }
}
