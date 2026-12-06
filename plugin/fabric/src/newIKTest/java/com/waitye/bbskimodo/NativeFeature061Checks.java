package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.film.*;
import mchorse.bbs_mod.forms.entities.StubEntity;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.film.controller.FilmEditorController;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDataDashboardPanel;
import mchorse.bbs_mod.ui.framework.UIBaseMenu;
import mchorse.bbs_mod.ui.framework.elements.UISection;
import mchorse.bbs_mod.ui.utils.Gizmo;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3d;

/** Real BBS model evaluation and the native draw/start/release chain in the disposable client. */
final class NativeFeature061Checks {
    private static int checks;
    private static void check(boolean value,String message) {
        checks++; if(!value) throw new AssertionError(message);
    }
    private static java.lang.reflect.Field field(Class<?> type,String name) throws Exception {
        var result=type.getDeclaredField(name);result.setAccessible(true);return result;
    }
    // This probe is loaded directly in both named and intermediary clients. Resolve MC
    // descriptors from BBS itself; the release mod is separately remapped by Loom.
    private static boolean draw(Object callback,FilmControllerContext context) throws Exception {
        var method=Arrays.stream(mchorse.bbs_mod.api.client.events.FilmGizmoEvents.Draw.class.getMethods())
            .filter(m -> m.getName().equals("draw")).findFirst().orElseThrow();
        return (boolean)method.invoke(callback,context,null,method.getParameterTypes()[2].getConstructor().newInstance());
    }
    static void run() throws Exception {
        var model=new mchorse.bbs_mod.cubic.data.model.Model(null);
        var groups=new LinkedHashMap<String,mchorse.bbs_mod.cubic.data.model.ModelGroup>();
        MotionClip.baseline().forEach((name,bind)->{
            var group=new mchorse.bbs_mod.cubic.data.model.ModelGroup(name);
            group.initial.translate.set(bind.origin());group.initial.rotate.set(bind.rotate());groups.put(name,group);
        });
        MotionClip.baseline().forEach((name,bind)->{
            if(bind.parent()==null) model.topGroups.add(groups.get(name));
            else groups.get(bind.parent()).children.add(groups.get(name));
        });
        model.initialize();
        String id="kimodo-061-shared-model";
        var instance=new mchorse.bbs_mod.cubic.ModelInstance(id,model,null,null);
        mchorse.bbs_mod.BBSModClient.getModels().models.put(id,instance);
        var film=new Film();var a=film.replays.addReplay();var b=film.replays.addReplay();
        var formA=new ModelForm();formA.model.set(id);a.form.set(formA);
        var formB=new ModelForm();formB.model.set(id);b.form.set(formB);
        var arm=new mchorse.bbs_mod.utils.pose.PoseTransform();arm.rotate.z=75;
        formB.pose.get().transforms.put("left_arm",arm);
        var ea=new StubEntity();ea.setForm(formA);var eb=new StubEntity();eb.setForm(formB);
        var menu=new UIDashboard();menu.orbitUI.setControl(false);
        var panel=new UIFilmPanel(menu);
        field(UIDataDashboardPanel.class,"data").set(panel,film);
        field(UIFilmPanel.class,"selectedMainEditorPanel").set(panel,panel.replayEditor);
        panel.replayEditor.setFilm(film);panel.replayEditor.setReplay(a);
        var controller=panel.getController();
        controller.editorController=new FilmEditorController(film,controller);
        controller.getEntities().put(a.getId(),ea);controller.getEntities().put(b.getId(),eb);
        menu.main.add(panel);
        var ambient=FilmControllerContext.instance;
        var entitiesBefore=ambient.entities;var entityBefore=ambient.entity;var replayBefore=ambient.replay;
        var cameraField=field(FilmControllerContext.class,"camera");
        var cameraBefore=cameraField.get(ambient);var targetBefore=ambient.gizmoTarget;var viewBefore=ambient.gizmoView;
        boolean enabledBefore=KimodoSettings.rootGizmo.get(),gizmosBefore=mchorse.bbs_mod.BBSSettings.gizmos.get();
        try {
            ambient.entities=new HashMap<>();ambient.entity=eb;ambient.replay=b;
            var foreign=ambient.entities;
            var pa=KimodoSkeletonTool.points(controller,a);
            var pb=KimodoSkeletonTool.points(controller,b);
            var stable=new Vector3f(pa.get("left_elbow"));
            check(pa.size()==MotionClip.baseline().size(),"skeleton captures all actual joint pivots");
            check(stable.distance(pb.get("left_elbow"))>.01F,"two actors sharing one model retain distinct poses");
            check(pa.get("left_elbow").equals(stable),"actor B evaluation cannot mutate copied actor A pivots");
            var again=KimodoSkeletonTool.points(controller,a);
            check(again.get("left_elbow").distance(stable)<.00001F,"A after B evaluates A rather than shared live pose");
            check(ambient.entities==foreign && ambient.entity==eb && ambient.replay==b,"matrix sampling restores ambient actor context");
            try { KimodoRootNodes.withActor(controller,a,()->{throw new IllegalStateException("probe");}); }
            catch(IllegalStateException expected) { checks++; }
            check(ambient.entities==foreign && ambient.entity==eb && ambient.replay==b,"failed matrix sampling restores ambient actor context");

            KimodoSettings.rootGizmo.set(true);mchorse.bbs_mod.BBSSettings.gizmos.set(true);
            KimodoRootNodes.insert(a,0);KimodoRootNodes.move(a,0,4,7);
            KimodoRootGizmoTool.select(controller,a);
            controller.stopGizmoInteraction(); // This exact path previously erased the root selection.
            check(KimodoRootGizmoTool.ownsRoot(controller),"root remains selected after BBS mouse-release stop");
            var expected=KimodoRootNodes.world(KimodoRootNodes.basis(controller,a),4,7);
            ambient.entities=controller.getEntities();ambient.entity=ea;ambient.replay=a;
            cameraField.set(ambient,cameraField.getType().getConstructor().newInstance());
            ambient.gizmoTarget=controller.getEditTarget();ambient.gizmoView=new Matrix4f();
            var draw=mchorse.bbs_mod.api.client.events.FilmGizmoEvents.DRAW.invoker();
            Gizmo.INSTANCE.forgetPlacement();
            check(draw(draw,ambient),"real draw callback still claims root after release");
            var origin=new Vector3d();panel.getCamera().view.identity();panel.getCamera().position.set(0,0,0);
            check(Gizmo.INSTANCE.computeWorldOrigin(panel.getCamera(),origin) && origin.distance(new Vector3d(expected))<.0001,"gizmo visual captured at horizontal root world location");
            var transform=mchorse.bbs_mod.ui.film.replays.UIReplaysEditorUtils.getFilmGizmoTransform(panel,0);
            check(transform==KimodoRootGizmoTool.transformFor(controller),"native placement mixin routes to horizontal root adapter");
            panel.preview.area.set(0,0,800,600);menu.context.mouseX=400;menu.context.mouseY=300;
            var tools=controller.getChildren(KimodoRootGizmoTool.class);
            check(!tools.isEmpty(),"actual controller owns registered root tool");
            var interaction=field(controller.getClass(),"gizmo").get(controller);
            var start=interaction.getClass().getDeclaredMethod("startGizmo",mchorse.bbs_mod.ui.framework.UIContext.class,int.class);
            start.setAccessible(true);
            var oldProperties=a.properties.toData().copy();
            for(int pass=0;pass<2;pass++) {
                check(Boolean.TRUE.equals(start.invoke(interaction,menu.context,Gizmo.STENCIL_XZ)),"native root gizmo starts drag after release "+pass);
                check(transform.isEditing(),"native gesture is active "+pass);
                var point=KimodoRootNodes.world(KimodoRootNodes.basis(controller,a),5+pass,8+pass);
                transform.setT(null,point.x,point.y,point.z);
                controller.stopGizmoInteraction();
                check(!transform.isEditing() && KimodoRootGizmoTool.ownsRoot(controller),"release ends gesture and preserves next drag target "+pass);
                check(Math.abs(KimodoRootNodes.sample(a,0).translate.x-(5+pass))<.0001,"gesture writes independent horizontal root "+pass);
                check(draw(draw,ambient),"visual registration survives completed drag "+pass);
            }
            check(oldProperties.equals(a.properties.toData()),"gizmo leaves mapped bone tracks untouched");
            panel.replayEditor.setReplay(b);
            check(!KimodoRootGizmoTool.ownsRoot(controller),"switching actors drops root ownership");
            panel.replayEditor.setReplay(a);
            KimodoSettings.rootGizmo.set(false);
            check(!KimodoRootGizmoTool.ownsRoot(controller),"root gizmo toggle removes ownership");

            var controls=new KimodoControls(panel,()->a);controls.w(300);controls.resize();
            var prompt=(mchorse.bbs_mod.ui.framework.elements.input.text.UITextarea<?>)field(KimodoControls.class,"nativeStripPrompt").get(controls);
            check(prompt.area.h>=72,"panel preserves readable multiline prompt height");
            var section=controls.getChildren(UISection.class).stream().filter(s->s.title.label.get().equals(KimodoText.text("viewport_options"))).findFirst().orElseThrow();
            section.setExpanded(false);section.toggle();section.toggle();
            var rebuilt=new KimodoControls(panel,()->a);
            check(rebuilt.getChildren(UISection.class).stream().anyMatch(s->s.title.label.get().equals(KimodoText.text("viewport_options")) && !s.isExpanded()),"panel folds survive editor rebuild");
        } finally {
            controller.stopGizmoInteraction();KimodoRootGizmoTool.clear(controller);menu.main.remove(panel);
            ambient.entities=entitiesBefore;ambient.entity=entityBefore;ambient.replay=replayBefore;
            cameraField.set(ambient,cameraBefore);ambient.gizmoTarget=targetBefore;ambient.gizmoView=viewBefore;
            KimodoSettings.rootGizmo.set(enabledBefore);mchorse.bbs_mod.BBSSettings.gizmos.set(gizmosBefore);
            mchorse.bbs_mod.api.client.events.FilmEvents.SHUTDOWN.invoker().onFilmShutdown(controller.editorController);
            mchorse.bbs_mod.BBSModClient.getModels().models.remove(id);
        }
        System.out.println("BBS_KIMODO_FEATURE_061_OK "+checks);
    }
}
