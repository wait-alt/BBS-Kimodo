package com.waitye.bbskimodo;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlayPanel;
import mchorse.bbs_mod.ui.framework.elements.input.list.UIStringList;
import mchorse.bbs_mod.ui.framework.elements.input.text.UITextbox;
import mchorse.bbs_mod.ui.framework.elements.buttons.UIButton;
import mchorse.bbs_mod.ui.utils.UI;
import net.minecraft.client.MinecraftClient;

final class KimodoLibraryPanel extends UIOverlayPanel {
    private List<KimodoMotionLibrary.Entry> entries=List.of();
    private KimodoMotionLibrary.Entry selected;
    private final UIStringList list;
    private final UITextbox search;
    private String message="";
    private boolean scanning;
    KimodoLibraryPanel(Consumer<java.nio.file.Path> preview, Consumer<java.nio.file.Path> load) {
        super(KimodoText.key("motion_library"));
        search=new UITextbox(256, text -> filter()).placeholder(KimodoText.key("library_search"));
        search.relative(content).xy(6,6).w(1F,-12).h(20);
        list=new UIStringList(values -> selected=values.isEmpty()?null:entries.stream().filter(e -> e.label().equals(values.get(0))).findFirst().orElse(null)) {
            @Override protected boolean sortElements() { return false; }
        };
        list.relative(content).xy(6,32).w(1F,-12).h(1F,-94);
        var status=UI.label(() -> message); status.relative(content).x(6).y(1F,-58).w(1F,-12).h(20);
        var actions=UI.row(new UIButton(KimodoText.key("library_refresh"),b -> refresh()),
            new UIButton(KimodoText.key("preview"),b -> {if(selected!=null){preview.accept(selected.path());close();}}),
            new UIButton(KimodoText.key("library_load"),b -> {if(selected!=null){load.accept(selected.path());close();}}));
        actions.relative(content).x(6).y(1F,-28).w(1F,-12).h(20);
        content.add(search,list,status,actions); refresh();
    }
    private void filter() {
        String text=search.getText().toLowerCase(Locale.ROOT);
        selected=null;
        list.setList(entries.stream().map(KimodoMotionLibrary.Entry::label).filter(s -> s.toLowerCase(Locale.ROOT).contains(text)).toList());
        message=KimodoText.text("library_count",list.getList().size());
    }
    private void refresh() {
        if(scanning) return;
        scanning=true; message=KimodoText.text("reading");
        CompletableFuture.supplyAsync(() -> {try{return KimodoMotionLibrary.scan(KimodoServiceLauncher.root());}catch(Exception e){throw new IllegalArgumentException(e.getMessage(),e);}})
            .whenComplete((items,error) -> MinecraftClient.getInstance().execute(() -> {
                scanning=false;
                if(error!=null) message=KimodoText.text("error",MotionServiceClient.errorMessage(error));
                else {entries=items;filter();}
            }));
    }
}
