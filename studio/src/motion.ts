import { Quaternion, Vector3 } from "three";
import type { Motion } from "./types";

const left = new Quaternion(),
  right = new Quaternion();
export function sampleJoint(
  motion: Motion,
  seconds: number,
  joint: number,
  position: Vector3,
  rotation: Quaternion,
) {
  const frame = Math.max(0, Math.min(seconds * motion.fps, motion.frames - 1));
  const a = Math.floor(frame),
    b = Math.min(a + 1, motion.frames - 1),
    weight = frame - a;
  const start = (a * motion.joints + joint) * 7,
    end = (b * motion.joints + joint) * 7;
  const data = motion.samples;
  position.set(
    data[start] + (data[end] - data[start]) * weight,
    data[start + 1] + (data[end + 1] - data[start + 1]) * weight,
    data[start + 2] + (data[end + 2] - data[start + 2]) * weight,
  );
  left.fromArray(data, start + 3);
  right.fromArray(data, end + 3);
  rotation.copy(left).slerp(right, weight).normalize();
}

export function mainJoints(motion: Motion) {
  return motion.skeleton.names
    .map((name, index) => ({ name, index }))
    .filter(
      ({ name }) =>
        !/Thumb|Index|Middle|Ring|Pinky|Finger|Eye|Jaw|End/.test(name),
    )
    .map(({ index }) => index);
}
