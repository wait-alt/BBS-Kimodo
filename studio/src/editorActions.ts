import { getMotion } from "./api";
import { projects } from "./core";
import {
  emptyEdit,
  frameTime,
  pendingEdit,
  poseWorld,
  samplePose,
  upsert,
} from "./editing";
import type { Actor, Vec3 } from "./types";

export type ConstraintKind =
  | "poses"
  | "roots"
  | "LeftHand"
  | "RightHand"
  | "LeftFoot"
  | "RightFoot";
export async function captureConstraint(
  actor: Actor,
  time: number,
  kind: ConstraintKind,
) {
  const projectId = projects.project.id,
    clipId = actor.clipId;
  const motion = await getMotion(clipId);
  const current = projects.project.actors.find((a) => a.id === actor.id);
  if (
    projects.project.id !== projectId ||
    !current ||
    current.clipId !== clipId
  )
    throw new Error("当前动作已变化，请重新添加关键帧");
  const t = frameTime(time, current.duration),
    edit = structuredClone(current.edit || emptyEdit());
  const pose = samplePose(motion, t, pendingEdit(current));
  if (kind === "poses") edit.poses = upsert(edit.poses, pose);
  else if (kind === "roots")
    edit.roots = upsert(edit.roots, { time: t, position: pose.position });
  else {
    const position = poseWorld(pose, motion).positions[
      motion.skeleton.names.indexOf(kind)
    ].toArray() as Vec3;
    edit.effectors = [
      ...edit.effectors.filter(
        (k) => k.joint !== kind || Math.abs(k.time - t) > 1e-5,
      ),
      { time: t, joint: kind, position },
    ].sort((a, b) => a.time - b.time);
  }
  projects.actor(current.id, {
    edit,
    preview: true,
    appliedEditClipId: undefined,
  });
  return t;
}
