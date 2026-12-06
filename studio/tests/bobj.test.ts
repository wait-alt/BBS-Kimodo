import { expect, it } from "vitest";
import { MeshStandardMaterial, SkinnedMesh, Vector3 } from "three";
import { parseBobj } from "../src/bobj";
import { ModelRig } from "../src/rig";

it("reads BBS empty root parents and row-major bind matrices, retaining four weighted influences", () => {
  const model = parseBobj(
    `arm_name TestArm
arm_bone Hips  0 1 0 1 0 0 0 0 1 0 1 0 0 1 0 0 0 0 1
arm_bone Head Hips 0 2 0 1 0 0 0 0 1 0 2 0 0 1 0 0 0 0 1
o SyntheticTriangle
o_arm TestArm
v 0 1 0
vw Hips 1
v 1 1 0
vw Hips 0.25
vw Head 0.75
v 0 2 0
vw Head 1
f 1 2 3`,
    new MeshStandardMaterial(),
  );
  const rig = new ModelRig(model);
  expect(rig.nodes).toHaveLength(2);
  expect(rig.nodes[1].parent).toBe(rig.nodes[0].id);
  model.updateMatrixWorld(true);
  expect(rig.bindings[0].object.getWorldPosition(new Vector3()).y).toBe(1);
  expect(rig.bindings[1].object.position.y).toBe(1);
  let mesh: SkinnedMesh | undefined;
  model.traverse((o) => {
    if ((o as SkinnedMesh).isSkinnedMesh) mesh = o as SkinnedMesh;
  });
  expect(mesh!.geometry.getAttribute("skinWeight").getX(1)).toBe(0.75);
  expect(mesh!.geometry.getAttribute("skinIndex").getX(1)).toBe(1);
  expect(mesh!.skeleton.bones[1].name).toBe("Head");
});
