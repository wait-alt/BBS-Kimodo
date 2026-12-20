package com.waitye.bbskimodo;

import java.util.List;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.settings.values.core.ValueString;
import mchorse.bbs_mod.settings.ui.UIValueFactory;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.framework.elements.input.text.UITextbox;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIMessageOverlayPanel;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay;
import mchorse.bbs_mod.ui.utils.UI;

/** Project paths use focused controls while remaining ordinary persistent BBS values. */
final class KimodoProjectSettingsWidgets {
    private KimodoProjectSettingsWidgets() {}

    static final class ProjectRoot extends ValueString {
        ProjectRoot(String value) { super("project_root", value); }
    }

    static final class PythonPath extends ValueString {
        PythonPath(String value) { super("python_path", value); }
    }

    static List<UIElement> projectRoot(ProjectRoot value, UIElement settings) {
        UITextbox path = pathField(value);
        UIButton check = new UIButton(KimodoText.key("project_root_check"), button -> {
            var result = KimodoServiceLauncher.inspectProjectRoot(value.get());
            String message;
            if (result.root() == null) {
                message = KimodoText.text("project_root_invalid_path");
            } else if (result.missing().isEmpty()) {
                message = KimodoText.text("project_root_valid") + "\n" + result.root();
            } else {
                message = KimodoText.text("project_root_missing") + "\n" + String.join("\n", result.missing());
            }
            showResult(settings, "project_root_check", message);
        });
        check.w(76).h(20);
        return List.of(pathSetting(value, path, check, "config.connection.project_root-comment"));
    }

    static List<UIElement> pythonPath(PythonPath value, UIElement settings) {
        UITextbox path = pathField(value);
        UIButton match = new UIButton(KimodoText.key("python_path_match"), button -> {
            var root = KimodoServiceLauncher.existingProjectDirectory(KimodoSettings.projectRoot.get());
            if (root.isEmpty()) {
                showResult(settings, "python_path_match", KimodoText.text("project_root_invalid_path"));
                return;
            }

            var python = KimodoServiceLauncher.detectPython(root.get());
            if (python.isEmpty()) {
                showResult(settings, "python_path_match", KimodoText.text("python_path_not_found"));
                return;
            }

            String relativePath = root.get().relativize(python.get()).toString();
            value.set(relativePath);
            path.setText(value.get());
            showResult(settings, "python_path_match", KimodoText.text("python_path_found") + "\n" + python.get());
        });
        match.w(76).h(20);
        return List.of(pathSetting(value, path, match, "config.connection.python_path-comment"));
    }

    private static UITextbox pathField(ValueString value) {
        UITextbox path = UIValueFactory.stringUI(value, null);
        path.removeTooltip();
        path.h(20);
        return path;
    }

    private static UIElement pathSetting(ValueString value, UITextbox path, UIButton action, String comment) {
        var label = UIValueFactory.label(value);
        label.h(10);

        var controls = UI.row(4, 0, 22, path, action);
        controls.w(1F).h(22);

        var setting = new UIElement();
        setting.column(1).vertical().stretch();
        setting.add(label, controls);
        setting.tooltip(KimodoText.key(comment));
        return setting;
    }

    private static void showResult(UIElement settings, String title, String message) {
        UIOverlay.addOverlay(settings.getContext(), new UIMessageOverlayPanel(
            KimodoText.key(title), IKey.constant(message)));
    }
}
