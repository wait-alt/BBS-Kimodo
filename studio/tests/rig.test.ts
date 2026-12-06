import { describe, it, expect } from "vitest";
import { Bone, Group, Quaternion, Vector3 } from "three";
import { autoMap, ModelRig, newProfile } from "../src/rig";
import {
  poseWorld,
  samplePose,
  sampleRoot,
  emptyEdit,
  splitPromptTime,
  modelFrameCount,
} from "../src/editing";
import type { Motion } from "../src/types";

describe("rig mapping and local pose", () => {
  it("uses the backend frame count at half-frame duration boundaries", () => {
    expect(modelFrameCount(0.15)).toBe(4);
    expect(modelFrameCount(1.15)).toBe(34);
    expect(modelFrameCount(1.25)).toBe(38);
  });
  it("splits a one-second prompt into two valid fifteen-frame segments", () => {
    const end = splitPromptTime(1, 0, 1)!;
    const firstFrames = Math.round(end * 30) + 1;
    expect(firstFrames).toBe(15);
    expect(30 - firstFrames).toBe(15);
    expect(splitPromptTime(0.95, 0, 0.95)).toBeNull();
  });
  it("interpolates dense roots only between authored keys and leaves sparse roots unconnected", () => {
    const edit = {
      ...emptyEdit(),
      denseRoot: true,
      roots: [
        { time: 0.2, position: [0, 1, 0] as [number, number, number] },
        { time: 0.8, position: [2, 1, 4] as [number, number, number] },
      ],
    };
    const root = sampleRoot(edit, 0.5)!;
    expect(root.position[0]).toBeCloseTo(1);
    expect(root.position[2]).toBeCloseTo(2);
    expect(sampleRoot(edit, 0.9)).toBeUndefined();
    expect(sampleRoot(edit, 0.1)).toBeUndefined();
    expect(sampleRoot({ ...edit, denseRoot: false }, 0.5)).toBeUndefined();
  });
  it("does not flip a BBS motion pivot whose torso child is lower than the pivot", () => {
    const model = new Group(),
      root = new Bone(),
      torso = new Bone(),
      head = new Bone();
    root.name = "Move_X";
    torso.name = "torso_lower";
    head.name = "head";
    root.position.y = 1;
    torso.position.y = -0.25;
    head.position.y = 0.75;
    model.add(root);
    root.add(torso);
    torso.add(head);
    const rig = new ModelRig(model),
      actor = new Group();
    actor.add(rig.root);
    const profile = {
      ...newProfile(),
      enabled: true,
      mapping: {
        Hips: rig.nodes[0].id,
        Spine1: rig.nodes[1].id,
        Head: rig.nodes[2].id,
      },
    };
    const motion = {
      skeleton: {
        names: ["Hips", "Spine1", "Head"],
        parents: [-1, 0, 1],
        neutral: [
          [0, 0, 0],
          [0, 0.25, 0],
          [0, 0.75, 0],
        ],
      },
    } as unknown as Motion;
    rig.apply(
      profile,
      motion,
      [new Vector3(), new Vector3(0, 0.25, 0), new Vector3(0, 0.75, 0)],
      [new Quaternion(), new Quaternion(), new Quaternion()],
    );
    expect(root.quaternion.angleTo(new Quaternion())).toBeLessThan(1e-6);
    expect(torso.getWorldPosition(new Vector3()).y).toBeCloseTo(0.75);
  });
  it("keeps Mixamo thigh and lower leg distinct, and leaves ambiguous names for manual mapping", () => {
    const nodes = [
      "mixamorig:Hips",
      "mixamorig:LeftUpLeg",
      "mixamorig:LeftLeg",
      "Head",
      "Head",
    ].map((name, i) => ({ id: String(i), name, parent: null }));
    const map = autoMap(nodes, ["Hips", "LeftLeg", "LeftShin", "Head"]);
    expect(map).toEqual({ Hips: "0", LeftLeg: "1", LeftShin: "2" });
  });
  it("samples the displayed generated rotation rather than resetting a new pose key", () => {
    const q = new Quaternion().setFromAxisAngle(new Vector3(0, 1, 0), 0.8);
    const motion = {
      frames: 2,
      joints: 2,
      fps: 1,
      duration: 1,
      stride: 7,
      name: "test fixture",
      skeleton: {
        names: ["Hips", "Head"],
        parents: [-1, 0],
        neutral: [
          [0, 0, 0],
          [0, 1, 0],
        ],
      },
      samples: Float32Array.from([
        0,
        1,
        0,
        ...q.toArray(),
        0,
        2,
        0,
        ...q.toArray(),
        0,
        1,
        0,
        ...q.toArray(),
        0,
        2,
        0,
        ...q.toArray(),
      ]),
    } as Motion;
    const pose = samplePose(motion, 0.5);
    expect(
      new Quaternion().fromArray(pose.rotations[0]).angleTo(q),
    ).toBeLessThan(1e-6);
    expect(
      new Quaternion().fromArray(pose.rotations[1]).angleTo(new Quaternion()),
    ).toBeLessThan(1e-6);
    const world = poseWorld(pose, motion);
    expect(world.positions[1].toArray()).toEqual([0, 2, 0]);
  });
  it("does not compound actor placement into target bind orientation", () => {
    const model = new Group(),
      hips = new Bone(),
      head = new Bone();
    hips.name = "Hips";
    head.name = "Head";
    hips.position.y = 1;
    head.position.y = 1;
    model.add(hips);
    hips.add(head);
    const rig = new ModelRig(model),
      actor = new Group();
    actor.position.set(3, 0, 5);
    actor.rotation.y = 0.8;
    actor.add(rig.root);
    const profile = {
      ...newProfile(),
      enabled: true,
      mapping: { Hips: rig.nodes[0].id, Head: rig.nodes[1].id },
    };
    const motion = {
      skeleton: {
        names: ["Hips", "Head"],
        parents: [-1, 0],
        neutral: [
          [0, 0, 0],
          [0, 1, 0],
        ],
      },
    } as unknown as Motion;
    const p = [new Vector3(0, 0, 0), new Vector3(0, 1, 0)],
      q = [new Quaternion(), new Quaternion()];
    rig.apply(profile, motion, p, q);
    const first = hips.quaternion.clone();
    for (let i = 0; i < 30; i++) rig.apply(profile, motion, p, q);
    expect(hips.quaternion.angleTo(first)).toBeLessThan(1e-6);
    expect(hips.position.toArray()).toEqual([0, 1, 0]);
  });
});
