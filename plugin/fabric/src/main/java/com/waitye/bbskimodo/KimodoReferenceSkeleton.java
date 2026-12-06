package com.waitye.bbskimodo;

import java.util.*;
import java.util.function.*;
import org.joml.Vector3f;
import mchorse.bbs_mod.camera.OrbitCamera;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.UIElement;

/** Pickable SOMA reference, with the BBS model editor's orbit convention. */
final class KimodoReferenceSkeleton extends UIElement {
    private final Consumer<String> choose;
    private final Supplier<String> selected;
    private final Supplier<Set<String>> mapped;
    private final Map<String,Vector3f> projected=new LinkedHashMap<>();
    private final Vector3f center=new Vector3f();
    private final float extent,ground;
    boolean details,grid=true;
    private float yaw,pitch=.16F,zoom=1,panX,panY,scale;
    private int drag=-1,lastX,lastY,pressX,pressY;
    private boolean dragged;
    private String pressedRole;

    KimodoReferenceSkeleton(Consumer<String> choose,Supplier<String> selected,Supplier<Set<String>> mapped) {
        this.choose=choose;this.selected=selected;this.mapped=mapped;
        var min=new Vector3f(Float.POSITIVE_INFINITY);var max=new Vector3f(Float.NEGATIVE_INFINITY);
        RigSemantics.REST.values().forEach(p->{min.min(p);max.max(p);});
        center.set(min).add(max).mul(.5F);ground=min.y;
        float radius=0;for(var p:RigSemantics.REST.values())radius=Math.max(radius,p.distance(center));
        extent=radius*2;
    }
    void resetView(){yaw=panX=panY=0;pitch=.16F;zoom=1;drag=-1;pressedRole=null;}
    Set<String> visibleRoles(){var out=new LinkedHashSet<String>();for(String role:RigSemantics.ROLES)
        if(details||RigSemantics.major(role)||role.equals(selected.get()))out.add(role);return out;}
    private Vector3f screen(Vector3f point) {
        // ModelFormRenderer turns model space by PI before the BBS camera sees it.
        // Flip BOTH X and Z here; mirroring only screen X reverses orbit handedness.
        var p=new Vector3f(point).sub(center).mul(-1,1,-1).rotateY(yaw).rotateX(pitch);
        return p.set(area.mx()+p.x*scale+panX,area.my()+6-p.y*scale+panY,p.z);
    }
    private void project() {
        projected.clear();
        // Fit a rest-space sphere, never the changing bounds of a rotated pose.
        scale=Math.max(1,Math.min(area.w-24,area.h-100)/extent)*.88F*zoom;
        for(String role:visibleRoles())projected.put(role,screen(RigSemantics.REST.get(RigSemantics.source(role))));
    }
    String hit(float x,float y) {
        String hit=null;float best=81,depth=-Float.MAX_VALUE;
        for(var entry:projected.entrySet()) {var p=entry.getValue();float distance=(x-p.x)*(x-p.x)+(y-p.y)*(y-p.y);
            if(distance<best-.01F || Math.abs(distance-best)<.01F&&p.z>depth){best=distance;hit=entry.getKey();depth=p.z;}}
        return hit;
    }
    @Override public boolean subMouseClicked(UIContext c) {
        if(!area.isInside(c)||(c.mouseButton!=0&&c.mouseButton!=2))return false;
        project();drag=c.mouseButton;lastX=pressX=c.mouseX;lastY=pressY=c.mouseY;
        dragged=false;pressedRole=drag==0?hit(c.mouseX,c.mouseY):null;return true;
    }
    void updateDrag(UIContext c) {
        if(drag==-1)return;
        if(!dragged&&Math.max(Math.abs(c.mouseX-pressX),Math.abs(c.mouseY-pressY))>3)dragged=true;
        if(!dragged)return;
        int dx=c.mouseX-lastX,dy=c.mouseY-lastY;
        if(drag==0){float angle=OrbitCamera.dragAngleSpeed()*4F;yaw+=dx*angle;
            float limit=(float)Math.PI*.5F-.01F;pitch=Math.max(-limit,Math.min(limit,pitch+dy*angle));}
        else {panX+=dx;panY+=dy;}
        lastX=c.mouseX;lastY=c.mouseY;
    }
    @Override public boolean subMouseReleased(UIContext c) {
        if(drag==-1||c.mouseButton!=drag)return false;
        updateDrag(c);boolean select=drag==0&&!dragged&&area.isInside(c)&&pressedRole!=null;
        String role=pressedRole;drag=-1;pressedRole=null;
        if(select)choose.accept(role);return true;
    }
    @Override public boolean subMouseScrolled(UIContext c) {
        if(!area.isInside(c))return false;
        float next=Math.max(.4F,Math.min(12,zoom*(float)Math.pow(1/.9,c.mouseWheel))),ratio=next/zoom;
        panX=(c.mouseX-area.mx())*(1-ratio)+panX*ratio;
        panY=(c.mouseY-area.my()-6)*(1-ratio)+panY*ratio;zoom=next;return true;
    }
    private void line(UIContext c,Vector3f a,Vector3f b,int color) {
        // Clip before sampling, so zoomed/panned offscreen grids stay inexpensive.
        float dx=b.x-a.x,dy=b.y-a.y,lo=0,hi=1;
        float[] p={-dx,dx,-dy,dy},q={a.x-area.x,area.ex()-a.x,a.y-area.y,area.ey()-a.y};
        for(int i=0;i<4;i++){if(Math.abs(p[i])<1e-6F){if(q[i]<0)return;}else{
            float t=q[i]/p[i];if(p[i]<0)lo=Math.max(lo,t);else hi=Math.min(hi,t);if(lo>hi)return;}}
        int steps=Math.max(1,(int)(Math.max(Math.abs(dx),Math.abs(dy))*(hi-lo)));
        for(int i=0;i<=steps;i++){float t=lo+(hi-lo)*i/steps,x=a.x+dx*t,y=a.y+dy*t;c.batcher.box(x,y,x+1,y+1,color);}
    }
    private void floor(UIContext c) {
        for(int i=-6;i<=6;i++){float t=i*.25F;
            line(c,screen(new Vector3f(t,ground,-1.5F)),screen(new Vector3f(t,ground,1.5F)),i==0?0xff50677d:0xff293c4e);
            line(c,screen(new Vector3f(-1.5F,ground,t)),screen(new Vector3f(1.5F,ground,t)),i==0?0xff50677d:0xff293c4e);}
        var tip=new Vector3f(0,ground,-.65F);
        line(c,screen(new Vector3f(0,ground,0)),screen(tip),0xff65dbaa);
        line(c,screen(tip),screen(new Vector3f(-.09F,ground,-.5F)),0xff65dbaa);
        line(c,screen(tip),screen(new Vector3f(.09F,ground,-.5F)),0xff65dbaa);
    }
    @Override public void render(UIContext c) {
        updateDrag(c);project();c.batcher.box(area.x,area.y,area.ex(),area.ey(),0xff131c27);c.batcher.clip(area,c);
        try {
            if(grid)floor(c);
            var assigned=mapped.get();String current=selected.get(),hover=area.isInside(c)?hit(c.mouseX,c.mouseY):null;
            for(var entry:projected.entrySet()) {
                String parent=RigSemantics.parentRole(entry.getKey());while(parent!=null&&!projected.containsKey(parent))parent=RigSemantics.parentRole(parent);
                if(parent!=null)line(c,entry.getValue(),projected.get(parent),entry.getKey().equals(current)?0xffffc45c:0xff83a9ca);
            }
            for(var entry:projected.entrySet()) {
                String role=entry.getKey();var p=entry.getValue();boolean focus=role.equals(current)||role.equals(hover);
                int color=focus?0xffffc45c:assigned.contains(role)?0xff65dbaa:0xffa5bed6;int r=focus?4:3;
                c.batcher.box(p.x-r-1,p.y-r-1,p.x+r+1,p.y+r+1,0xff0d141e);
                c.batcher.box(p.x-r,p.y-r,p.x+r,p.y+r,color);
            }
            c.batcher.box(area.x,area.y,area.ex(),area.y+36,0xee192838);
            text(c,"KIMODO / SOMA 77",area.y+6,0xffe4edf7);
            text(c,"点选节点 → 目标骨骼",area.y+21,0xff65dbaa);
            c.batcher.box(area.x,area.ey()-45,area.ex(),area.ey(),0xee192838);
            text(c,"左拖旋转 · 中拖平移 · 滚轮缩放",area.ey()-39,0xffa5bed6);
            text(c,"绿：已映射   黄：选中   箭头：前方",area.ey()-26,0xffa5bed6);
            text(c,RigSemantics.label(hover!=null?hover:current),area.ey()-13,0xffffc45c);
        } finally {c.batcher.unclip(c);}
        super.render(c);
    }
    private void text(UIContext c,String text,int y,int color){c.batcher.text(c.batcher.getFont().limitToWidth(text,Math.max(0,area.w-12)),area.x+6,y,color);}
    @Override protected void onRemove(UIElement parent){drag=-1;pressedRole=null;super.onRemove(parent);}
}
