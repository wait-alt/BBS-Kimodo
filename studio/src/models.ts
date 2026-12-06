import * as THREE from "three";
import { GLTFLoader } from "three/addons/loaders/GLTFLoader.js";
import { FBXLoader } from "three/addons/loaders/FBXLoader.js";
import type { ModelAsset } from "./types";
import { cubicGeometry } from "./cubic";
import { parseBobj } from "./bobj";

export function disposeObject(object: THREE.Object3D) {
  const geometries = new Set<THREE.BufferGeometry>(),
    materials = new Set<THREE.Material>(),
    textures = new Set<THREE.Texture>();
  object.traverse((child) => {
    const mesh = child as THREE.Mesh;
    if (mesh.geometry) geometries.add(mesh.geometry);
    if (mesh.material)
      for (const material of Array.isArray(mesh.material)
        ? mesh.material
        : [mesh.material]) {
        materials.add(material);
        for (const value of Object.values(material))
          if (value instanceof THREE.Texture) textures.add(value);
      }
    if ((child as THREE.SkinnedMesh).skeleton)
      (child as THREE.SkinnedMesh).skeleton.dispose();
  });
  geometries.forEach((value) => value.dispose());
  materials.forEach((value) => value.dispose());
  textures.forEach((value) => value.dispose());
}

export async function loadModel(asset: ModelAsset): Promise<THREE.Group> {
  const manager = new THREE.LoadingManager();
  manager.setURLModifier((url) => {
    if (
      url.startsWith("data:") ||
      url.startsWith("blob:") ||
      /^\/api\/assets\/[a-f0-9]{32}$/.test(url)
    )
      return url;
    const name = decodeURIComponent(url).replaceAll("\\", "/").split("/").pop();
    const matches = asset.files.filter((file) => file.name === name);
    if (matches.length > 1)
      throw new Error(
        `模型依赖文件同名：${name}，请为依赖使用不同文件名后重新导入`,
      );
    const file = matches[0];
    if (!file) throw new Error(`缺少模型依赖文件：${name}，请与模型一起导入`);
    return "/api/assets/" + file.id;
  });
  const url = "/api/assets/" + asset.main;
  if (asset.format === "glb" || asset.format === "gltf") {
    const result = await new GLTFLoader(manager).loadAsync(url);
    return result.scene;
  }
  if (asset.format === "fbx") return new FBXLoader(manager).loadAsync(url);
  if (asset.format === "bobj") {
    const response = await fetch(url);
    if (!response.ok) throw new Error("BOBJ 文件无法加载");
    const textureFile = asset.files.find((f) =>
      /\.(png|jpe?g|webp)$/i.test(f.name),
    );
    const texture = textureFile
      ? await new THREE.TextureLoader(manager).loadAsync(
          "/api/assets/" + textureFile.id,
        )
      : null;
    if (texture) {
      texture.colorSpace = THREE.SRGBColorSpace;
      texture.magFilter = THREE.NearestFilter;
      texture.minFilter = THREE.NearestFilter;
    }
    return parseBobj(
      await response.text(),
      new THREE.MeshStandardMaterial({
        map: texture,
        color: texture ? 0xffffff : 0xb5d9d1,
        roughness: 0.75,
        side: THREE.DoubleSide,
        alphaTest: 0.1,
      }),
    );
  }
  if (asset.format === "json") {
    const response = await fetch(url);
    if (!response.ok) throw new Error("Cubic 模型文件无法加载");
    return loadCubic(await response.json(), asset, manager);
  }
  throw new Error("不支持的模型格式");
}

// Cubic geometry preview. Actor transforms remain separate from model pixel coordinates.
async function loadCubic(
  data: any,
  asset: ModelAsset,
  manager: THREE.LoadingManager,
) {
  data = data.model || data;
  if (!data.groups || !Array.isArray(data.texture))
    throw new Error("需要 BBS model.bbs.json（包含 groups 和 texture）");
  const root = new THREE.Group();
  root.name = "BBS Cubic";
  root.scale.setScalar(1 / 16);
  root.rotation.y = Math.PI;
  const textureFile = asset.files.find((file) =>
    /\.(png|jpe?g|webp)$/i.test(file.name),
  );
  const texture = textureFile
    ? await new THREE.TextureLoader(manager).loadAsync(
        "/api/assets/" + textureFile.id,
      )
    : null;
  if (texture) {
    texture.magFilter = THREE.NearestFilter;
    texture.minFilter = THREE.NearestFilter;
    texture.colorSpace = THREE.SRGBColorSpace;
  }
  const material = new THREE.MeshStandardMaterial({
    color: texture ? 0xffffff : 0xb5d9d1,
    map: texture,
    roughness: 0.78,
    side: THREE.DoubleSide,
    alphaTest: 0.1,
  });
  const groups = new Map<string, THREE.Group>();
  const vec = (value: unknown): number[] =>
    Array.isArray(value) && value.length === 3 ? value : [0, 0, 0];
  const rotation = (value: unknown) => {
    const v = vec(value);
    return new THREE.Euler(
      (v[0] * Math.PI) / 180,
      (v[1] * Math.PI) / 180,
      (v[2] * Math.PI) / 180,
      "ZYX",
    );
  };
  for (const name of Object.keys(data.groups)) {
    const group = new THREE.Group();
    group.name = name;
    group.userData.rigJoint = true;
    groups.set(name, group);
  }
  for (const [name, group] of groups) {
    const value = data.groups[name];
    const origin = vec(value.origin),
      parent = data.groups[value.parent],
      parentOrigin = vec(parent?.origin);
    group.position.set(
      origin[0] - parentOrigin[0],
      origin[1] - parentOrigin[1],
      origin[2] - parentOrigin[2],
    );
    group.rotation.copy(rotation(value.rotate));
    if (value.parent && !groups.has(value.parent))
      throw new Error(`骨骼 ${name} 的父级不存在`);
    let ancestor = value.parent,
      depth = 0;
    while (ancestor && data.groups[ancestor]) {
      if (++depth > groups.size) throw new Error("骨架层级形成循环");
      ancestor = data.groups[ancestor].parent;
    }
    (groups.get(value.parent) || root).add(group);
    for (const cube of value.cubes || []) {
      const pivot = vec(cube.origin);
      const geometry = cubicGeometry(cube, data.texture);
      const holder = new THREE.Group();
      holder.position.set(
        pivot[0] - origin[0],
        pivot[1] - origin[1],
        pivot[2] - origin[2],
      );
      holder.rotation.copy(rotation(cube.rotate));
      const mesh = new THREE.Mesh(geometry, material);
      mesh.position.set(-pivot[0], -pivot[1], -pivot[2]);
      holder.add(mesh);
      group.add(holder);
    }
    if (value.meshes?.length)
      root.userData.notice =
        "此 Cubic 含自定义网格；当前仅显示立方体部分，自定义网格将在格式适配阶段接入。";
  }
  return root;
}

export interface SkinData {
  bind_vertices: number[][];
  faces: number[][];
  bind_rig_transform: number[][][];
  lbs_indices: number[][];
  lbs_weights: number[][];
}
let skinRequest: Promise<SkinData> | null = null;
export function getSkin() {
  skinRequest ||= fetch("/api/skin")
    .then(async (r) => {
      if (!r.ok) throw new Error("原生参考网格不可用");
      return r.json();
    })
    .catch((error) => {
      skinRequest = null;
      throw error;
    });
  return skinRequest;
}

export function nativeSkin(data: SkinData, color = 0x86cbbc) {
  const geometry = new THREE.BufferGeometry();
  geometry.setAttribute(
    "position",
    new THREE.Float32BufferAttribute(data.bind_vertices.flat(), 3),
  );
  geometry.setIndex(data.faces.flat());
  for (let part = 0; part < 2; part++) {
    geometry.setAttribute(
      part ? "skinIndex2" : "skinIndex",
      new THREE.Uint16BufferAttribute(
        data.lbs_indices.flatMap((row) => row.slice(part * 4, part * 4 + 4)),
        4,
      ),
    );
    geometry.setAttribute(
      part ? "skinWeight2" : "skinWeight",
      new THREE.Float32BufferAttribute(
        data.lbs_weights.flatMap((row) => row.slice(part * 4, part * 4 + 4)),
        4,
      ),
    );
  }
  geometry.computeVertexNormals();
  const material = new THREE.MeshStandardMaterial({
    color,
    roughness: 0.63,
    metalness: 0.08,
  });
  // SOMA uses eight influences. Retain all eight for parity with upstream LBS.
  material.onBeforeCompile = (shader) => {
    shader.vertexShader = shader.vertexShader
      .replace(
        "#include <skinning_pars_vertex>",
        "#include <skinning_pars_vertex>\nattribute vec4 skinIndex2;\nattribute vec4 skinWeight2;",
      )
      .replace(
        "#include <skinbase_vertex>",
        "#include <skinbase_vertex>\nmat4 boneMatE = getBoneMatrix(skinIndex2.x);\nmat4 boneMatF = getBoneMatrix(skinIndex2.y);\nmat4 boneMatG = getBoneMatrix(skinIndex2.z);\nmat4 boneMatH = getBoneMatrix(skinIndex2.w);",
      )
      .replace(
        "#include <skinning_vertex>",
        THREE.ShaderChunk.skinning_vertex.replace(
          "transformed =",
          "skinned += boneMatE * skinVertex * skinWeight2.x;\nskinned += boneMatF * skinVertex * skinWeight2.y;\nskinned += boneMatG * skinVertex * skinWeight2.z;\nskinned += boneMatH * skinVertex * skinWeight2.w;\ntransformed =",
        ),
      )
      .replace(
        "#include <skinnormal_vertex>",
        THREE.ShaderChunk.skinnormal_vertex.replace(
          "skinMatrix = bindMatrixInverse",
          "skinMatrix += skinWeight2.x * boneMatE + skinWeight2.y * boneMatF + skinWeight2.z * boneMatG + skinWeight2.w * boneMatH;\nskinMatrix = bindMatrixInverse",
        ),
      );
  };
  material.customProgramCacheKey = () => "soma-eight-influences-v1";
  const mesh = new THREE.SkinnedMesh(geometry, material);
  const bones = data.bind_rig_transform.map(() => new THREE.Bone());
  const inverses = data.bind_rig_transform.map((matrix) =>
    new THREE.Matrix4().fromArray(matrix.flat()).transpose().invert(),
  );
  mesh.bind(new THREE.Skeleton(bones, inverses), new THREE.Matrix4());
  mesh.frustumCulled = false;
  return { mesh, bones };
}
