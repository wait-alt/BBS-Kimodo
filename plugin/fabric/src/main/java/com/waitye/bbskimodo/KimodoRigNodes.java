package com.waitye.bbskimodo;

import java.util.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Screen-space joint handles projected from the exact matrices used to draw the skeleton. */
final class KimodoRigNodes {
    record Node(String bone,float x,float y,float depth) {}
    private final List<Node> nodes=new ArrayList<>();
    private int x,y,w,h;
    void clear(){nodes.clear();w=h=0;}
    void begin(int x,int y,int w,int h){clear();this.x=x;this.y=y;this.w=w;this.h=h;}
    void add(String bone,Vector3f pivot,Matrix4f view,Matrix4f projection){
        if(w<=0||h<=0)return;
        var clip=new Vector4f(pivot,1);view.transform(clip);projection.transform(clip);
        if(!clip.isFinite()||clip.w<=1e-6F)return;
        float nx=clip.x/clip.w,ny=clip.y/clip.w,nz=clip.z/clip.w;
        if(nx< -1||nx>1||ny< -1||ny>1||nz< -1||nz>1)return;
        nodes.add(new Node(bone,x+(nx+1)*w/2,y+(1-ny)*h/2,nz));
    }
    List<Node> backToFront(){return nodes.stream().sorted(Comparator.comparingDouble(Node::depth).reversed()).toList();}
    boolean matches(int x,int y,int w,int h){return this.x==x&&this.y==y&&this.w==w&&this.h==h;}
    String hit(int mx,int my){
        if(mx<x||my<y||mx>=x+w||my>=y+h)return null;
        Node best=null;float distance=Float.POSITIVE_INFINITY;
        for(var n:nodes){float d=(n.x-mx)*(n.x-mx)+(n.y-my)*(n.y-my);
            if(d>49)continue;
            if(best==null||d<distance-1||Math.abs(d-distance)<=1&&n.depth<best.depth){best=n;distance=d;}
        }
        return best==null?null:best.bone;
    }
}
