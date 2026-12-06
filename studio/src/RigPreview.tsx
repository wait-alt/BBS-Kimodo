import { useEffect, useRef } from "react";
import * as THREE from "three";
import { OrbitControls } from "three/addons/controls/OrbitControls.js";
import { LineSegments2 } from "three/addons/lines/LineSegments2.js";
import { LineSegmentsGeometry } from "three/addons/lines/LineSegmentsGeometry.js";
import { LineMaterial } from "three/addons/lines/LineMaterial.js";
import { getMotion } from "./api";
import { loadModel, disposeObject } from "./models";
import { ModelRig, autoMap } from "./rig";
import { mainJoints } from "./motion";
import type { Actor, RigProfile } from "./types";

export function RigPreview({
  actor,
  profile,
  source,
  all,
  pick,
  fail,
}: {
  actor: Actor;
  profile: RigProfile;
  source: string;
  all: boolean;
  pick: (kind: "source" | "target", id: string) => void;
  fail: (e: unknown) => void;
}) {
  const host = useRef<HTMLDivElement>(null);
  const current = useRef({ profile, source, all, pick });
  current.current = { profile, source, all, pick };
  useEffect(() => {
    const element = host.current!;
    let disposed = false,
      frame = 0;
    const renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true });
    renderer.setPixelRatio(Math.min(devicePixelRatio, 1.5));
    element.appendChild(renderer.domElement);
    const scene = new THREE.Scene(),
      camera = new THREE.PerspectiveCamera(42, 1, 0.01, 500);
    camera.position.set(2.8, 1.9, 6.3);
    const controls = new OrbitControls(camera, renderer.domElement);
    controls.target.set(0, 1, 0);
    controls.mouseButtons = {
      LEFT: THREE.MOUSE.ROTATE,
      MIDDLE: THREE.MOUSE.PAN,
      RIGHT: THREE.MOUSE.PAN,
    };
    controls.update();
    scene.add(new THREE.HemisphereLight(0xe3f0ff, 0x4b5060, 3));
    const light = new THREE.DirectionalLight(0xffffff, 3);
    light.position.set(2, 4, 3);
    scene.add(light, new THREE.GridHelper(20, 40, 0x506475, 0x28333e));
    const sourceRoot = new THREE.Group(),
      targetRoot = new THREE.Group();
    sourceRoot.position.x = -1.25;
    targetRoot.position.x = 1.25;
    scene.add(sourceRoot, targetRoot);
    const geometry = new THREE.SphereGeometry(1, 8, 6),
      nodeMaterial = new THREE.MeshBasicMaterial({
        color: 0x98dbcb,
        depthTest: false,
      });
    const nodes: THREE.Mesh[] = [];
    const lines: LineSegments2[] = [];
    const dot = (
      parent: THREE.Group,
      p: THREE.Vector3,
      kind: "source" | "target",
      id: string,
    ) => {
      const m = new THREE.Mesh(geometry, nodeMaterial.clone());
      m.position.copy(p);
      m.userData = { kind, id };
      m.renderOrder = 3;
      parent.add(m);
      nodes.push(m);
      return m;
    };
    const line = (parent: THREE.Group, positions: number[]) => {
      const m = new LineMaterial({
        color: 0x8ec4c1,
        linewidth: 2,
        depthTest: false,
        transparent: true,
        opacity: 0.75,
      });
      const l = new LineSegments2(
        new LineSegmentsGeometry().setPositions(positions),
        m,
      );
      l.frustumCulled = false;
      parent.add(l);
      lines.push(l);
    };
    const resize = new ResizeObserver(() => {
      const w = Math.max(1, element.clientWidth),
        h = Math.max(1, element.clientHeight);
      renderer.setSize(w, h);
      camera.aspect = w / h;
      camera.updateProjectionMatrix();
      for (const l of lines) l.material.resolution.set(w, h);
    });
    resize.observe(element);
    let start = { x: 0, y: 0 };
    const raycaster = new THREE.Raycaster();
    const down = (e: PointerEvent) => {
      start = { x: e.clientX, y: e.clientY };
    };
    const up = (e: PointerEvent) => {
      if (
        e.button !== 0 ||
        Math.hypot(e.clientX - start.x, e.clientY - start.y) > 3
      )
        return;
      const r = element.getBoundingClientRect();
      raycaster.setFromCamera(
        new THREE.Vector2(
          ((e.clientX - r.left) / r.width) * 2 - 1,
          (-(e.clientY - r.top) / r.height) * 2 + 1,
        ),
        camera,
      );
      const hit = raycaster.intersectObjects(nodes.filter((n) => n.visible))[0];
      if (hit)
        current.current.pick(hit.object.userData.kind, hit.object.userData.id);
    };
    element.addEventListener("pointerdown", down);
    element.addEventListener("pointerup", up);
    let rig: ModelRig | undefined,
      signature = "",
      targetDots: THREE.Mesh[] = [];
    void Promise.all([getMotion(null), loadModel(actor.model!)])
      .then(([motion, model]) => {
        if (disposed) {
          disposeObject(model);
          return;
        }
        rig = new ModelRig(model);
        targetRoot.add(rig.root);
        const indices = mainJoints(motion),
          set = new Set(indices);
        const positions = motion.skeleton.neutral.map((p) =>
          new THREE.Vector3().fromArray(p),
        );
        const height = -Math.min(...positions.map((p) => p.y));
        positions.forEach((p) => (p.y += height));
        for (let i = 0; i < motion.joints; i++) {
          const node = dot(
            sourceRoot,
            positions[i],
            "source",
            motion.skeleton.names[i],
          );
          node.userData.major = set.has(i);
        }
        line(
          sourceRoot,
          indices
            .filter((i) => set.has(motion.skeleton.parents[i]))
            .flatMap((i) => [
              ...positions[motion.skeleton.parents[i]].toArray(),
              ...positions[i].toArray(),
            ]),
        );
        const preferred = new Set(
          Object.values(autoMap(rig.nodes, motion.skeleton.names)),
        );
        rig.root.updateWorldMatrix(true, true);
        const box = new THREE.Box3().setFromObject(model);
        const size = box.getSize(new THREE.Vector3());
        const scale = 2 / Math.max(0.01, size.y);
        rig.root.scale.setScalar(scale);
        rig.root.updateWorldMatrix(true, true);
        for (const binding of rig.bindings) {
          const p = targetRoot.worldToLocal(
            binding.object.getWorldPosition(new THREE.Vector3()),
          );
          const node = dot(targetRoot, p, "target", binding.id);
          node.userData.major = preferred.has(binding.id);
          targetDots.push(node);
        }
        const b = rig;
        const render = () => {
          if (disposed) return;
          frame = requestAnimationFrame(render);
          const state = current.current;
          const next = JSON.stringify([
            state.profile.yaw,
            state.profile.mapping,
          ]);
          if (signature !== next) {
            signature = next;
            b.root.rotation.y = (state.profile.yaw * Math.PI) / 180;
            b.root.updateWorldMatrix(true, true);
            targetDots.forEach((node, i) =>
              node.position.copy(
                targetRoot.worldToLocal(
                  b.bindings[i].object.getWorldPosition(new THREE.Vector3()),
                ),
              ),
            );
          }
          for (const node of nodes) {
            node.visible =
              state.all ||
              node.userData.major ||
              node.userData.id === state.profile.mapping[state.source];
            const selected =
              node.userData.kind === "source"
                ? node.userData.id === state.source
                : node.userData.id === state.profile.mapping[state.source];
            (node.material as THREE.MeshBasicMaterial).color.set(
              selected
                ? 0xffc678
                : node.userData.kind === "source"
                  ? 0x98dbcb
                  : 0x83b7ec,
            );
            const depth = node
              .getWorldPosition(new THREE.Vector3())
              .applyMatrix4(camera.matrixWorldInverse).z;
            node.scale.setScalar(
              Math.abs(depth) * 0.009 * (selected ? 1.4 : 1),
            );
          }
          for (const l of lines)
            l.material.resolution.set(
              element.clientWidth,
              element.clientHeight,
            );
          renderer.render(scene, camera);
        };
        render();
      })
      .catch(fail);
    return () => {
      disposed = true;
      cancelAnimationFrame(frame);
      resize.disconnect();
      controls.dispose();
      element.removeEventListener("pointerdown", down);
      element.removeEventListener("pointerup", up);
      disposeObject(scene);
      geometry.dispose();
      nodeMaterial.dispose();
      renderer.dispose();
      renderer.domElement.remove();
    };
  }, [actor.model]);
  return (
    <div className="rig-preview">
      <div className="rig-preview-hint">
        左：Kimodo 参考 · 右：目标模型
        <br />
        先点源节点，再点目标节点完成映射 · 当前 {source}
      </div>
      <div ref={host} className="rig-preview-canvas" />
    </div>
  );
}
