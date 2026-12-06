import { describe, expect, it } from "vitest";
import { Quaternion, Vector3 } from "three";
import { canAdopt, createProject, Playback, ProjectStore } from "../src/core";
import { sampleJoint } from "../src/motion";
import type { Job, Motion } from "../src/types";

describe("project commands and asynchronous results", () => {
  it("does not adopt results after editing, undo, cancellation, or changing projects", () => {
    const store = new ProjectStore(createProject());
    const job = {
      status: "complete",
      binding: {
        projectId: store.project.id,
        actorId: store.project.actors[0].id,
        revision: 0,
      },
    } as Job;
    expect(canAdopt(job, store.project)).toBe(true);
    store.actor(store.project.actors[0].id, {
      prompt: "Edited while generating",
    });
    expect(canAdopt(job, store.project)).toBe(false);
    store.undo();
    expect(store.project.actors[0].prompt).toBe("");
    expect(canAdopt(job, store.project)).toBe(false);
    expect(canAdopt({ ...job, status: "cancelled" }, createProject())).toBe(
      false,
    );
    expect(canAdopt(job, createProject())).toBe(false);
  });
  it("keeps disk save version when undoing and preserves edits made during an in-flight save", () => {
    const store = new ProjectStore(createProject()),
      key = store.project.actors[0].id;
    store.actor(key, { prompt: "walk" });
    const snapshot = store.project;
    store.actor(key, { prompt: "wave" });
    store.saved(snapshot.id, 1);
    expect(store.project.actors[0].prompt).toBe("wave");
    store.undo();
    expect(store.project.actors[0].prompt).toBe("walk");
    expect(store.project.storageVersion).toBe(1);
    store.redo();
    expect(store.project.actors[0].prompt).toBe("wave");
    expect(store.project.storageVersion).toBe(1);
  });
});

describe("browser motion sampling", () => {
  it("interpolates rotations on the shortest arc and clamps exactly at endpoints", () => {
    const end = new Quaternion().setFromAxisAngle(
      new Vector3(0, 1, 0),
      Math.PI / 2,
    );
    const samples = new Float32Array([
      0,
      1,
      0,
      0,
      0,
      0,
      1,
      2,
      1,
      0,
      ...end.toArray().map((v) => -v),
    ]);
    const motion = { frames: 2, joints: 1, fps: 1, samples } as Motion;
    const position = new Vector3(),
      rotation = new Quaternion();
    sampleJoint(motion, 0.5, 0, position, rotation);
    expect(position.x).toBe(1);
    expect(rotation.angleTo(new Quaternion())).toBeCloseTo(Math.PI / 4, 5);
    sampleJoint(motion, 3, 0, position, rotation);
    expect(position.x).toBe(2);
    expect(rotation.angleTo(end)).toBeLessThan(0.0001);
    sampleJoint(motion, -1, 0, position, rotation);
    expect(position.x).toBe(0);
  });
  it("stops at the last frame when loop is disabled", () => {
    const clock = new Playback();
    clock.duration = 1;
    clock.loop = false;
    clock.time = 0.98;
    clock.playing = true;
    clock.advance(0.03);
    expect(clock.time).toBe(1);
    expect(clock.playing).toBe(false);
    clock.loop = true;
    clock.playing = true;
    clock.advance(0.02);
    expect(clock.time).toBeCloseTo(0.02);
  });
});
