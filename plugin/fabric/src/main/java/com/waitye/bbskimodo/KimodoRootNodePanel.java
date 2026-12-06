package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.Film;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlayPanel;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.utils.UI;

/** Both horizontal coordinates form one undo transaction; no edits occur until confirmation. */
final class KimodoRootNodePanel extends UIOverlayPanel {
    KimodoRootNodePanel(Film film, Replay replay, float tick, mchorse.bbs_mod.ui.film.controller.UIFilmController controller) {
        super(KimodoText.key("native_root_edit"));
        var key = KimodoRootNodes.key(replay, tick);
        if (key == null) throw new IllegalArgumentException("Root key no longer exists");
        BaseType snapshot = key.toData().copy();
        var x = new UITrackpad().limit(-30000000, 30000000);
        var z = new UITrackpad().limit(-30000000, 30000000);
        x.setValue(key.getValue().translate.x);
        z.setValue(key.getValue().translate.z);
        var label = UI.label(KimodoText.key("native_root_hint"));
        label.relative(content).xy(6, 6).w(1F, -12).h(28);
        var rowX = UI.labelRow(KimodoText.key("native_root_x"), x);
        rowX.relative(content).xy(6, 40).w(1F, -12).h(20);
        var rowZ = UI.labelRow(KimodoText.key("native_root_z"), z);
        rowZ.relative(content).xy(6, 64).w(1F, -12).h(20);
        String[] message = {"tick " + tick};
        boolean[] world = {false};
        org.joml.Matrix4f basis=KimodoRootNodes.basis(controller,replay);
        var space=new mchorse.bbs_mod.ui.framework.elements.buttons.UIToggle(KimodoText.key("root_world"),button -> { try { var point=world[0] ? KimodoRootNodes.local(basis,x.getValue(),z.getValue()) : KimodoRootNodes.world(basis,x.getValue(),z.getValue()); world[0]=!world[0]; x.setValue(point.x); z.setValue(point.z); } catch(RuntimeException e) { button.setValue(world[0]); message[0]=e.getMessage(); } });
        space.relative(content).xy(6,112).w(1F,-12).h(20);
        var status = UI.label(() -> message[0]);
        status.relative(content).xy(6, 90).w(1F, -12).h(20);
        var actions = UI.row(new UIButton(KimodoText.key("native_root_save"), button -> {
            // Undo/reload or another edit may have replaced the key while this dialog was open.
            var current = KimodoRootNodes.key(replay, tick);
            if (film==null || !film.replays.getList().contains(replay) || current != key || !snapshot.equals(current.toData())) {
                message[0] = KimodoText.text("native_root_stale");
                return;
            }
            try {
                if(world[0] && !basis.equals(KimodoRootNodes.basis(controller,replay),.0001F)) throw new IllegalArgumentException(KimodoText.text("native_root_stale"));
                var point=world[0] ? KimodoRootNodes.local(basis,x.getValue(),z.getValue()) : new org.joml.Vector3f((float)x.getValue(),0,(float)z.getValue());
                if(Math.abs(point.x)>4096 || Math.abs(point.z)>4096) throw new IllegalArgumentException(KimodoText.text("root_out_of_range"));
                controller.panel.flushUndo();KimodoRootNodes.move(replay,tick,point.x,point.z);controller.panel.flushUndo();
            } catch(RuntimeException e) {message[0]=e.getMessage();return;}
            close();
        }), new UIButton(KimodoText.key("cancel"), button -> close()));
        actions.relative(content).x(6).y(1F, -28).w(1F, -12).h(20);
        content.add(label, rowX, rowZ, status, space, actions);
    }
}
