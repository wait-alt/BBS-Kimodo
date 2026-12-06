package com.waitye.bbskimodo;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Detached route: no film keys are written while authoring. SOMA meters, XZ plane. */
public final class ScenePath {
    public record Point(double time, double x, double z) {}
    public record Request(List<Point> waypoints, boolean dense, Double initialHeading) {
        public Request { waypoints = List.copyOf(waypoints); }
        public JsonObject json(double duration) {
            if (waypoints.size() < 2 || waypoints.size() > 32) throw new IllegalArgumentException("Path requires 2..32 waypoints");
            JsonObject result = new JsonObject();
            result.addProperty("schema", "bbs-kimodo-path/1");
            result.addProperty("dense", dense);
            if (initialHeading != null) {
                if (!Double.isFinite(initialHeading) || Math.abs(initialHeading) > 180) throw new IllegalArgumentException("Invalid path heading");
                result.addProperty("initial_heading_degrees", initialHeading);
            }
            JsonArray points = new JsonArray();
            int last = -1, frames = EditorRangeTiming.modelFrames(duration);
            for (Point point : waypoints) {
                if (!Double.isFinite(point.time) || !Double.isFinite(point.x) || !Double.isFinite(point.z)
                    || point.time < 0 || point.time > duration || Math.abs(point.x) > 64 || Math.abs(point.z) > 64)
                    throw new IllegalArgumentException("Invalid path waypoint");
                int frame = Math.min(frames - 1, (int) Math.floor(point.time * 30 + .5));
                if (frame <= last) throw new IllegalArgumentException("Path times must occupy different generated frames");
                last = frame;
                JsonObject p = new JsonObject(); p.addProperty("time", point.time); p.addProperty("x", point.x); p.addProperty("z", point.z); points.add(p);
            }
            if (!waypoints.get(0).equals(new Point(0, 0, 0))) throw new IllegalArgumentException("Path origin must be fixed");
            result.add("waypoints", points);
            return result;
        }
    }
    /** BBS captured bone matrix ends with Y half-turn and uses blocks, not pixels. */
    public static Matrix4f sourceFrame(Matrix4f anchor) {
        Matrix4f frame = new Matrix4f(anchor).rotateY((float) Math.PI).translate(0, -1, 0).scale(-.75F, .75F, -.75F);
        return upright(frame);
    }
    static Matrix4f upright(Matrix4f frame) {
        if (!frame.isFinite() || Math.abs(frame.determinant()) < 1e-8) throw new IllegalArgumentException("Path requires an upright nonzero model scale");
        Vector3f x = frame.transformDirection(new Vector3f(1, 0, 0));
        Vector3f y = frame.transformDirection(new Vector3f(0, 1, 0));
        Vector3f z = frame.transformDirection(new Vector3f(0, 0, 1));
        if (Math.abs(x.y) > x.length() * 1e-4 || Math.abs(z.y) > z.length() * 1e-4 || y.y <= 0)
            throw new IllegalArgumentException("Path requires an upright nonzero model scale");
        return frame;
    }
    public static Vector3f planeHit(Vector3f origin, Vector3f direction, float y) {
        if (!origin.isFinite() || !direction.isFinite() || Math.abs(direction.y) < 1e-6) return null;
        float distance = (y - origin.y) / direction.y;
        return distance >= 0 && distance <= 512 ? new Vector3f(direction).mul(distance).add(origin) : null;
    }
    public final List<Point> points = new ArrayList<>();
    public boolean enabled, editing, locked, dense, headingEnabled;
    public double heading;
    public int selected, tick;
    public Object actor, formData, propertiesData, replayData;
    public Matrix4f frame;
    public String message = "";
    public void reset() { points.clear(); frame = null; actor = null; editing = false; selected = 0; message = ""; }
    public void begin(Matrix4f source, Object replay, int start) {
        reset(); frame = new Matrix4f(source); actor = replay; tick = start; points.add(new Point(0, 0, 0)); enabled = editing = true;
    }
    public void add(Vector3f world, double duration) {
        if (points.size() >= 32) throw new IllegalArgumentException("Path requires 2..32 waypoints");
        Vector3f local = new Matrix4f(frame).invert().transformPosition(new Vector3f(world));
        if (Math.abs(local.x) > 64 || Math.abs(local.z) > 64) throw new IllegalArgumentException("Invalid path waypoint");
        points.add(new Point(duration, local.x, local.z)); selected = points.size() - 1; distribute(duration);
    }
    public void move(Vector3f world) {
        if (selected <= 0 || selected >= points.size()) return;
        Vector3f local = new Matrix4f(frame).invert().transformPosition(new Vector3f(world));
        if (Math.abs(local.x) > 64 || Math.abs(local.z) > 64) return;
        points.set(selected, new Point(points.get(selected).time, local.x, local.z));
    }
    public void delete(double duration) {
        if (selected <= 0 || selected >= points.size()) return;
        points.remove(selected); selected = Math.min(selected, points.size() - 1); distribute(duration);
    }
    public void distribute(double duration) {
        for (int i = 0; i < points.size(); i++) {
            Point p = points.get(i); points.set(i, new Point(points.size() == 1 ? 0 : duration * i / (points.size() - 1), p.x, p.z));
        }
    }
    public void rescale(double oldDuration, double newDuration) {
        for (int i = 1; i < points.size(); i++) { Point p = points.get(i); points.set(i, new Point(p.time * newDuration / oldDuration, p.x, p.z)); }
    }
    public void time(double value, double duration) {
        if (selected <= 0 || selected >= points.size() || !Double.isFinite(value) || value < 0 || value > duration) return;
        int last = EditorRangeTiming.modelFrames(duration) - 1;
        int frame = Math.min(last, (int)Math.floor(value * 30 + .5));
        if (frame <= Math.min(last, (int)Math.floor(points.get(selected - 1).time * 30 + .5))
            || selected < points.size() - 1 && frame >= Math.min(last, (int)Math.floor(points.get(selected + 1).time * 30 + .5))) return;
        Point p = points.get(selected); points.set(selected, new Point(value, p.x, p.z));
    }
    public Vector3f world(int index) { Point p = points.get(index); return frame.transformPosition(new Vector3f((float) p.x, 0, (float) p.z)); }
    public Request request(double duration) { Request r = new Request(points, dense, headingEnabled ? heading : null); r.json(duration); return r; }
}
