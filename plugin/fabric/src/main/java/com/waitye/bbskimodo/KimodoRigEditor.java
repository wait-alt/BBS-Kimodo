package com.waitye.bbskimodo;

import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import com.google.gson.JsonParser;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.l10n.keys.IKey;
import mchorse.bbs_mod.ui.dashboard.UIDashboard;
import mchorse.bbs_mod.ui.dashboard.panels.UIDashboardPanel;
import mchorse.bbs_mod.ui.film.UIFilmPanel;
import mchorse.bbs_mod.ui.framework.elements.UIElement;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.utils.UISplitter;
import mchorse.bbs_mod.ui.framework.elements.buttons.*;
import mchorse.bbs_mod.ui.framework.elements.input.UITrackpad;
import mchorse.bbs_mod.ui.framework.elements.input.list.UIStringList;
import mchorse.bbs_mod.ui.framework.elements.input.text.UITextbox;
import mchorse.bbs_mod.ui.framework.elements.overlay.*;
import mchorse.bbs_mod.ui.utils.UI;
import mchorse.bbs_mod.ui.utils.bones.UIBoneTreeList;
import mchorse.bbs_mod.ui.forms.editors.panels.widgets.UIModelPicker;
import mchorse.bbs_mod.ui.model_editor.UIModelEditorRenderer;
import mchorse.bbs_mod.utils.pose.*;
import org.joml.Quaternionf;

/** Detached model calibration. No source model, film or replay is edited by this screen. */
final class KimodoRigEditor extends UIElement {
    private RigProfile draft;
    private final Deque<RigProfile> undo=new ArrayDeque<>(),redo=new ArrayDeque<>();
    private final UIBoneTreeList tree;
    private final UIStringList roles;
    private final UIModelEditorRenderer viewport;
    private final KimodoRigNodes targetNodes=new KimodoRigNodes();
    private final KimodoReferenceSkeleton reference;
    private final UIElement treePane=pane("目标模型 / 骨骼树"),targetPane=pane("模型预览"),referencePane=new UIElement(),rightPane=pane("映射与校准"),centerPane=new UIElement();
    private final UISplitter treeSplit=UISplitter.fraction("kimodo.rig.tree",.16F,.10F,.24F),rightSplit=UISplitter.fraction("kimodo.rig.options",.30F,.24F,.40F),referenceSplit=UISplitter.fraction("kimodo.rig.reference",.52F,.30F,.70F);
    private boolean showReference=true;
    private boolean quickAssign;
    private final UITextbox chain=new UITextbox(4096,null),file=new UITextbox(4096,null);
    private final UITrackpad unit=new UITrackpad(),facing=new UITrackpad(),ground=new UITrackpad(),rx=new UITrackpad(),ry=new UITrackpad(),rz=new UITrackpad();
    private String role="Move_X",picked="",message="选择模型 → 自动识别 → 检查朝向与测试动作 → 保存。仅根运动必需，其余关节均可留空。",test="stand";
    private String section="映射";
    private ModelForm preview;
    private long testStart=System.nanoTime();
    private boolean refresh,skeleton=true,nodes=true,allBones=false,structureValid;
    private double shownRx,shownRy,shownRz;
    private long nextStructureCheck;
    private String pendingModel;
    private long modelDeadline,nextModelCheck;
    KimodoRigEditor(String model) {
        tree=new UIBoneTreeList(values -> {if(!values.isEmpty())pick(values.get(0));}) {
            @Override protected void renderElementPart(UIContext context,String element,int i,int x,int y,boolean hover,boolean selected) {
                super.renderElementPart(context,element,i,x,y,hover,selected);
                if(!isMappedBone(element))return;
                int textX=x+rowContentX(element);
                int available=x+area.w-textX-8;
                if(available<=0)return;
                String label=context.batcher.getFont().limitToWidth(element,available);
                int textWidth=Math.min(context.batcher.getFont().getWidth(label),available);
                int rowHeight=Math.max(10,rowHeight());
                int fontHeight=context.batcher.getFont().getHeight();
                int top=y+Math.max(1,(rowHeight-fontHeight)/2-2);
                int bottom=Math.min(y+rowHeight-1,top+fontHeight+4);
                int left=textX-3,right=Math.min(x+area.w-2,textX+textWidth+3);
                if(right<=left||bottom<=top)return;
                int color=mchorse.bbs_mod.utils.colors.Colors.setA(0xff5ad2bd,selected||hover?.88F:.55F);
                context.batcher.box(left,top,right,top+1,color);
                context.batcher.box(left,bottom-1,right,bottom,color);
                context.batcher.box(left,top,left+1,bottom,color);
                context.batcher.box(right-1,top,right,bottom,color);
            }
        };
        roles=new UIStringList(values -> {if(!values.isEmpty())selectRole(values.get(0),false);}) {
            @Override protected String elementToString(mchorse.bbs_mod.ui.framework.UIContext context,int i,String element) {
                var bones=draft==null?List.<String>of():draft.mapping().getOrDefault(element,List.of());
                return (bones.isEmpty()?"○ ":"✓ ")+RigSemantics.label(element)+" → "+(bones.isEmpty()?"未映射":String.join(", ",bones));
            }
            @Override protected boolean sortElements(){return false;}
        };
        roles.setList(new ArrayList<>(RigSemantics.ROLES));roles.setCurrentScroll(role);
        reference=new KimodoReferenceSkeleton(value->selectRole(value,true),()->role,()->draft==null?Set.of():draft.mapping().keySet());
        viewport=new UIModelEditorRenderer(){
            @Override public void render(mchorse.bbs_mod.ui.framework.UIContext context){targetNodes.clear();animate();if(!picked.isEmpty())highlight(picked);NewIKCompat.runtime().renderDetached(()->super.render(context));drawTargetNodes(context);}
            @Override public boolean subMouseClicked(UIContext context){
                if(context.mouseButton==0&&!mchorse.bbs_mod.graphics.window.Window.isShiftPressed()&&skeleton&&nodes&&structureValid&&targetNodes.matches(area.x,area.y,area.w,area.h)){
                    String bone=targetNodes.hit(context.mouseX,context.mouseY);if(bone!=null){pick(bone);return true;}
                }
                return super.subMouseClicked(context);
            }
            @Override protected void renderUserModel(mchorse.bbs_mod.ui.framework.UIContext context){
                super.renderUserModel(context);
                if(skeleton&&draft!=null){
                    // The model pick pass binds the main framebuffer with its full-window viewport.
                    // Restore this preview's viewport before projecting the skeleton into it.
                    setupViewport(context);
                    drawSkeleton(context,this.entity);
                }
            }
        };
        viewport.onPick((bone,cube)->{pick(bone);return true;});
        var choose=new UIButton(IKey.raw("选择模型"),b -> UIModelPicker.open(getContext(),draft==null?"":draft.model(),this::load));
        choose.relative(this).xy(6,6).w(.24F,-9).h(22);
        var suggest=new UIButton(IKey.raw("自动识别主要骨骼"),b->run(()->{calibrate();change(RigProfiles.suggest(requireDraft()));message="自动识别完成；已映射 "+draft.mapping().size()+" 个关节。请检查缺失项、左右及五项测试。";}));
        suggest.relative(this).x(.24F).y(6).w(.25F,-3).h(22);
        var history=UI.row(new UIButton(IKey.raw("撤销"),b->history(false)),new UIButton(IKey.raw("重做"),b->history(true)));
        history.relative(this).x(.49F).y(6).w(.22F,-3).h(22);
        var save=new UIButton(IKey.raw("校验并保存适配"),b->run(this::saveProfile));
        save.relative(this).x(.71F).y(6).w(.29F,-6).h(22);
        save.color(0x277b69,0x32947e);suggest.color(0x345d80,0x416f96);
        tree.relative(treePane).xy(4,28).w(1F,-8).h(1F,-32);
        var views=UI.row(new UIButton(IKey.raw("正面"),b->viewport.setRotation(0,0)),new UIButton(IKey.raw("侧面"),b->viewport.setRotation(90,0)),new UIButton(IKey.raw("重置"),b->viewport.reset()));
        views.relative(targetPane).xy(6,28).w(1F,-12).h(22);
        viewport.relative(targetPane).xy(2,54).w(1F,-4).h(1F,-76);
        reference.full(referencePane);
        var targetHint=UI.label(()->"点击骨架节点选骨 · 校验："+testTitle(test));
        targetHint.relative(targetPane).x(6).y(1F,-18).w(1F,-12).h(16);
        treePane.add(tree);targetPane.add(views,viewport,targetHint);referencePane.add(reference);centerPane.add(targetPane,referencePane);
        var right=new UIElement();right.relative(rightPane).xy(6,58).w(1F,-12).h(1F,-64);
        var mapping=new UIElement();mapping.full(right);
        roles.relative(mapping).xy(0,0).w(1F).h(1F,-110);
        chain.relative(mapping).x(0).y(1F,-104).w(1F).h(20);chain.tooltip(IKey.raw("当前语义关节的目标链，逗号分隔、祖先在前；修改后点击应用链文本。指派会将已占用骨骼移至当前关节，可撤销。"));
        var assign=UI.row(new UIButton(IKey.raw("指派"),b->run(()->assignBone(false))),
            new UIButton(IKey.raw("追加"),b->run(()->assignBone(true))),
            new UIButton(IKey.raw("清空当前"),b->run(()->clearMapping(false))));
        assign.relative(mapping).x(0).y(1F,-78).w(1F).h(22);
        var chainActions=UI.row(new UIButton(IKey.raw("应用链文本"),b->run(this::applyChain)),
            new UIButton(IKey.raw("左右镜像"),b->run(this::mirror)),
            new UIButton(IKey.raw("清空全部"),b->run(()->clearMapping(true))));
        chainActions.relative(mapping).x(0).y(1F,-52).w(1F).h(22);
        var progress=UI.label(()->draft==null?"请选择有骨骼的人形模型":(draft.root()==null?"根运动未配置":"根运动已配置")+" · 已映射 "+draft.mapping().size()+" · 其余可选");
        progress.relative(mapping).x(0).y(1F,-24).w(1F).h(20);mapping.add(roles,chain,assign,chainActions,progress);
        unit.limit(.01,100000).increment(.1);facing.limit(-360,360).increment(1);ground.limit(-100000,100000).increment(.1);
        for(var pad:List.of(rx,ry,rz))pad.limit(-180,180).increment(.1);
        var physical=UI.column(4,0,24,UI.labelRow(IKey.raw("单位/米"),unit),UI.labelRow(IKey.raw("朝向°"),facing),UI.labelRow(IKey.raw("地面偏移"),ground));
        var rotation=UI.column(4,0,24,UI.labelRow(IKey.raw("校准 X°"),rx),UI.labelRow(IKey.raw("校准 Y°"),ry),UI.labelRow(IKey.raw("校准 Z°"),rz));
        var calibration=new UIButton(IKey.raw("应用当前校准"),b->run(this::calibrate));calibration.h(22);
        ground.tooltip(IKey.raw("目标模型坐标单位的竖直偏移；正值抬高动作。立方体通常 16 单位/米，BOBJ 通常 1。"));
        var helper=UI.column(4,0,24,new UIButton(IKey.raw("所选骨保持"),b->run(()->setHelper("keep"))),
            new UIButton(IKey.raw("忽略"),b->run(()->setHelper("ignore"))),
            new UIButton(IKey.raw("跟随当前语义"),b->run(()->setHelper("follow:"+role))));
        var clearHelper=new UIButton(IKey.raw("清除所选骨辅助策略（可重新映射）"),b->run(()->setHelper(null)));clearHelper.h(22);
        var display=UI.column(4,0,24,new UIToggle(IKey.raw("显示主要骨架线"),true,b->skeleton=b.getValue()),
            new UIToggle(IKey.raw("显示骨骼节点（点击选骨）"),true,b->{nodes=b.getValue();targetNodes.clear();}),
            new UIToggle(IKey.raw("显示全部辅助骨（诊断）"),false,b->allBones=b.getValue()),
            new UIToggle(IKey.raw("显示 Kimodo 参考骨架"),true,b->{showReference=b.getValue();resize();}),
            new UIToggle(IKey.raw("参考骨架：显示手指与全部节点"),false,b->reference.details=b.getValue()),
            new UIToggle(IKey.raw("参考骨架：地板网格"),true,b->reference.grid=b.getValue()),
            new UIButton(IKey.raw("重置参考骨架视角"),b->reference.resetView()),
            new UIButton(IKey.raw("重置面板宽度"),b->{treeSplit.reset();rightSplit.reset();referenceSplit.reset();}),
            new UIButton(IKey.raw("重新捕获结构"),b->run(this::recapture)));
        var calibrationSection=UI.scrollView(4);calibrationSection.full(right);
        calibrationSection.add(UI.label(IKey.raw("整体尺寸与生成朝向")),physical,UI.label(IKey.raw("当前语义关节的旋转偏移")),rotation,calibration);
        var auxiliary=UI.scrollView(4);auxiliary.full(right);auxiliary.add(UI.label(IKey.raw("同一肢体的额外轨道可跟随当前语义")),helper,clearHelper,UI.label(IKey.raw("骨架显示与结构")),display);
        var files=UI.scrollView(6);files.full(right);
        var tabs=UI.row();
        for(var entry:List.of(Map.entry("映射",mapping),Map.entry("校准",calibrationSection),Map.entry("显示",auxiliary),Map.entry("文件",files))) {
            String title=entry.getKey();var page=entry.getValue();
            tabs.add(new UIButton((IKey)()->section.equals(title)?"["+title+"]":title,b->{right.removeAll();right.add(page);section=title;right.resize();}));
        }
        tabs.relative(rightPane).xy(6,28).w(1F,-12).h(24);right.add(mapping);rightPane.add(tabs,right);
        var tests=UI.row();for(String mode:List.of("stand","raise","knee","turn","walk")) {
            String title=testTitle(mode);
            tests.add(new UIButton((IKey)()->test.equals(mode)?"● "+title:title,b->run(()->{calibrate();validate();test=mode;testStart=System.nanoTime();message="校验预览："+title+"。"+testHint(mode);} )));
        }
        tests.add(new UIButton(IKey.raw("检查映射"),b->run(this::validate)));tests.relative(this).x(6).y(1F,-76).w(1F,-12).h(24);
        file.w(1F).h(24);
        var exchange=UI.row(new UIButton(IKey.raw("导入"),b->run(()->{Path path=Path.of(file.getText());if(Files.size(path)>2*1024*1024)throw new IllegalArgumentException("Profile 超过 2 MiB");var p=RigProfile.parse(JsonParser.parseString(Files.readString(path)).getAsJsonObject());
            if(draft==null)throw new IllegalArgumentException("请先选择目标模型");p=p.forModel(draft.model());var instance=BBSModClient.getModels().getModel(draft.model());if(instance==null)throw new IllegalArgumentException("目标模型未加载");RigModelAdapter.verify(p,draft.model(),instance.model);change(p);message="已导入适配，并绑定到当前模型。";})),
            new UIButton(IKey.raw("导出"),b->run(()->{calibrate();validate();Path path=Path.of(file.getText());Files.writeString(path,draft.toJson().toString(),StandardOpenOption.CREATE_NEW);message="已导出："+path;})));
        exchange.h(24);files.add(UI.label(IKey.raw("适配配置文件 / JSON")),file,exchange,UI.label(IKey.raw("导出不会覆盖已有文件")));
        var status=UI.label(()->message).tooltip((IKey)()->message);status.relative(this).x(12).y(1F,-40).w(1F,-24).h(34);
        var selection=UI.label(()->(quickAssign?"待指派：":"当前关节：")+RigSemantics.label(role)+" → "+(draft==null?"未映射":String.join(", ",draft.mapping().getOrDefault(role,List.of())))+" | 所选目标骨："+(picked.isEmpty()?"未选择":picked)).tooltip((IKey)()->message);
        selection.relative(this).xy(12,38).w(1F,-24).h(18);
        treeSplit.measure(this).onChange(this::resize);rightSplit.measure(this).fromEnd().onChange(this::resize);referenceSplit.measure(centerPane).onChange(this::resize);
        for(var split:List.of(treeSplit,rightSplit,referenceSplit)){
            split.tooltip(IKey.raw("左右拖动调整宽度；双击恢复默认"));
            split.rendering(c->{var a=split.area;c.batcher.box(a.x,a.y,a.ex(),a.ey(),a.isInside(c)?0xff5b92ba:0xff273c50);c.batcher.box(a.mx()-1,a.my()-18,a.mx()+1,a.my()+18,0xff83a9ca);});
        }
        centerPane.add(referenceSplit);
        add(choose,suggest,history,save,selection,treePane,centerPane,rightPane,treeSplit,rightSplit,tests,status);
        if(model!=null&&!model.isBlank())load(model);
    }
    private static UIElement pane(String title){return new UIElement(){@Override public void render(UIContext c){
        c.batcher.box(area.x,area.y,area.ex(),area.ey(),0xff16212d);c.batcher.box(area.x,area.y,area.ex(),area.y+24,0xff24374a);
        c.batcher.text(c.batcher.getFont().limitToWidth(title,Math.max(0,area.w-12)),area.x+6,area.y+7,0xffdcebf7);super.render(c);}};}
    @Override protected void afterResizeApplied(){
        super.afterResizeApplied();float left=treeSplit.getValue(),right=rightSplit.getValue(),middle=referenceSplit.getValue();
        treePane.relative(this).xy(6,64).w(left,-10).h(1F,-148);
        centerPane.relative(this).x(left,4).y(64).w(1-left-right,-8).h(1F,-148);
        rightPane.relative(this).x(1-right,4).y(64).w(right,-10).h(1F,-148);
        treeSplit.relative(this).x(left,-3).y(64).w(6).h(1F,-148);
        rightSplit.relative(this).x(1-right,-3).y(64).w(6).h(1F,-148);
        targetPane.relative(centerPane).xy(0,0).w(showReference?middle:1,showReference?-4:0).h(1F);
        referencePane.relative(centerPane).x(middle,4).y(0).w(1-middle,-4).h(1F);
        referenceSplit.relative(centerPane).x(middle,-3).y(0).w(6).h(1F);
        referencePane.setVisible(showReference);referenceSplit.setVisible(showReference);
    }
    @Override public void render(UIContext c){pollModel();c.batcher.box(area.x,area.y,area.ex(),area.ey(),0xff101923);
        c.batcher.box(area.x+6,area.y+34,area.ex()-6,area.y+59,0xff1e3042);
        c.batcher.box(area.x+6,area.ey()-46,area.ex()-6,area.ey()-4,0xff1e3042);super.render(c);}
    private static String testTitle(String mode){return switch(mode){case "raise"->"抬手";case "knee"->"屈膝";case "turn"->"转身";case "walk"->"行走";default->"站立";};}
    private static String testHint(String mode){return switch(mode){case "knee"->"左大腿向前抬起，小腿向后弯曲。";case "walk"->"原地交替抬腿，膝盖向后弯曲，双臂反向摆动。";case "raise"->"双臂向身体两侧抬起。";case "turn"->"以根节点为中心左右转身。";default->"检查站姿、左右与整体朝向；不会改变生成设置。";};}
    private RigProfile requireDraft(){if(draft==null)throw new IllegalArgumentException("请先选择模型");return draft;}
    private String requirePicked(){if(picked.isEmpty())throw new IllegalArgumentException("请在视口或骨骼树中选骨");return picked;}
    private void assignBone(boolean append){
        String bone=requirePicked();calibrate();var p=requireDraft();
        var values=new ArrayList<>(append?p.mapping().getOrDefault(role,List.of()):List.<String>of());
        if(!values.contains(bone))values.add(bone);
        var previous=new ArrayList<String>();p.mapping().forEach((r,chain)->{if(!r.equals(role)&&chain.contains(bone))previous.add(RigSemantics.label(r));});
        boolean helper=p.helpers().containsKey(bone);
        var updated=p.assignMapping(role,values);change(updated);quickAssign=false;refreshFields();
        message="已"+(append?"追加":"指派")+"「"+bone+"」至 "+RigSemantics.label(role)
            +(previous.isEmpty()?"":"；已从 "+String.join("、",previous)+" 移出")+(helper?"；已移除该骨骼的辅助策略":"")+"。可撤销；校验后保存生效。";
    }
    private void clearMapping(boolean all){
        // Clearing mappings must work on an incomplete draft and must never arm a new pick.
        calibrate();var p=requireDraft();var updated=all?p.clearMappings():p.withMapping(role,List.of());
        change(updated);quickAssign=false;refreshFields();
        message=all?"已清空全部关节映射；可撤销。请配置根运动节点后校验保存，其余关节可留空。"
            :"已清空 "+RigSemantics.label(role)+" 的映射；其他关节保留。可撤销；修改尚未保存。";
    }
    private void applyChain(){
        var values=Arrays.stream(chain.getText().split(",")).map(String::trim).filter(s->!s.isEmpty()).toList();
        if(values.isEmpty()){clearMapping(false);return;}
        calibrate();change(requireDraft().withMapping(role,values));quickAssign=false;refreshFields();
        message="已应用 "+RigSemantics.label(role)+" 的关节链；可撤销，校验后保存生效。";
    }
    private void selectRole(String value,boolean arm){run(()->{if(draft!=null)calibrate();role=value;quickAssign=arm;roles.setCurrentScroll(role);refreshFields();message=RigSemantics.label(role)+(arm?"：请点击目标模型或左侧树中的骨骼，完成指派。":"：选择目标骨骼后点击指派。");});}
    private void pick(String bone){picked=bone;tree.setCurrentScroll(bone);
        if(quickAssign){run(()->assignBone(false));}
        else message="所选骨："+bone+"；当前语义："+role;
    }
    private void saveProfile() {
        calibrate();
        validate();
        RigProfiles.save(draft);
        message = "已保存模型骨架适配：" + RigProfiles.path(draft.model());

        UIContext context = getContext();
        if (context == null || !(context.menu instanceof UIDashboard dashboard)) return;
        var panel = dashboard.getPanel(UIFilmPanel.class);
        if (panel == null || panel.replayEditor == null) return;
        var replay = panel.replayEditor.getReplay();
        if (replay != null && replay.form.get() instanceof ModelForm form && draft.model().equals(form.model.get())) {
            panel.replayEditor.updateChannelsList();
        }
    }

    private boolean isMappedBone(String bone){
        if(draft==null)return false;
        if(draft.helpers().getOrDefault(bone, "").startsWith("follow:"))return true;
        for(var mapping:draft.mapping().values())if(mapping.contains(bone))return true;
        return false;
    }
    private void load(String model){run(()->{
        quickAssign=false;targetNodes.clear();
        var instance=BBSModClient.getModels().getModel(model);
        if(instance==null){if(!model.equals(pendingModel))modelDeadline=System.nanoTime()+30_000_000_000L;pendingModel=model;nextModelCheck=System.nanoTime()+250_000_000L;message="正在加载模型："+model+"；完成后自动打开。";return;}
        pendingModel=null;
        RigProfiles.invalidate(model);var structure=RigModelAdapter.inspect(model,instance.model);RigProfile saved=null;String loadError=null;
        try{saved=RigProfiles.read(model);}catch(IllegalArgumentException invalid){loadError=invalid.getMessage();}
        if(preview!=null)DetachedPose.clear(preview);draft=saved==null?RigProfiles.suggest(structure):saved;structureValid=draft.fingerprint().equals(structure.fingerprint());nextStructureCheck=0;undo.clear();redo.clear();picked="";test="stand";
        preview=new ModelForm();preview.model.set(model);preview.boneTracks.set(true);viewport.form=preview;
        tree.fillBones(instance.model,List.of());file.setText(RigProfiles.path(model).resolveSibling("profile-export.json").toString());refreshFields();
        message=saved!=null&&!saved.fingerprint().equals(structure.fingerprint())?"结构已变化；旧 profile 仅供查看，请点击“重新捕获结构”并重新映射。":"模型："+model+" / "+structure.backend()+" / "+structure.skeleton().size()+" 骨骼；请确认映射与校准。";
        if(loadError!=null)message="已加载当前模型，可重新映射。旧适配文件无法读取（原文件保留）："+loadError;
    });}
    private void pollModel(){if(pendingModel==null||System.nanoTime()<nextModelCheck)return;
        if(System.nanoTime()>modelDeadline){message="模型加载超时："+pendingModel+"。请确认模型文件可用后重新选择。";pendingModel=null;return;}
        load(pendingModel);
    }
    private void change(RigProfile value){if(value.equals(draft))return;targetNodes.clear();nextStructureCheck=0;if(draft!=null){undo.push(draft);while(undo.size()>100)undo.removeLast();}redo.clear();draft=value;refreshFields();test="stand";}
    private void history(boolean forward){var from=forward?redo:undo;var to=forward?undo:redo;if(from.isEmpty())return;targetNodes.clear();to.push(draft);draft=from.pop();nextStructureCheck=0;refreshFields();test="stand";}
    private void refreshFields(){if(draft==null)return;refresh=true;try{chain.setText(String.join(",",draft.mapping().getOrDefault(role,List.of())));unit.setValue(draft.pixelsPerUnit());facing.setValue(draft.facingDegrees());ground.setValue(draft.ground());
        var q=draft.calibration().get(role);var e=q==null?new org.joml.Vector3f():mchorse.bbs_mod.utils.joml.Matrices.toEulerZYXRadians(q.quat(),new org.joml.Vector3f());rx.setValue(Math.toDegrees(e.x));ry.setValue(Math.toDegrees(e.y));rz.setValue(Math.toDegrees(e.z));shownRx=rx.getValue();shownRy=ry.getValue();shownRz=rz.getValue();}finally{refresh=false;}}
    private void calibrate(){if(refresh)return;var p=requireDraft();var offsets=new TreeMap<>(p.calibration());
        // Keep untouched quaternions exact; an Euler round-trip can otherwise create phantom undo steps.
        if(rx.getValue()!=shownRx||ry.getValue()!=shownRy||rz.getValue()!=shownRz){var q=new Quaternionf().rotationZYX((float)Math.toRadians(rz.getValue()),(float)Math.toRadians(ry.getValue()),(float)Math.toRadians(rx.getValue()));if(Math.abs(q.w)> .9999999F)offsets.remove(role);else offsets.put(role,new RigProfile.Rotation(q));}
        var value=p.calibrated((float)unit.getValue(),(float)facing.getValue(),(float)ground.getValue(),offsets);if(!value.equals(p))change(value);}
    private void setHelper(String policy){calibrate();change(requireDraft().helper(requirePicked(),policy));}
    private void mirror(){calibrate();var p=requireDraft();String other=role.startsWith("left_")?role.replace("left_","right_"):role.startsWith("right_")?role.replace("right_","left_"):
        role.startsWith("soma:Left")?role.replace("soma:Left","soma:Right"):role.startsWith("soma:Right")?role.replace("soma:Right","soma:Left"):null;if(other==null)throw new IllegalArgumentException("当前语义没有左右镜像");
        var chain=new ArrayList<String>();for(String bone:p.mapping().getOrDefault(role,List.of())){String opposite=bone.replace("left","@side@").replace("right","left").replace("@side@","right").replace("Left","@Side@").replace("Right","Left").replace("@Side@","Right");
            if(opposite.equals(bone))opposite=bone.endsWith(".L")?bone.substring(0,bone.length()-2)+".R":bone.endsWith(".R")?bone.substring(0,bone.length()-2)+".L":bone.endsWith("_L")?bone.substring(0,bone.length()-2)+"_R":bone.endsWith("_R")?bone.substring(0,bone.length()-2)+"_L":bone;
            String name=opposite;if(name.equals(bone)||p.skeleton().stream().noneMatch(b->b.name().equals(name)))throw new IllegalArgumentException("无法确认镜像骨，请手工指定："+bone);chain.add(name);}
        if(chain.isEmpty())throw new IllegalArgumentException("请先映射当前侧");change(p.withMapping(other,chain));message="已填入 "+other+"；请校验视口中的左右和父链。";}
    private void recapture(){var p=requireDraft();var instance=BBSModClient.getModels().getModel(p.model());if(instance==null)throw new IllegalArgumentException("模型未加载");change(RigModelAdapter.inspect(p.model(),instance.model));RigProfiles.invalidate(p.model());tree.fillBones(instance.model,List.of());picked="";message="已重新捕获当前结构；请重新映射、校准并保存。可撤销查看旧映射。";}
    private void validate(){var p=requireDraft();var instance=BBSModClient.getModels().getModel(p.model());if(instance==null)throw new IllegalArgumentException("模型未加载");RigModelAdapter.verify(p,p.model(),instance.model);structureValid=true;
        var warnings=p.diagnostics();message="根运动及已配置关节有效；未映射关节跳过，不阻止生成。请进行五项视口测试。"+(warnings.isEmpty()?"":" 提醒："+String.join("；",warnings));}
    private void animate(){if(draft==null||preview==null)return;try{
        if(System.nanoTime()>=nextStructureCheck){nextStructureCheck=System.nanoTime()+250_000_000L;var instance=BBSModClient.getModels().getModel(draft.model());structureValid=instance!=null&&draft.fingerprint().equals(RigModelAdapter.inspect(draft.model(),instance.model).fingerprint());if(!structureValid)message="模型结构已变化；请重新捕获结构并重新校准。";}
        if(!structureValid){DetachedPose.clear(preview);preview.pose.setRuntimeValue(null);return;}draft.requireComplete();var semantic=calibrationPose(test,(System.nanoTime()-testStart)/1e9);var values=RigRetarget.forward(draft,semantic);var pose=new Pose();values.forEach((bone,value)->pose.transforms.put(bone,MotionWriter.pose(value)));preview.pose.setRuntimeValue(pose);DetachedPose.set(preview,pose);}catch(RuntimeException invalid){DetachedPose.clear(preview);preview.pose.setRuntimeValue(new Pose());}}
    static Map<String,MotionClip.Value> calibrationPose(String mode,double time){var result=new LinkedHashMap<String,MotionClip.Value>();for(String name:MotionClip.BONES)result.put(name,new MotionClip.Value(new float[]{0,0,0,1},new float[3]));
        // Canonical Star faces -Z: +X swings a downward thigh forward; knees bend with -X.
        double wave=Math.sin(time*2);switch(mode){case "raise"->{rotate(result,"left_arm",0,0,-1.3F);rotate(result,"right_arm",0,0,1.3F);}case "knee"->{rotate(result,"left_leg",.6F,0,0);rotate(result,"left_knee",-1.2F,0,0);}case "turn"->rotate(result,"Move_X",0,(float)(wave*1.2),0);
            case "walk"->{rotate(result,"left_leg",(float)(wave*.5),0,0);rotate(result,"right_leg",(float)(-wave*.5),0,0);rotate(result,"left_knee",(float)-Math.max(0,wave*.8),0,0);rotate(result,"right_knee",(float)-Math.max(0,-wave*.8),0,0);rotate(result,"left_arm",(float)(-wave*.4),0,0);rotate(result,"right_arm",(float)(wave*.4),0,0);}default->{}}
        return result;}
    private static void rotate(Map<String,MotionClip.Value> pose,String name,float x,float y,float z){var q=new Quaternionf().rotationZYX(z,y,x);pose.put(name,new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},new float[3]));}
    @Override protected void onRemove(UIElement parent){targetNodes.clear();pendingModel=null;if(preview!=null){DetachedPose.clear(preview);preview.pose.setRuntimeValue(null);}nextStructureCheck=0;super.onRemove(parent);}
    Set<String> visibleTargetBones(){
        var visible=new HashSet<String>();if(draft==null)return visible;
        // Show usable unmapped joints too, so a cleared profile can be configured by clicking.
        for(var b:draft.skeleton())if(allBones||!b.name().toLowerCase(Locale.ROOT).matches(".*(finger|thumb|index|middle|ring|pinky|twist|helper|ctrl|control|pole|hair|skirt|eye|jaw|ornament|指|髪|飾).*"))visible.add(b.name());
        draft.mapping().forEach((r,chain)->{if(allBones||RigSemantics.major(r))visible.addAll(chain);});
        if(!picked.isEmpty())visible.add(picked);return visible;
    }
    private void drawTargetNodes(UIContext context){
        if(!nodes||!skeleton||!structureValid)return;
        var a=viewport.area;String hover=targetNodes.hit(context.mouseX,context.mouseY);
        for(var n:targetNodes.backToFront()){
            boolean active=n.bone().equals(picked),over=n.bone().equals(hover);int size=active||over?4:3;
            int x=Math.round(n.x()),y=Math.round(n.y());
            context.batcher.box(Math.max(a.x,x-size-1),Math.max(a.y,y-size-1),Math.min(a.ex(),x+size+1),Math.min(a.ey(),y+size+1),0xff10202e);
            context.batcher.box(Math.max(a.x,x-size),Math.max(a.y,y-size),Math.min(a.ex(),x+size),Math.min(a.ey(),y+size),active?0xffffac45:over?0xffffffff:0xff59e5d1);
        }
        if(hover!=null)context.batcher.textCard(hover,context.mouseX+12,context.mouseY+20);
    }
    private void drawSkeleton(mchorse.bbs_mod.ui.framework.UIContext context,mchorse.bbs_mod.forms.entities.IEntity entity){
        if(!structureValid||preview==null)return;
        var renderer=mchorse.bbs_mod.forms.FormUtilsClient.getRenderer(preview);if(renderer==null)return;
        var matrices=renderer.collectMatrices(entity,context.getTransition());
        boolean depth=org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_DEPTH_TEST),write=org.lwjgl.opengl.GL11.glGetBoolean(org.lwjgl.opengl.GL11.GL_DEPTH_WRITEMASK);
        com.mojang.blaze3d.systems.RenderSystem.disableDepthTest();com.mojang.blaze3d.systems.RenderSystem.depthMask(false);
        try{com.mojang.blaze3d.systems.RenderSystem.setShader(net.minecraft.client.render.GameRenderer::getPositionColorProgram);
            var builder=net.minecraft.client.render.Tessellator.getInstance().getBuffer();builder.begin(net.minecraft.client.render.VertexFormat.DrawMode.DEBUG_LINES,net.minecraft.client.render.VertexFormats.POSITION_COLOR);
            var view=context.render.batcher.getContext().getMatrices().peek().getPositionMatrix();
            var visible=visibleTargetBones();
            var area=viewport.area;targetNodes.begin(area.x,area.y,area.w,area.h);
            if(nodes)for(String name:visible){var entry=matrices.get(name);if(entry!=null&&entry.origin()!=null)targetNodes.add(name,entry.origin().getTranslation(new org.joml.Vector3f()),view,viewport.camera.projection);}
            var parents=new HashMap<String,String>();draft.skeleton().forEach(b->parents.put(b.name(),b.parent()));
            for(var bone:draft.skeleton()){if(!visible.contains(bone.name()))continue;String ancestor=bone.parent();while(ancestor!=null&&!visible.contains(ancestor))ancestor=parents.get(ancestor);
                if(ancestor==null)continue;var child=matrices.get(bone.name());var parent=matrices.get(ancestor);if(child==null||parent==null)continue;var a=child.origin();var b=parent.origin();if(a==null||b==null)continue;
                var av=a.getTranslation(new org.joml.Vector3f());var bv=b.getTranslation(new org.joml.Vector3f());boolean chosen=bone.name().equals(picked);
                builder.vertex(view,av.x,av.y,av.z).color(chosen?1F:.2F,chosen?.6F:1F,chosen?.1F:.9F,1F).next();builder.vertex(view,bv.x,bv.y,bv.z).color(chosen?1F:.2F,chosen?.6F:1F,chosen?.1F:.9F,1F).next();}
            net.minecraft.client.render.BufferRenderer.drawWithGlobalProgram(builder.end());
        }finally{com.mojang.blaze3d.systems.RenderSystem.depthMask(write);if(depth)com.mojang.blaze3d.systems.RenderSystem.enableDepthTest();else com.mojang.blaze3d.systems.RenderSystem.disableDepthTest();}
    }
    private interface Action{void run()throws Exception;}
    private void run(Action action){try{action.run();}catch(Exception e){message=e.getMessage()==null?e.toString():e.getMessage();}}
    static void open(mchorse.bbs_mod.ui.framework.UIContext context,String model){var overlay=new UIOverlayPanel(IKey.raw("Kimodo 骨架适配器"));var editor=new KimodoRigEditor(model);editor.full(overlay.content);overlay.content.add(editor);UIOverlay.addOverlay(context,overlay,.98F,.96F);}
    static final class Dashboard extends UIDashboardPanel {
        Dashboard(UIDashboard dashboard){super(dashboard);var editor=new KimodoRigEditor(null);editor.full(this);add(editor);}
    }
}
