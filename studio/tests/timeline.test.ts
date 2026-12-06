import { describe, expect, it, vi } from "vitest";
import { createActor, createProject, projects } from "../src/core";
import { emptyEdit, frameTime, modelFrameCount } from "../src/editing";
import {
  appendPrompt,
  deletePrompts,
  editPrompts,
  generationPrompts,
  promptLengths,
  promptParts,
  reorderPrompt,
  resizeDuration,
  resizePrompt,
  splitPrompt,
} from "../src/timeline";
import type { Actor, Motion } from "../src/types";
vi.mock("../src/api", () => ({ getMotion: vi.fn() }));
import { getMotion } from "../src/api";
import { captureConstraint } from "../src/editorActions";

describe("one motion, multiple prompt segments", () => {
  it("creates an empty strip without adding an actor, and keeps both text editors synchronized", () => {
    let actor = createActor();
    const original = structuredClone(actor);
    actor = { ...actor, ...appendPrompt(actor) };
    expect(actor.id).toBe(original.id);
    expect(actor.duration).toBe(original.duration);
    expect(promptParts(actor)).toEqual([{ end: 4, prompt: "" }]);
    actor = { ...actor, ...editPrompts(actor, [0], "Walk") };
    expect(actor.prompt).toBe("Walk");
    actor = { ...actor, ...appendPrompt(actor) };
    actor = { ...actor, ...editPrompts(actor, [0, 1], "Wave") };
    expect(actor.segments?.map((p) => p.prompt)).toEqual(["Wave", "Wave"]);
    expect(original.prompt).toBe("");
  });
  it("splits, resizes and reorders without changing total frames or pose constraints", () => {
    let actor: Actor = {
      ...createActor(),
      prompt: "First",
      duration: 4,
      edit: { ...emptyEdit(), roots: [{ time: 3, position: [1, 0, 2] }] },
    };
    const edit = structuredClone(actor.edit);
    actor = { ...actor, ...splitPrompt(actor, 1).patch };
    actor = { ...actor, ...editPrompts(actor, [1], "Second") };
    const sizes = promptLengths(actor);
    actor = { ...actor, ...reorderPrompt(actor, 0, 1) };
    expect(promptLengths(actor)).toEqual(sizes.reverse());
    expect(actor.segments?.map((p) => p.prompt)).toEqual(["Second", "First"]);
    actor = { ...actor, ...resizePrompt(actor, 0, 0.01) };
    expect(promptLengths(actor)).toEqual([15, 105]);
    expect(actor.duration).toBe(4);
    expect(actor.edit).toEqual(edit);
    expect(() => splitPrompt(actor, 0.05)).toThrow(/至少 15 帧/);
  });
  it("removes descriptions and absorbs their time without shortening the motion", () => {
    let actor: Actor = {
      ...createActor(),
      prompt: "A",
      segments: [
        { end: 1, prompt: "A" },
        { end: 2, prompt: "B" },
        { end: 4, prompt: "C" },
      ],
    };
    actor = { ...actor, ...deletePrompts(actor, [1]) };
    expect(actor.segments).toEqual([
      { end: 1, prompt: "A" },
      { end: 4, prompt: "C" },
    ]);
    actor = { ...actor, ...deletePrompts(actor, [1]) };
    expect(actor.segments).toEqual([{ end: 4, prompt: "A" }]);
    actor = { ...actor, ...deletePrompts(actor, [0]) };
    expect(promptParts(actor)).toEqual([]);
    actor = { ...actor, ...editPrompts(actor, [5], "New") };
    expect(actor.segments).toEqual([{ end: 4, prompt: "New" }]);
  });
  it("retains exact short durations and sends one prompt through the single-prompt path", () => {
    let actor = { ...createActor(), ...resizeDuration(createActor(), 0.05) };
    actor = { ...actor, ...editPrompts(actor, [], "Wave") };
    expect(actor.duration).toBe(0.05);
    expect(generationPrompts(actor)).toEqual({
      prompt: "Wave",
      segments: undefined,
    });
    expect(() => appendPrompt(actor)).toThrow(/15 帧/);
    for (const duration of [0.05, 0.1, 0.15, 0.35, 0.55, 1.15]) {
      expect(resizeDuration(createActor(), duration).duration).toBe(duration);
    }
    for (const duration of [1, 1.05, 1.15, 4.05]) {
      let part = { ...createActor(), duration, prompt: "A" };
      part = { ...part, ...splitPrompt(part, 0.47).patch };
      expect(promptLengths(part).reduce((a, b) => a + b, 0)).toBe(
        modelFrameCount(duration),
      );
    }
  });
  it("protects existing constraints and freezes when changing duration", () => {
    const actor: Actor = {
      ...createActor(),
      edit: { ...emptyEdit(), roots: [{ time: 3, position: [0, 1, 0] }] },
    };
    expect(() => resizeDuration(actor, 1)).toThrow(/截断/);
    actor.prompt = "Walk";
    actor.edit!.frozen = [{ group: "leftArm", start: 0, end: 1 }];
    expect(() => appendPrompt(actor)).toThrow(/冻结/);
    expect(() => resizeDuration(actor, 5)).toThrow(/冻结/);
    expect(splitPrompt(actor, 2).patch.duration).toBe(4);
  });
});

describe("capture current animated pose", () => {
  it("samples the displayed edit without mutating undo snapshots, and rejects stale loads", async () => {
    const motion = {
      frames: 2,
      joints: 1,
      fps: 1,
      duration: 1,
      skeleton: { names: ["Hips"], parents: [-1], neutral: [[0, 0, 0]] },
      samples: new Float32Array([
        0, 1, 0, 0, 0, 0, 1, 2, 1, 0, 0, 0, 0.7071068, 0.7071068,
      ]),
    } as Motion;
    vi.mocked(getMotion).mockResolvedValue(motion);
    const project = createProject();
    project.actors[0].duration = 1;
    project.actors[0].edit = emptyEdit();
    projects.open(project);
    const before = projects.project,
      actor = before.actors[0];
    const time = await captureConstraint(actor, 0.5, "poses");
    expect(time).toBe(frameTime(0.5, 1));
    expect(before.actors[0].edit!.poses).toHaveLength(0);
    const captured = projects.project.actors[0].edit!.poses[0];
    expect(captured.position[0]).toBeCloseTo(2 * time);
    expect(captured.rotations[0][2]).toBeGreaterThan(0.3);
    projects.undo();
    expect(projects.project.actors[0].edit!.poses).toHaveLength(0);
    let finish!: (m: Motion) => void;
    vi.mocked(getMotion).mockReturnValue(
      new Promise((resolve) => {
        finish = resolve;
      }),
    );
    const pending = captureConstraint(projects.project.actors[0], 0.5, "poses");
    projects.open(createProject());
    finish(motion);
    await expect(pending).rejects.toThrow(/当前动作已变化/);
  });
});
