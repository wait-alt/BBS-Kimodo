import { Quaternion, Vector3 } from "three";
import { sampleJoint } from "./motion";
import type {
  Actor,
  EditState,
  Motion,
  PoseKey,
  Quat,
  Vec3,
  RootKey,
} from "./types";

export function pendingEdit(actor: Actor) {
  return actor.clipId && actor.appliedEditClipId === actor.clipId
    ? undefined
    : actor.edit;
}
export function appliedEdit(
  edit: EditState | undefined,
  motion: Motion,
): EditState | undefined {
  if (!edit) return undefined;
  return {
    ...edit,
    poses: edit.poses.map((key) => samplePose(motion, key.time)),
    roots: edit.roots.map((key) => ({
      time: key.time,
      position: samplePose(motion, key.time).position,
    })),
  };
}

export const emptyEdit = (): EditState => ({
  schema: "kimodo-studio-edit/1",
  poses: [],
  roots: [],
  effectors: [],
  frozen: [],
  selection: null,
  onlySelected: false,
  blendFrames: 5,
  denseRoot: false,
});
export function modelFrameCount(duration: number) {
  const value = duration * 30,
    lower = Math.floor(value);
  return Math.max(
    2,
    value - lower === 0.5
      ? lower % 2 === 0
        ? lower
        : lower + 1
      : Math.round(value),
  );
}
export function splitPromptTime(
  duration: number,
  start: number,
  end: number,
): number | null {
  const count = modelFrameCount(duration);
  const first = start === 0 ? 0 : Math.min(count, Math.round(start * 30) + 1);
  const last =
    Math.abs(end - duration) < 1e-7
      ? count
      : Math.min(count, Math.round(end * 30) + 1);
  if (last - first < 30) return null;
  return (first + Math.floor((last - first) / 2) - 1) / 30;
}
export function frameTime(time: number, duration: number) {
  const count = modelFrameCount(duration);
  return (
    (Math.max(
      0,
      Math.min(count - 1, Math.round((time / duration) * (count - 1))),
    ) /
      (count - 1)) *
    duration
  );
}
export function upsert<T extends { time: number }>(items: T[], key: T) {
  return [...items.filter((k) => Math.abs(k.time - key.time) > 1e-5), key].sort(
    (a, b) => a.time - b.time,
  );
}
export function sampleRoot(
  edit: EditState | undefined,
  time: number,
): RootKey | undefined {
  const keys = edit?.roots || [];
  const exact = keys.find((k) => Math.abs(k.time - time) < 1e-5);
  if (exact || !edit?.denseRoot || keys.length < 2) return exact;
  const right = keys.findIndex((k) => k.time > time);
  if (right < 1) return undefined;
  const a = keys[right - 1],
    b = keys[right];
  const weight = (time - a.time) / (b.time - a.time);
  return {
    time,
    position: a.position.map(
      (v, i) => v + (b.position[i] - v) * weight,
    ) as Vec3,
  };
}
export function samplePose(
  motion: Motion,
  time: number,
  edit?: EditState,
): PoseKey {
  const positions: Vector3[] = [],
    rotations: Quaternion[] = [];
  for (let j = 0; j < motion.joints; j++) {
    const p = new Vector3(),
      q = new Quaternion();
    sampleJoint(motion, time, j, p, q);
    positions.push(p);
    rotations.push(q);
  }
  const pose: PoseKey = {
    time,
    position: positions[0].toArray() as Vec3,
    rotations: rotations.map(
      (q, j) =>
        (motion.skeleton.parents[j] < 0
          ? q.clone()
          : rotations[motion.skeleton.parents[j]].clone().invert().multiply(q)
        ).toArray() as Quat,
    ),
  };
  const key = edit?.poses.find((k) => Math.abs(k.time - time) < 1e-5);
  if (key) {
    pose.position = [...key.position];
    pose.rotations = key.rotations.map((q) => [...q]);
  }
  const root = sampleRoot(edit, time);
  if (root) {
    pose.position[0] = root.position[0];
    pose.position[2] = root.position[2];
  }
  return pose;
}
export function poseWorld(pose: PoseKey, motion: Motion) {
  const positions: Vector3[] = [],
    rotations: Quaternion[] = [];
  for (let j = 0; j < motion.joints; j++) {
    const p = motion.skeleton.parents[j],
      q = new Quaternion().fromArray(pose.rotations[j]);
    if (p < 0) {
      rotations.push(q);
      positions.push(new Vector3().fromArray(pose.position));
    } else {
      rotations.push(rotations[p].clone().multiply(q));
      positions.push(
        new Vector3()
          .fromArray(motion.skeleton.neutral[j])
          .sub(new Vector3().fromArray(motion.skeleton.neutral[p]))
          .applyQuaternion(rotations[p])
          .add(positions[p]),
      );
    }
  }
  return { positions, rotations };
}
