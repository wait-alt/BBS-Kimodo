import * as THREE from "three";

// BBS BOBJLoader's text format: OBJ geometry plus arm_name / arm_bone / vw.
export function parseBobj(text: string, material: THREE.Material) {
  const root = new THREE.Group();
  root.name = "BBS BOBJ";
  const vertices: number[][] = [],
    uvs: number[][] = [],
    normals: number[][] = [],
    weights: { name: string; weight: number }[][] = [];
  const meshes: { name: string; arm?: string; faces: string[][] }[] = [];
  const arms = new Map<
    string,
    { name: string; parent: string; matrix: THREE.Matrix4 }[]
  >();
  let mesh: (typeof meshes)[number] | undefined,
    arm: ReturnType<typeof arms.get>;
  for (const line of text.split(/\r?\n/)) {
    const [tag, ...v] = line.trim().split(/\s+/);
    switch (tag) {
      case "o":
        mesh = { name: v[0], faces: [] };
        meshes.push(mesh);
        break;
      case "o_arm":
        if (mesh) mesh.arm = v[0];
        break;
      case "v":
        vertices.push(v.slice(0, 3).map(Number));
        weights.push([]);
        break;
      case "vw":
        weights.at(-1)?.push({ name: v[0], weight: Number(v[1]) });
        break;
      case "vt":
        uvs.push(v.slice(0, 2).map(Number));
        break;
      case "vn":
        normals.push(v.slice(0, 3).map(Number));
        break;
      case "f":
        if (mesh)
          for (let i = 1; i < v.length - 1; i++)
            mesh.faces.push([v[0], v[i], v[i + 1]]);
        break;
      case "arm_name":
        arm = [];
        arms.set(v[0], arm);
        break;
      case "arm_bone": {
        // BBS writes an empty parent as two spaces for armature roots.
        if (v.length === 20) v.splice(1, 0, "");
        const values = v.slice(5, 21).map(Number);
        if (values.length !== 16 || values.some((n) => !Number.isFinite(n)))
          throw new Error("BOBJ 骨骼矩阵无效");
        arm?.push({
          name: v[0],
          parent: v[1],
          matrix: new THREE.Matrix4().fromArray(values).transpose(),
        });
        break;
      }
    }
  }
  if (!meshes.length)
    throw new Error("BOBJ 文件没有模型几何（可能是仅动作文件）");
  const skeletons = new Map<string, THREE.Skeleton>();
  for (const [name, entries] of arms) {
    const bones = entries.map((e) => {
      const b = new THREE.Bone();
      b.name = e.name;
      return b;
    });
    entries.forEach((e, i) => {
      const parent = entries.findIndex((p) => p.name === e.parent);
      const visited = new Set([i]);
      let p = parent;
      while (p >= 0) {
        if (visited.has(p)) throw new Error("BOBJ 骨骼层级形成循环");
        visited.add(p);
        p = entries.findIndex((q) => q.name === entries[p].parent);
      }
      const local =
        parent < 0
          ? e.matrix
          : entries[parent].matrix.clone().invert().multiply(e.matrix);
      local.decompose(bones[i].position, bones[i].quaternion, bones[i].scale);
      (parent < 0 ? root : bones[parent]).add(bones[i]);
    });
    root.updateMatrixWorld(true);
    skeletons.set(
      name,
      new THREE.Skeleton(
        bones,
        entries.map((e) => e.matrix.clone().invert()),
      ),
    );
  }
  const index = (s: string | undefined, count: number) =>
    s ? (Number(s) < 0 ? count + Number(s) : Number(s) - 1) : -1;
  for (const entry of meshes) {
    const skeleton = entry.arm ? skeletons.get(entry.arm) : undefined;
    if (entry.arm && !skeleton) throw new Error("BOBJ 缺少骨架：" + entry.arm);
    const p: number[] = [],
      n: number[] = [],
      uv: number[] = [],
      si: number[] = [],
      sw: number[] = [];
    let hasNormals = true;
    for (const face of entry.faces)
      for (const token of face) {
        const [vs, ts, ns] = token.split("/");
        const vi = index(vs, vertices.length),
          ti = index(ts, uvs.length),
          ni = index(ns, normals.length);
        if (!vertices[vi]) throw new Error("BOBJ 面片引用不存在的顶点");
        p.push(...vertices[vi]);
        uv.push(...(uvs[ti] || [0, 0]));
        n.push(...(normals[ni] || [0, 0, 0]));
        hasNormals &&= !!normals[ni];
        if (skeleton) {
          const w = weights[vi]
            .map((w) => ({
              i: skeleton.bones.findIndex((b) => b.name === w.name),
              w: w.weight,
            }))
            .filter((w) => w.i >= 0 && w.w > 0)
            .sort((a, b) => b.w - a.w)
            .slice(0, 4);
          if (!w.length) w.push({ i: 0, w: 1 });
          const total = w.reduce((sum, v) => sum + v.w, 0);
          for (let i = 0; i < 4; i++) {
            si.push(w[i]?.i || 0);
            sw.push(w[i] ? w[i].w / total : 0);
          }
        }
      }
    const geometry = new THREE.BufferGeometry();
    geometry.setAttribute("position", new THREE.Float32BufferAttribute(p, 3));
    geometry.setAttribute("normal", new THREE.Float32BufferAttribute(n, 3));
    geometry.setAttribute("uv", new THREE.Float32BufferAttribute(uv, 2));
    if (!hasNormals) geometry.computeVertexNormals();
    let object: THREE.Mesh;
    if (skeleton) {
      geometry.setAttribute(
        "skinIndex",
        new THREE.Uint16BufferAttribute(si, 4),
      );
      geometry.setAttribute(
        "skinWeight",
        new THREE.Float32BufferAttribute(sw, 4),
      );
      const skinned = new THREE.SkinnedMesh(geometry, material);
      skinned.bind(skeleton, new THREE.Matrix4());
      skinned.frustumCulled = false;
      object = skinned;
    } else object = new THREE.Mesh(geometry, material);
    object.name = entry.name;
    root.add(object);
  }
  return root;
}
