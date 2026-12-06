import * as THREE from "three";
import type { Motion, RigNode, RigProfile } from "./types";

interface Binding {
  id: string;
  object: THREE.Object3D;
  position: THREE.Vector3;
  quaternion: THREE.Quaternion;
  scale: THREE.Vector3;
  worldPosition: THREE.Vector3;
  worldQuaternion: THREE.Quaternion;
}
const normalized = (name: string) =>
  name
    .toLowerCase()
    .replace(/^mixamorig\d*[:_]?/, "")
    .replace(/[^a-z0-9]/g, "");
const aliases: Record<string, string[]> = {
  Hips: ["hips", "pelvis", "hip", "waist"],
  Spine1: ["spine", "spine1", "torsolower", "body"],
  Spine2: ["spine2", "spine01"],
  Chest: ["chest", "spine3", "spine02", "upperbody", "torso", "lowbody"],
  Neck1: ["neck", "neck1"],
  Neck2: ["neck2"],
  Head: ["head"],
  LeftShoulder: ["leftshoulder", "lshoulder", "claviclel"],
  RightShoulder: ["rightshoulder", "rshoulder", "clavicler"],
  LeftArm: ["leftarm", "arml", "larm", "upperarml", "leftupperarm"],
  RightArm: ["rightarm", "armr", "rarm", "upperarmr", "rightupperarm"],
  LeftForeArm: [
    "leftforearm",
    "forearml",
    "lowerarml",
    "leftelbow",
    "elbowleft",
    "leftarm2",
    "arml2",
    "lowleftarm",
  ],
  RightForeArm: [
    "rightforearm",
    "forearmr",
    "lowerarmr",
    "rightelbow",
    "elbowright",
    "rightarm2",
    "armr2",
    "lowrightarm",
  ],
  LeftHand: ["lefthand", "handl", "wristl", "leftarmend", "lowleftarmend"],
  RightHand: ["righthand", "handr", "wristr", "rightarmend", "lowrightarmend"],
  LeftLeg: ["leftupleg", "leftthigh", "thighl", "leftleg", "legl"],
  RightLeg: ["rightupleg", "rightthigh", "thighr", "rightleg", "legr"],
  LeftShin: [
    "leftshin",
    "shinl",
    "calfl",
    "leftknee",
    "leftleg2",
    "legl2",
    "lowleftleg",
    "lowlegleft",
  ],
  RightShin: [
    "rightshin",
    "shinr",
    "calfr",
    "rightknee",
    "rightleg2",
    "legr2",
    "lowrightleg",
    "lowlegright",
  ],
  LeftFoot: ["leftfoot", "footl", "anklel", "leftlegend", "lowleftlegend"],
  RightFoot: ["rightfoot", "footr", "ankler", "rightlegend", "lowrightlegend"],
  LeftToeBase: ["lefttoebase", "toel"],
  RightToeBase: ["righttoebase", "toer"],
};
export function autoMap(
  nodes: RigNode[],
  names: string[],
): Record<string, string> {
  const mapping: Record<string, string> = {},
    used = new Set<string>();
  const bbsRoot =
    nodes.find((n) => normalized(n.name) === "movex") ||
    nodes.find((n) => normalized(n.name) === "anchor");
  if (bbsRoot) {
    mapping.Hips = bbsRoot.id;
    used.add(bbsRoot.id);
  }
  // Prefer exact canonical names, then explicit aliases. Ambiguous matches remain unassigned.
  for (const canonical of names) {
    if (mapping[canonical]) continue;
    const matches = nodes.filter(
      (n) => normalized(n.name) === normalized(canonical),
    );
    if (matches.length === 1 && !used.has(matches[0].id)) {
      mapping[canonical] = matches[0].id;
      used.add(matches[0].id);
    }
  }
  // Mixamo calls the lower leg LeftLeg and the thigh LeftUpLeg.
  for (const side of ["Left", "Right"]) {
    const upper = nodes.find(
      (n) => normalized(n.name) === normalized(side + "UpLeg"),
    );
    const lower = nodes.find(
      (n) => normalized(n.name) === normalized(side + "Leg"),
    );
    if (upper && lower) {
      mapping[side + "Leg"] = upper.id;
      mapping[side + "Shin"] = lower.id;
      used.add(upper.id);
      used.add(lower.id);
    }
  }
  for (const canonical of names)
    if (!mapping[canonical]) {
      let matches = nodes.filter(
        (n) =>
          !used.has(n.id) && aliases[canonical]?.includes(normalized(n.name)),
      );
      if (
        canonical === "Spine1" &&
        matches.some((n) => normalized(n.name) === "torsolower")
      )
        matches = matches.filter((n) => normalized(n.name) === "torsolower");
      if (matches.length === 1) {
        mapping[canonical] = matches[0].id;
        used.add(matches[0].id);
      }
    }
  return mapping;
}
export const newProfile = (): RigProfile => ({
  schema: "kimodo-studio-rig/1",
  mapping: {},
  yaw: 0,
  rootScale: 1,
  enabled: false,
});

export class ModelRig {
  nodes: RigNode[] = [];
  bindings: Binding[] = [];
  private byId = new Map<string, Binding>();
  private basis = new THREE.Group();
  private correction = new Map<string, THREE.Quaternion>();
  private signature = "";
  private heightRatio = 1;
  constructor(readonly model: THREE.Group) {
    // Calibration is independent of actor scene placement and original model units.
    this.basis.add(model);
    const walk = (
      object: THREE.Object3D,
      path: string,
      parent: string | null,
    ) => {
      let next = parent;
      if ((object as THREE.Bone).isBone || object.userData.rigJoint) {
        this.nodes.push({ id: path, name: object.name || path, parent });
        next = path;
        this.bindings.push({
          id: path,
          object,
          position: object.position.clone(),
          quaternion: object.quaternion.clone(),
          scale: object.scale.clone(),
          worldPosition: new THREE.Vector3(),
          worldQuaternion: new THREE.Quaternion(),
        });
      }
      object.children.forEach((child, i) => walk(child, path + "/" + i, next));
    };
    walk(model, "0", null);
    this.bindings.forEach((b) => this.byId.set(b.id, b));
  }
  get root() {
    return this.basis;
  }
  restore() {
    for (const b of this.bindings) {
      b.object.position.copy(b.position);
      b.object.quaternion.copy(b.quaternion);
      b.object.scale.copy(b.scale);
    }
  }
  configure(profile: RigProfile, motion: Motion) {
    const signature = JSON.stringify(profile);
    if (signature === this.signature) return;
    this.signature = signature;
    this.restore();
    this.basis.rotation.y = (profile.yaw * Math.PI) / 180;
    this.basis.updateWorldMatrix(true, true);
    const actor = this.basis.parent!;
    const inverse = actor.matrixWorld.clone().invert();
    for (const b of this.bindings) {
      const m = new THREE.Matrix4().multiplyMatrices(
        inverse,
        b.object.matrixWorld,
      );
      m.decompose(b.worldPosition, b.worldQuaternion, new THREE.Vector3());
    }
    this.correction.clear();
    const names = motion.skeleton.names,
      parents = motion.skeleton.parents;
    for (const name of names) {
      const target = profile.mapping[name];
      const b = this.byId.get(target),
        i = names.indexOf(name);
      if (!b || i < 0) continue;
      // The next mapped descendant supplies the bone axis, even when helper bones intervene.
      let child = -1;
      for (let j = i + 1; j < names.length; j++) {
        let p = parents[j];
        while (p >= 0 && p !== i) p = parents[p];
        if (
          p === i &&
          profile.mapping[names[j]] &&
          this.byId.has(profile.mapping[names[j]])
        ) {
          child = j;
          break;
        }
      }
      const q = new THREE.Quaternion();
      // A BBS motion pivot can sit ABOVE the pelvis. Its child offset must not
      // turn the whole hierarchy upside down when aligning a source spine.
      if (i === 0) {
        q.identity();
      } else if (child >= 0) {
        const targetDir = this.byId
          .get(profile.mapping[names[child]])!
          .worldPosition.clone()
          .sub(b.worldPosition);
        const sourceDir = new THREE.Vector3()
          .fromArray(motion.skeleton.neutral[child])
          .sub(new THREE.Vector3().fromArray(motion.skeleton.neutral[i]));
        if (targetDir.length() > 1e-6 && sourceDir.length() > 1e-6)
          q.setFromUnitVectors(targetDir.normalize(), sourceDir.normalize());
      } else {
        let parent = parents[i];
        while (parent >= 0) {
          const targetParent = this.byId.get(profile.mapping[names[parent]]);
          if (targetParent && this.correction.has(targetParent.id)) {
            q.copy(this.correction.get(targetParent.id)!).multiply(
              targetParent.worldQuaternion.clone().invert(),
            );
            break;
          }
          parent = parents[parent];
        }
      }
      this.correction.set(target, q.multiply(b.worldQuaternion));
    }
    const hip = this.byId.get(profile.mapping.Hips),
      foot =
        this.byId.get(profile.mapping.LeftFoot) ||
        this.byId.get(profile.mapping.LeftShin) ||
        this.byId.get(profile.mapping.LeftLeg);
    const sourceFoot = profile.mapping.LeftFoot
      ? "LeftFoot"
      : profile.mapping.LeftShin
        ? "LeftShin"
        : "LeftLeg";
    this.heightRatio =
      hip && foot
        ? Math.max(0.01, hip.worldPosition.distanceTo(foot.worldPosition)) /
          Math.max(
            0.01,
            new THREE.Vector3()
              .fromArray(motion.skeleton.neutral[0])
              .distanceTo(
                new THREE.Vector3().fromArray(
                  motion.skeleton.neutral[names.indexOf(sourceFoot)],
                ),
              ),
          )
        : 1;
  }
  apply(
    profile: RigProfile,
    motion: Motion,
    positions: THREE.Vector3[],
    rotations: THREE.Quaternion[],
  ) {
    this.configure(profile, motion);
    this.restore();
    const actor = this.basis.parent!;
    actor.updateWorldMatrix(true, false);
    const actorRotation = actor.getWorldQuaternion(new THREE.Quaternion());
    const reverse = new Map(
      Object.entries(profile.mapping).map(([name, key]) => [
        key,
        motion.skeleton.names.indexOf(name),
      ]),
    );
    for (const b of this.bindings) {
      const i = reverse.get(b.id);
      if (i === undefined || i < 0) continue;
      const desired = actorRotation
        .clone()
        .multiply(rotations[i])
        .multiply(this.correction.get(b.id) || b.worldQuaternion);
      const parent = b.object.parent!;
      parent.updateWorldMatrix(true, false);
      b.object.quaternion.copy(
        parent
          .getWorldQuaternion(new THREE.Quaternion())
          .invert()
          .multiply(desired),
      );
      if (i === 0) {
        const restHeight = -Math.min(
          ...motion.skeleton.neutral.map((p) => p[1]),
        );
        const p = positions[0]
          .clone()
          .sub(new THREE.Vector3(0, restHeight, 0))
          .multiplyScalar(this.heightRatio * profile.rootScale)
          .add(b.worldPosition);
        b.object.position.copy(parent.worldToLocal(actor.localToWorld(p)));
      }
      b.object.updateWorldMatrix(false, true);
    }
  }
  mappedPositions(profile: RigProfile, motion: Motion) {
    const actor = this.basis.parent!;
    this.basis.updateWorldMatrix(true, true);
    const inverse = actor.matrixWorld.clone().invert();
    return motion.skeleton.names.map((name) => {
      const b = this.byId.get(profile.mapping[name]);
      return b
        ? b.object.getWorldPosition(new THREE.Vector3()).applyMatrix4(inverse)
        : null;
    });
  }
  sourceRoot(position: THREE.Vector3, profile: RigProfile, motion: Motion) {
    const hip = this.byId.get(profile.mapping.Hips);
    const restHeight = -Math.min(...motion.skeleton.neutral.map((p) => p[1]));
    return position
      .clone()
      .sub(hip?.worldPosition || new THREE.Vector3())
      .divideScalar(this.heightRatio * profile.rootScale)
      .add(new THREE.Vector3(0, restHeight, 0));
  }
  targetRoot(position: THREE.Vector3, profile: RigProfile, motion: Motion) {
    const hip = this.byId.get(profile.mapping.Hips);
    const restHeight = -Math.min(...motion.skeleton.neutral.map((p) => p[1]));
    return position
      .clone()
      .sub(new THREE.Vector3(0, restHeight, 0))
      .multiplyScalar(this.heightRatio * profile.rootScale)
      .add(hip?.worldPosition || new THREE.Vector3());
  }
}
