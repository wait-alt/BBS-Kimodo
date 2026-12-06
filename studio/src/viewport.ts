import * as THREE from "three";
import { OrbitControls } from "three/addons/controls/OrbitControls.js";
import { TransformControls } from "three/addons/controls/TransformControls.js";
import { LineSegments2 } from "three/addons/lines/LineSegments2.js";
import { LineSegmentsGeometry } from "three/addons/lines/LineSegmentsGeometry.js";
import { LineMaterial } from "three/addons/lines/LineMaterial.js";
import { getMotion } from "./api";
import { disposeObject, getSkin, loadModel, nativeSkin } from "./models";
import { mainJoints, sampleJoint } from "./motion";
import { playback } from "./core";
import {
  frameTime,
  poseWorld,
  samplePose,
  sampleRoot,
  pendingEdit,
} from "./editing";
import { ModelRig } from "./rig";
import { download } from "./files";
import type { Actor, Motion, PoseKey, Quat, Vec3, ViewSettings } from "./types";

interface Character {
  key: string;
  signature: string;
  actor: Actor;
  root: THREE.Group;
  skeleton: THREE.Group;
  motion?: Motion;
  reference?: Motion;
  bones?: THREE.Bone[];
  mesh?: THREE.SkinnedMesh;
  nodes?: THREE.InstancedMesh;
  lines?: LineSegments2;
  edges?: number[];
  trajectory?: THREE.Line;
  loaded?: boolean;
  rig?: ModelRig;
  draftPose?: PoseKey;
  ghosts?: THREE.Group;
  ghostSources?: unknown[];
  contacts?: THREE.Group;
  direction?: THREE.ArrowHelper;
  pathSources?: unknown[];
  opacity?: number;
}
export class Viewport {
  private renderer: THREE.WebGLRenderer;
  private scene = new THREE.Scene();
  private camera: THREE.PerspectiveCamera | THREE.OrthographicCamera;
  private perspective = new THREE.PerspectiveCamera(42, 1, 0.01, 1000);
  private ortho = new THREE.OrthographicCamera(-3, 3, 3, -3, 0.01, 1000);
  private controls: OrbitControls;
  private gizmo: TransformControls;
  private characters = new Map<string, Character>();
  private grid = new THREE.GridHelper(40, 80, 0x414958, 0x252b36);
  private resize: ResizeObserver;
  private disposed = false;
  private recorder: MediaRecorder | null = null;
  private captureFrame?: () => void;
  private frame = 0;
  private previous = performance.now();
  private lastRender = 0;
  private changed = true;
  private selected: string | null = null;
  private comparing = false;
  private joint: number | null = null;
  private editKind: "pose" | "root" = "pose";
  private poseHandle = new THREE.Object3D();
  private dragPose?: PoseKey;
  private raycaster = new THREE.Raycaster();
  private pointer = new THREE.Vector2();
  private matrix = new THREE.Matrix4();
  private pos = new THREE.Vector3();
  private rot = new THREE.Quaternion();
  private unit = new THREE.Vector3(1, 1, 1);
  private cleanups: (() => void)[] = [];
  settings: ViewSettings;
  constructor(
    private host: HTMLDivElement,
    settings: ViewSettings,
    private callbacks: {
      select: (id: string) => void;
      transform: (id: string, patch: Partial<Actor>) => void;
      error: (message: string) => void;
      tick: () => void;
      pose: (id: string, pose: PoseKey) => void;
      root: (id: string, key: { time: number; position: Vec3 }) => void;
      joint: (index: number) => void;
    },
  ) {
    this.settings = settings;
    this.renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true });
    this.renderer.setPixelRatio(Math.min(devicePixelRatio, 1.75));
    this.renderer.outputColorSpace = THREE.SRGBColorSpace;
    this.renderer.toneMapping = THREE.ACESFilmicToneMapping;
    this.host.appendChild(this.renderer.domElement);
    this.perspective.position.set(2.8, 1.9, 4.2);
    this.camera = this.perspective;
    this.controls = this.makeControls();
    this.scene.add(new THREE.HemisphereLight(0xdbe7ff, 0x44464e, 2.4));
    const light = new THREE.DirectionalLight(0xffffff, 3.6);
    light.position.set(3, 5, 4);
    this.scene.add(light);
    const rim = new THREE.DirectionalLight(0x81b9ff, 2);
    rim.position.set(-3, 2, -3);
    this.scene.add(rim);
    this.scene.add(this.grid);
    const axes = new THREE.AxesHelper(0.45);
    axes.position.set(-2, 0.005, -2);
    this.scene.add(axes);
    this.gizmo = new TransformControls(this.camera, this.renderer.domElement);
    this.gizmo.setSize(0.75);
    this.scene.add(this.gizmo.getHelper());
    this.gizmo.addEventListener("dragging-changed", (event) => {
      this.controls.enabled = !event.value;
    });
    this.gizmo.addEventListener("change", () => {
      this.changed = true;
    });
    this.gizmo.addEventListener("mouseUp", () => {
      if (this.gizmo.object === this.poseHandle) {
        const c = this.characters.get(this.selected || "");
        if (c?.draftPose) {
          if (this.editKind === "root")
            this.callbacks.root(c.key, {
              time: c.draftPose.time,
              position: c.draftPose.position,
            });
          else this.callbacks.pose(c.key, c.draftPose);
        }
        if (c) c.draftPose = undefined;
        this.dragPose = undefined;
        return;
      }
      const object = this.gizmo.object;
      if (object && this.selected)
        this.callbacks.transform(this.selected, {
          position: object.position.toArray() as Vec3,
          rotation: [
            object.rotation.x,
            object.rotation.y,
            object.rotation.z,
          ].map((v) => (v * 180) / Math.PI) as Vec3,
          scale: object.scale.toArray().map((v) => Math.max(0.001, v)) as Vec3,
        });
    });
    this.gizmo.addEventListener("mouseDown", () => {
      if (this.joint === null) return;
      const c = this.characters.get(this.selected || "");
      if (!c?.motion) return;
      playback.playing = false;
      playback.time = frameTime(playback.time, c.actor.duration);
      this.dragPose = samplePose(c.motion, playback.time, pendingEdit(c.actor));
    });
    this.gizmo.addEventListener("objectChange", () => {
      if (this.joint === null || !this.dragPose) return;
      const c = this.characters.get(this.selected || "");
      if (!c?.motion) return;
      const key = structuredClone(this.dragPose);
      if (this.gizmo.mode === "translate" && this.joint === 0) {
        key.position = (
          c.rig && c.actor.rig?.enabled
            ? c.rig.sourceRoot(this.poseHandle.position, c.actor.rig, c.motion)
            : this.poseHandle.position
        ).toArray() as Vec3;
        if (this.editKind === "root")
          key.position[1] = this.dragPose.position[1];
      } else {
        const parent = c.motion.skeleton.parents[this.joint];
        const q = this.poseHandle.quaternion.clone();
        if (parent >= 0)
          q.premultiply(poseWorld(key, c.motion).rotations[parent].invert());
        key.rotations[this.joint] = q.normalize().toArray() as Quat;
      }
      c.draftPose = key;
      this.changed = true;
    });
    let start = { x: 0, y: 0 },
      onGizmo = false;
    const down = (e: PointerEvent) => {
      start = { x: e.clientX, y: e.clientY };
      onGizmo = !!this.gizmo.axis;
    };
    const up = (e: PointerEvent) => {
      if (
        e.button !== 0 ||
        onGizmo ||
        this.comparing ||
        Math.hypot(e.clientX - start.x, e.clientY - start.y) > 3
      )
        return;
      const rect = this.renderer.domElement.getBoundingClientRect();
      this.pointer.set(
        ((e.clientX - rect.left) / rect.width) * 2 - 1,
        (-(e.clientY - rect.top) / rect.height) * 2 + 1,
      );
      this.raycaster.setFromCamera(this.pointer, this.camera);
      const selectedCharacter = this.characters.get(this.selected || "");
      if (
        this.joint !== null &&
        selectedCharacter?.nodes &&
        this.settings.nodes &&
        this.settings.skeleton
      ) {
        const hit = this.raycaster.intersectObject(selectedCharacter.nodes)[0];
        if (hit?.instanceId !== undefined) {
          this.callbacks.joint(
            selectedCharacter.nodes.userData.joints[hit.instanceId],
          );
          return;
        }
      }
      const hit = this.raycaster.intersectObjects(
        [...this.characters.values()]
          .filter((c) => c.root.visible)
          .map((c) => c.root),
        true,
      )[0];
      let object: THREE.Object3D | null = hit?.object;
      while (object && !object.userData.actorId) object = object.parent;
      if (object) this.callbacks.select(object.userData.actorId);
    };
    this.renderer.domElement.addEventListener("pointerdown", down);
    this.renderer.domElement.addEventListener("pointerup", up);
    this.cleanups.push(() => {
      this.renderer.domElement.removeEventListener("pointerdown", down);
      this.renderer.domElement.removeEventListener("pointerup", up);
    });
    this.resize = new ResizeObserver(() => this.resized());
    this.resize.observe(host);
    this.resized();
    this.animate();
  }
  private makeControls() {
    const controls = new OrbitControls(this.camera, this.renderer.domElement);
    controls.target.set(0, 0.95, 0);
    controls.enableDamping = true;
    controls.dampingFactor = 0.16;
    controls.mouseButtons = {
      LEFT: THREE.MOUSE.ROTATE,
      MIDDLE: THREE.MOUSE.PAN,
      RIGHT: THREE.MOUSE.PAN,
    };
    controls.minDistance = 0.15;
    controls.maxDistance = 150;
    controls.screenSpacePanning = true;
    controls.addEventListener("change", () => {
      this.changed = true;
    });
    return controls;
  }
  private resized() {
    const width = Math.max(1, this.host.clientWidth),
      height = Math.max(1, this.host.clientHeight);
    this.renderer.setSize(width, height);
    this.perspective.aspect = width / height;
    this.perspective.updateProjectionMatrix();
    this.ortho.left = (-3 * width) / height;
    this.ortho.right = (3 * width) / height;
    this.ortho.updateProjectionMatrix();
    for (const c of this.characters.values())
      c.lines?.material.resolution.set(width, height);
    this.changed = true;
  }
  select(key: string) {
    this.selected = key;
    const c = this.characters.get(key);
    if (c && !this.comparing && c.root.visible) {
      if (this.joint !== null) {
        c.root.add(this.poseHandle);
        this.gizmo.attach(this.poseHandle);
      } else {
        this.poseHandle.removeFromParent();
        this.gizmo.attach(c.root);
      }
    } else this.gizmo.detach();
    this.changed = true;
  }
  tool(mode: "translate" | "rotate" | "scale", space: "world" | "local") {
    if (this.joint !== null && this.editKind === "root") mode = "translate";
    if (
      this.joint !== null &&
      (mode === "scale" || (this.joint !== 0 && mode === "translate"))
    )
      mode = "rotate";
    this.gizmo.setMode(mode);
    this.gizmo.setSpace(space);
    this.changed = true;
  }
  editJoint(joint: number | null, kind: "pose" | "root" = "pose") {
    this.joint = joint;
    this.editKind = kind;
    this.gizmo.showY = kind !== "root" || joint === null;
    if (this.selected) this.select(this.selected);
    if (joint !== null)
      this.gizmo.setMode(joint === 0 ? "translate" : "rotate");
    this.changed = true;
  }
  rigNodes(key: string) {
    return this.characters.get(key)?.rig?.nodes || [];
  }
  screenshot() {
    this.renderer.render(this.scene, this.camera);
    const a = document.createElement("a");
    a.download = "kimodo-studio.png";
    a.href = this.renderer.domElement.toDataURL("image/png");
    a.click();
  }
  async recordVideo() {
    if (this.recorder) throw new Error("视口正在录制");
    const canvas = this.renderer.domElement;
    if (!canvas.captureStream || typeof MediaRecorder === "undefined")
      throw new Error("当前浏览器不支持录制，请使用 Edge 或 Chrome");
    const capture = document.createElement("canvas");
    const scale = Math.min(1, 1920 / canvas.width);
    capture.width = Math.max(2, Math.round((canvas.width * scale) / 2) * 2);
    capture.height = Math.max(2, Math.round((canvas.height * scale) / 2) * 2);
    const context = capture.getContext("2d")!;
    // Copy immediately after WebGL rendering, before its back buffer is cleared.
    this.captureFrame = () => {
      context.fillStyle = "#1b2230";
      context.fillRect(0, 0, capture.width, capture.height);
      context.drawImage(canvas, 0, 0, capture.width, capture.height);
    };
    const stream = capture.captureStream(30);
    const mime = [
      "video/webm;codecs=vp9",
      "video/webm;codecs=vp8",
      "video/webm",
    ].find((m) => MediaRecorder.isTypeSupported(m));
    if (!mime) {
      this.captureFrame = undefined;
      stream.getTracks().forEach((t) => t.stop());
      throw new Error("当前浏览器没有可用的 WebM 编码器");
    }
    const previous = {
      time: playback.time,
      playing: playback.playing,
      loop: playback.loop,
      speed: playback.speed,
    };
    let timer: ReturnType<typeof setTimeout> | undefined;
    let startupTimer: ReturnType<typeof setTimeout> | undefined;
    try {
      const recorder = new MediaRecorder(stream, {
        mimeType: mime,
        videoBitsPerSecond: 8_000_000,
      });
      this.recorder = recorder;
      const chunks: BlobPart[] = [];
      const output = new Promise<Blob>((resolve, reject) => {
        recorder.ondataavailable = (e) => {
          if (e.data.size) chunks.push(e.data);
        };
        recorder.onstop = () =>
          resolve(new Blob(chunks, { type: "video/webm" }));
        recorder.onerror = () => reject(new Error("视口录制失败"));
      });
      const started = new Promise<void>((resolve, reject) => {
        recorder.onstart = () => {
          clearTimeout(startupTimer);
          resolve();
        };
        startupTimer = setTimeout(
          () => reject(new Error("录制未收到画面，请保持页面可见后重试")),
          10000,
        );
      });
      // Observe both promises immediately, including a recorder failure during startup.
      const ready = Promise.race([
        started,
        output.then(() => {
          throw new Error("录制提前结束");
        }),
      ]);
      playback.time = 0;
      playback.speed = 1;
      playback.loop = false;
      playback.playing = false;
      for (const c of this.characters.values())
        if (c.root.visible) this.pose(c);
      this.renderer.render(this.scene, this.camera);
      recorder.start(100);
      this.captureFrame();
      this.changed = true;
      await ready;
      playback.playing = true;
      this.previous = performance.now();
      this.changed = true;
      timer = setTimeout(
        () => {
          if (recorder.state !== "inactive") recorder.stop();
        },
        playback.duration * 1000 + 150,
      );
      const blob = await output;
      if (!blob.size) throw new Error("未录制到画面，请保持视口可见后重试");
      download(blob, "kimodo-studio.webm");
    } finally {
      clearTimeout(timer);
      clearTimeout(startupTimer);
      if (this.recorder?.state !== "inactive") this.recorder?.stop();
      stream.getTracks().forEach((t) => t.stop());
      Object.assign(playback, previous);
      this.recorder = null;
      this.captureFrame = undefined;
      this.changed = true;
    }
  }
  view(direction: string) {
    const target = this.controls.target.clone();
    const distance = this.camera.position.distanceTo(target);
    this.camera = direction === "perspective" ? this.perspective : this.ortho;
    const vectors: Record<string, number[]> = {
      front: [0, 0, 1],
      back: [0, 0, -1],
      left: [-1, 0, 0],
      right: [1, 0, 0],
      top: [0, 1, 0.001],
      perspective: [0.6, 0.3, 1],
    };
    this.camera.position.copy(
      new THREE.Vector3()
        .fromArray(vectors[direction] || vectors.front)
        .normalize()
        .multiplyScalar(distance)
        .add(target),
    );
    this.controls.dispose();
    this.controls = this.makeControls();
    this.controls.target.copy(target);
    this.controls.update();
    this.gizmo.camera = this.camera;
    this.changed = true;
  }
  focus() {
    const objects = this.comparing
      ? [...this.characters.values()]
      : ([this.characters.get(this.selected || "")].filter(
          Boolean,
        ) as Character[]);
    if (!objects.length) return;
    const box = new THREE.Box3();
    for (const c of objects) {
      const center = c.root.position.clone().add(new THREE.Vector3(0, 1, 0));
      box.expandByPoint(center.clone().addScalar(1));
      box.expandByPoint(center.clone().subScalar(1));
    }
    const center = box.getCenter(new THREE.Vector3()),
      size = Math.max(2, box.getSize(new THREE.Vector3()).length() * 0.7);
    this.camera.position.copy(
      center
        .clone()
        .add(
          new THREE.Vector3(0.6, 0.3, 1).normalize().multiplyScalar(size * 1.7),
        ),
    );
    this.controls.target.copy(center);
    this.controls.update();
    this.changed = true;
  }
  update(actors: Actor[], selected: string, compareIds: string[] = []) {
    this.comparing = compareIds.length > 0;
    const items = this.comparing
      ? compareIds.map((clipId, index) => ({
          ...actors.find((a) => a.id === selected)!,
          id: "compare-" + index,
          edit: undefined,
          clipId,
          position: [(index - (compareIds.length - 1) / 2) * 2, 0, 0] as Vec3,
          rotation: [0, 0, 0] as Vec3,
          scale: [1, 1, 1] as Vec3,
          visible: true,
          preview: true,
        }))
      : actors;
    const wanted = new Set(items.map((a) => a.id));
    for (const [key, c] of this.characters)
      if (!wanted.has(key)) {
        if (this.gizmo.object === c.root) this.gizmo.detach();
        this.scene.remove(c.root);
        disposeObject(c.root);
        this.characters.delete(key);
      }
    for (const actor of items) {
      const signature = JSON.stringify([actor.clipId, actor.model]);
      let c = this.characters.get(actor.id);
      if (c && c.signature !== signature) {
        if (c.root.getObjectById(this.poseHandle.id))
          this.poseHandle.removeFromParent();
        this.gizmo.detach();
        this.scene.remove(c.root);
        disposeObject(c.root);
        this.characters.delete(actor.id);
        c = undefined;
      }
      if (!c) {
        const root = new THREE.Group(),
          skeleton = new THREE.Group();
        root.add(skeleton);
        root.userData.actorId = actor.id;
        this.scene.add(root);
        c = { key: actor.id, signature, actor, root, skeleton };
        this.characters.set(actor.id, c);
        void this.loadCharacter(c);
      }
      c.actor = actor;
      c.root.visible = actor.visible;
      c.root.position.fromArray(actor.position);
      c.root.rotation.set(
        ...(actor.rotation.map((v) => (v * Math.PI) / 180) as Vec3),
      );
      c.root.scale.fromArray(actor.scale);
    }
    this.select(selected);
    this.changed = true;
  }
  private current(c: Character) {
    return !this.disposed && this.characters.get(c.key) === c;
  }
  private async loadCharacter(c: Character) {
    try {
      if (c.actor.model) {
        const model = await loadModel(c.actor.model);
        if (!this.current(c)) {
          disposeObject(model);
          return;
        }
        c.rig = new ModelRig(model);
        c.root.add(c.rig.root);
        c.loaded = true;
        if (model.userData.notice) this.callbacks.error(model.userData.notice);
      }
      {
        const motion = await getMotion(c.actor.clipId);
        if (!this.current(c)) return;
        c.motion = motion;
        c.reference = await getMotion(null);
        if (!this.current(c)) return;
        const indices = mainJoints(motion),
          set = new Set(indices);
        c.edges = indices
          .filter((i) => set.has(motion.skeleton.parents[i]))
          .flatMap((i) => [motion.skeleton.parents[i], i]);
        const geometry = new LineSegmentsGeometry().setPositions(
          new Float32Array(c.edges.length * 3),
        );
        const material = new LineMaterial({
          color: 0xc5fff0,
          linewidth: this.settings.lineWidth,
          depthTest: false,
          transparent: true,
          opacity: 0.8,
        });
        material.resolution.set(this.host.clientWidth, this.host.clientHeight);
        c.lines = new LineSegments2(geometry, material);
        c.lines.frustumCulled = false;
        c.lines.renderOrder = 2;
        c.skeleton.add(c.lines);
        c.nodes = new THREE.InstancedMesh(
          new THREE.BoxGeometry(1, 1, 1),
          new THREE.MeshBasicMaterial({ color: 0xd4fff4, depthTest: false }),
          indices.length,
        );
        c.nodes.userData.joints = indices;
        c.nodes.frustumCulled = false;
        c.nodes.renderOrder = 3;
        c.skeleton.add(c.nodes);
        const path = [];
        for (let f = 0; f < motion.frames; f++) {
          const o = f * 77 * 7;
          path.push(motion.samples[o], 0.012, motion.samples[o + 2]);
        }
        c.trajectory = new THREE.Line(
          new THREE.BufferGeometry().setAttribute(
            "position",
            new THREE.Float32BufferAttribute(path, 3),
          ),
          new THREE.LineBasicMaterial({
            color: 0x73b4ef,
            transparent: true,
            opacity: 0.65,
          }),
        );
        c.root.add(c.trajectory);
        c.contacts = new THREE.Group();
        c.root.add(c.contacts);
        for (let i = 0; i < (motion.contacts?.[0]?.length || 0); i++) {
          const marker = new THREE.Mesh(
            new THREE.RingGeometry(0.035, 0.065, 20),
            new THREE.MeshBasicMaterial({
              color: 0x9df3ba,
              side: THREE.DoubleSide,
              transparent: true,
              opacity: 0.8,
              depthTest: false,
            }),
          );
          marker.rotation.x = -Math.PI / 2;
          marker.renderOrder = 3;
          c.contacts.add(marker);
        }
        c.direction = new THREE.ArrowHelper(
          new THREE.Vector3(0, 0, 1),
          new THREE.Vector3(motion.samples[0], 0.018, motion.samples[2]),
          0.7,
          0xd7be74,
          0.18,
          0.1,
        );
        c.root.add(c.direction);
        c.loaded = true;
        this.changed = true;
        try {
          if (c.actor.model) {
            this.changed = true;
            return;
          }
          const skin = await getSkin();
          if (!this.current(c)) return;
          const { mesh, bones } = nativeSkin(skin);
          c.mesh = mesh;
          c.bones = bones;
          c.root.add(mesh, ...bones);
        } catch (error) {
          if (this.current(c)) this.callbacks.error(String(error));
        }
      }
      this.changed = true;
    } catch (error) {
      if (this.current(c)) this.callbacks.error(String(error));
    }
  }
  private pose(c: Character) {
    const motion = c.actor.preview ? c.motion : c.reference;
    if (!motion) return;
    const time = c.actor.preview ? playback.time : 0;
    const authored =
      c.draftPose ||
      (c.actor.preview &&
        pendingEdit(c.actor)?.poses.find(
          (k) => Math.abs(k.time - time) < 1e-5,
        ));
    const rootKey = c.actor.preview && sampleRoot(pendingEdit(c.actor), time);
    let positions: THREE.Vector3[] = [],
      rotations: THREE.Quaternion[] = [];
    if (authored || rootKey) {
      const world = poseWorld(
        c.draftPose || samplePose(motion, time, pendingEdit(c.actor)),
        motion,
      );
      positions = world.positions;
      rotations = world.rotations;
    } else
      for (let i = 0; i < 77; i++) {
        const p = new THREE.Vector3(),
          q = new THREE.Quaternion();
        sampleJoint(motion, time, i, p, q);
        positions.push(p);
        rotations.push(q);
      }
    if (c.rig) {
      if (c.actor.preview && c.actor.rig?.enabled)
        c.rig.apply(c.actor.rig, motion, positions, rotations);
      else {
        if (c.actor.rig) c.rig.configure(c.actor.rig, motion);
        c.rig.restore();
      }
      c.rig.root.visible = this.settings.mesh;
      if (c.opacity !== this.settings.opacity) {
        c.opacity = this.settings.opacity;
        c.rig.root.traverse((node) => {
          const material = (node as THREE.Mesh).material;
          for (const m of material
            ? Array.isArray(material)
              ? material
              : [material]
            : []) {
            m.userData.studioOriginalOpacity ??= m.opacity;
            m.userData.studioOriginalTransparent ??= m.transparent;
            m.opacity =
              m.userData.studioOriginalOpacity * this.settings.opacity;
            const transparent =
              m.userData.studioOriginalTransparent || m.opacity < 1;
            if (m.transparent !== transparent) {
              m.transparent = transparent;
              m.needsUpdate = true;
            }
          }
        });
      }
    }
    const mapped =
      c.rig && c.actor.rig?.enabled
        ? c.rig.mappedPositions(c.actor.rig, motion)
        : null;
    if (
      this.selected === c.key &&
      this.joint !== null &&
      !this.gizmo.dragging
    ) {
      this.poseHandle.position.copy(
        mapped?.[this.joint] || positions[this.joint],
      );
      this.poseHandle.quaternion.copy(rotations[this.joint]);
      this.poseHandle.scale.set(1, 1, 1);
    }
    if (c.mesh) {
      const material = c.mesh.material as THREE.MeshStandardMaterial;
      material.transparent = this.settings.opacity < 1;
      material.opacity = this.settings.opacity;
    }
    const ghostSources = [
      c.actor.edit,
      c.actor.clipId,
      this.settings.onlyCurrentConstraint
        ? frameTime(playback.time, c.actor.duration)
        : null,
      this.settings.lineWidth,
      c.actor.rig,
    ];
    if (
      !c.ghostSources ||
      ghostSources.some((v, i) => v !== c.ghostSources![i])
    ) {
      if (c.ghosts) {
        c.root.remove(c.ghosts);
        disposeObject(c.ghosts);
      }
      c.ghostSources = ghostSources;
      c.ghosts = new THREE.Group();
      c.root.add(c.ghosts);
      for (const key of c.actor.edit?.poses || []) {
        if (
          this.settings.onlyCurrentConstraint &&
          Math.abs(key.time - frameTime(playback.time, c.actor.duration)) > 1e-5
        )
          continue;
        const world = poseWorld(
          samplePose(motion, key.time, pendingEdit(c.actor)),
          motion,
        );
        let p: (THREE.Vector3 | null)[] = world.positions;
        if (c.rig && c.actor.rig?.enabled) {
          c.rig.apply(c.actor.rig, motion, world.positions, world.rotations);
          p = c.rig.mappedPositions(c.actor.rig, motion);
        }
        const edges = c.rig
          ? (c.edges || []).filter(
              (_, i, array) =>
                p[array[i - (i % 2)]] && p[array[i - (i % 2) + 1]],
            )
          : c.edges || [];
        const g = new LineSegmentsGeometry().setPositions(
          edges.flatMap((j) => p[j]!.toArray()),
        );
        const m = new LineMaterial({
          color: 0x7ba6cb,
          linewidth: this.settings.lineWidth,
          transparent: true,
          opacity: 0.27,
          depthTest: false,
        });
        m.resolution.set(this.host.clientWidth, this.host.clientHeight);
        c.ghosts.add(new LineSegments2(g, m));
      }
      if (c.rig && c.actor.rig?.enabled) {
        if (c.actor.preview)
          c.rig.apply(c.actor.rig, motion, positions, rotations);
        else c.rig.restore();
      }
    }
    if (c.ghosts) c.ghosts.visible = this.settings.ghosts && c.actor.preview;
    c.skeleton.visible =
      this.settings.skeleton && (!c.actor.model || !!c.actor.rig?.enabled);
    if (c.mesh) c.mesh.visible = this.settings.mesh;
    if (c.trajectory) {
      c.trajectory.visible = this.settings.trajectory && c.actor.preview;
      const pathSources = [c.actor.rig, pendingEdit(c.actor), c.actor.clipId];
      if (
        c.motion &&
        (!c.pathSources || pathSources.some((v, i) => v !== c.pathSources![i]))
      ) {
        c.pathSources = pathSources;
        const attribute = c.trajectory.geometry.getAttribute(
          "position",
        ) as THREE.BufferAttribute;
        for (let i = 0; i < c.motion.frames; i++) {
          const offset = i * 77 * 7;
          let p = new THREE.Vector3(
            c.motion.samples[offset],
            c.motion.samples[offset + 1],
            c.motion.samples[offset + 2],
          );
          const edit = pendingEdit(c.actor),
            time = i / c.motion.fps;
          const pose = edit?.poses.find((k) => Math.abs(k.time - time) < 1e-5);
          if (pose) p.fromArray(pose.position);
          const root = sampleRoot(edit, time);
          if (root) {
            p.x = root.position[0];
            p.z = root.position[2];
          }
          if (c.rig && c.actor.rig?.enabled)
            p = c.rig.targetRoot(p, c.actor.rig, c.motion);
          attribute.setXYZ(i, p.x, 0.012, p.z);
        }
        attribute.needsUpdate = true;
        c.trajectory.geometry.computeBoundingSphere();
      }
    }
    if (c.direction) {
      c.direction.visible = this.settings.startingDirection;
      const direction = new THREE.Vector3(0, 0, 1).applyQuaternion(
        new THREE.Quaternion().fromArray(motion.samples, 3),
      );
      direction.y = 0;
      if (direction.length() > 1e-6)
        c.direction.setDirection(direction.normalize());
    }
    if (c.contacts) {
      const labels =
        motion.contacts?.[
          Math.min(motion.frames - 1, Math.round(time * motion.fps))
        ];
      c.contacts.visible = this.settings.contacts && !!labels;
      const names =
        labels?.length === 6
          ? [
              "LeftFoot",
              "LeftToeBase",
              "LeftToeEnd",
              "RightFoot",
              "RightToeBase",
              "RightToeEnd",
            ]
          : ["LeftFoot", "LeftToeBase", "RightFoot", "RightToeBase"];
      c.contacts.children.forEach((node, i) => {
        node.visible = (labels?.[i] || 0) > 0.5;
        const j = motion.skeleton.names.indexOf(names[i]);
        if (j >= 0) {
          node.position.copy(mapped?.[j] || positions[j]);
          node.position.y = 0.018;
        }
      });
    }
    if (c.bones)
      for (let i = 0; i < 77; i++) {
        c.bones[i].position.copy(positions[i]);
        c.bones[i].quaternion.copy(rotations[i]);
      }
    if (c.lines && c.edges) {
      const start = c.lines.geometry.getAttribute(
        "instanceStart",
      ) as THREE.InterleavedBufferAttribute;
      const end = c.lines.geometry.getAttribute(
        "instanceEnd",
      ) as THREE.InterleavedBufferAttribute;
      for (let i = 0; i < c.edges.length; i++) {
        let node = c.edges[i];
        if (mapped) {
          const child = c.edges[i - (i % 2) + 1];
          if (!mapped[child]) this.pos.set(0, 0, 0);
          else {
            while (node >= 0 && !mapped[node])
              node = motion.skeleton.parents[node];
            this.pos.copy(node >= 0 ? mapped[node]! : mapped[child]!);
          }
        } else this.pos.copy(positions[node]);
        (i % 2 ? end : start).setXYZ(
          Math.floor(i / 2),
          this.pos.x,
          this.pos.y,
          this.pos.z,
        );
      }
      start.data.needsUpdate = true;
      c.lines.material.linewidth = this.settings.lineWidth;
    }
    if (c.nodes) {
      c.nodes.visible = this.settings.nodes;
      const joints = c.nodes.userData.joints as number[];
      for (let i = 0; i < joints.length; i++) {
        this.pos.copy(mapped?.[joints[i]] || positions[joints[i]]);
        let size = this.settings.nodeSize * 0.002;
        if (this.settings.fixedNodes) {
          const world = c.root
            .localToWorld(this.pos.clone())
            .applyMatrix4(this.camera.matrixWorldInverse);
          const units =
            this.camera instanceof THREE.PerspectiveCamera
              ? 2 *
                Math.tan((this.camera.fov * Math.PI) / 360) *
                Math.abs(world.z)
              : 6 / this.camera.zoom;
          size =
            (units * this.settings.nodeSize) /
            Math.max(1, this.host.clientHeight) /
            Math.max(...c.actor.scale);
        }
        this.matrix.compose(
          this.pos,
          new THREE.Quaternion(),
          this.unit.setScalar(mapped && !mapped[joints[i]] ? 0 : size),
        );
        c.nodes.setMatrixAt(i, this.matrix);
      }
      c.nodes.instanceMatrix.needsUpdate = true;
    }
  }
  private animate = () => {
    if (this.disposed) return;
    this.frame = requestAnimationFrame(this.animate);
    const now = performance.now(),
      delta = (now - this.previous) / 1000;
    this.previous = now;
    if (document.hidden || !this.host.clientWidth || !this.host.clientHeight)
      return;
    playback.advance(delta);
    this.controls.update();
    this.grid.visible = this.settings.grid;
    if (this.perspective.fov !== this.settings.fov) {
      this.perspective.fov = this.settings.fov;
      this.perspective.updateProjectionMatrix();
    }
    if (
      this.changed ||
      !!this.recorder ||
      (playback.playing &&
        now - this.lastRender >= 1000 / this.settings.previewFps - 1)
    ) {
      this.lastRender = now;
      for (const c of this.characters.values())
        if (c.root.visible) this.pose(c);
      this.renderer.render(this.scene, this.camera);
      this.captureFrame?.();
      this.changed = false;
    }
    this.callbacks.tick();
  };
  invalidate() {
    this.changed = true;
  }
  dispose() {
    this.disposed = true;
    if (this.recorder && this.recorder.state !== "inactive")
      this.recorder.stop();
    cancelAnimationFrame(this.frame);
    this.resize.disconnect();
    this.controls.dispose();
    this.gizmo.dispose();
    this.cleanups.forEach((cleanup) => cleanup());
    disposeObject(this.scene);
    this.renderer.dispose();
    this.renderer.domElement.remove();
  }
}
