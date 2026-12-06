package com.waitye.bbskimodo;

import net.minecraft.client.render.BufferBuilder;
import org.joml.*;

/** Screen-sized quads: portable thickness without driver-dependent wide GL lines. */
final class KimodoSkeletonStroke {
    private final BufferBuilder buffer;
    private final Matrix4f projection,inverse;
    private final float width,height;
    private final Matrix4f cameraProjection;
    KimodoSkeletonStroke(BufferBuilder buffer,Matrix4f projection,int width,int height) {
        this(buffer,projection,new Matrix4f(),width,height);
    }
    KimodoSkeletonStroke(BufferBuilder buffer,Matrix4f projection,Matrix4f modelView,int width,int height) {
        this.buffer=buffer;this.cameraProjection=new Matrix4f(projection);
        // Offsets must invert the complete shader transform, including the BBS viewport's model-view.
        this.projection=new Matrix4f(projection).mul(modelView);this.inverse=new Matrix4f(this.projection).invert();
        this.width=java.lang.Math.max(1,width);this.height=java.lang.Math.max(1,height);
    }
    static boolean clipNear(Vector4f a,Vector4f b) {
        float da=a.z+a.w,db=b.z+b.w;
        if(da<=0 && db<=0)return false;
        if(da<=0)a.lerp(b,(.00001F-da)/(db-da));
        else if(db<=0)b.lerp(a,(.00001F-db)/(da-db));
        return a.isFinite()&&b.isFinite()&&a.w>0&&b.w>0;
    }
    void line(Vector3f start,Vector3f end,float thickness,float r,float g,float b) {
        var a=projection.transform(new Vector4f(start,1));var c=projection.transform(new Vector4f(end,1));
        if(!clipNear(a,c))return;
        float dx=(c.x/c.w-a.x/a.w)*width,dy=(c.y/c.w-a.y/a.w)*height;
        float length=(float)java.lang.Math.sqrt(dx*dx+dy*dy);if(length<.001F)return;
        float x=-dy/length*thickness/2,y=dx/length*thickness/2;
        vertex(a,x,y,r,g,b);vertex(a,-x,-y,r,g,b);vertex(c,-x,-y,r,g,b);vertex(c,x,y,r,g,b);
    }
    static float nodePixels(float size,boolean fixed,float clipW,float projectionY,float height) {
        // Perspective option: size is measured in hundredths of a world block.
        return fixed?size:size*.01F*java.lang.Math.abs(projectionY)*height/(2*clipW);
    }
    void node(Vector3f point,float size,boolean fixed,float r,float g,float b) {
        var p=projection.transform(new Vector4f(point,1));if(!p.isFinite()||p.w<=0||p.z<=-p.w)return;
        size=nodePixels(size,fixed,p.w,cameraProjection.m11(),height);
        square(p,size/2+1,.04F,.07F,.09F);square(p,size/2,r,g,b);
    }
    private void square(Vector4f p,float radius,float r,float g,float b) {
        vertex(p,-radius,-radius,r,g,b);vertex(p,radius,-radius,r,g,b);
        vertex(p,radius,radius,r,g,b);vertex(p,-radius,radius,r,g,b);
    }
    private void vertex(Vector4f p,float x,float y,float r,float g,float b) {
        var v=offset(p,x,y);
        buffer.vertex(v.x/v.w,v.y/v.w,v.z/v.w).color(r,g,b,1F).next();
    }
    Vector4f offset(Vector4f projected,float x,float y) {
        return inverse.transform(new Vector4f(projected.x+2*x/width*projected.w,projected.y+2*y/height*projected.w,projected.z,projected.w));
    }
}
