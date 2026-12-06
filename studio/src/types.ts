export type Vec3 = [number, number, number];
export interface Asset {
  id: string;
  name: string;
  size: number;
}
export interface ModelAsset {
  main: string;
  format: string;
  files: Asset[];
}
export interface Actor {
  id: string;
  name: string;
  visible: boolean;
  preview: boolean;
  position: Vec3;
  rotation: Vec3;
  scale: Vec3;
  clipId: string | null;
  model?: ModelAsset;
  prompt: string;
  duration: number;
  rig?: RigProfile;
  edit?: EditState;
  appliedEditClipId?: string;
  segments?: { end: number; prompt: string }[];
}
export type Quat = [number, number, number, number];
export interface PoseKey {
  time: number;
  position: Vec3;
  rotations: Quat[];
}
export interface RootKey {
  time: number;
  position: Vec3;
}
export interface EffectorKey extends RootKey {
  joint: string;
}
export type FreezeGroup =
  | "all"
  | "root"
  | "torso"
  | "head"
  | "leftArm"
  | "rightArm"
  | "leftLeg"
  | "rightLeg";
export interface EditState {
  schema: "kimodo-studio-edit/1";
  poses: PoseKey[];
  roots: RootKey[];
  effectors: EffectorKey[];
  frozen: { start: number; end: number; group: FreezeGroup }[];
  selection: [number, number] | null;
  onlySelected: boolean;
  blendFrames: number;
  denseRoot: boolean;
}
export interface RigProfile {
  schema: "kimodo-studio-rig/1";
  mapping: Record<string, string>;
  yaw: number;
  rootScale: number;
  enabled: boolean;
}
export interface RigNode {
  id: string;
  name: string;
  parent: string | null;
}
export interface Project {
  schema: "kimodo-studio-project/1";
  id: string;
  name: string;
  revision: number;
  storageVersion: number;
  actors: Actor[];
}
export interface MotionRecord {
  id: string;
  name: string;
  frames: number;
  fps: number;
  duration: number;
  jobId?: string;
  candidateIndex?: number;
  initialEdit?: EditState;
  hasInitialEdit?: boolean;
  prompt?: string;
  segments?: { end: number; prompt: string }[];
  request?: { prompt: string; segments?: { end: number; prompt: string }[] };
}
export interface Motion {
  id?: string;
  name: string;
  frames: number;
  fps: number;
  joints: number;
  duration: number;
  stride: number;
  skeleton: { names: string[]; parents: number[]; neutral: Vec3[] };
  samples: Float32Array;
  contacts?: number[][];
}
export interface GenerationOptions {
  schema: "bbs-kimodo-generation-options/1";
  num_samples: number;
  cfg: boolean;
  text_weight: number;
  constraint_weight: number;
  transition_frames: number;
  postprocess: boolean;
  root_margin: number;
}
export interface Job {
  id: string;
  status: string;
  phase: string;
  progress?: number | null;
  error?: string;
  binding: { projectId: string; actorId: string; revision: number };
  progress_detail?: {
    candidate: number;
    candidates: number;
    segment: number;
    segments: number;
    completed: number;
    total: number;
  };
  candidates: {
    index: number;
    status: string;
    error?: string;
    motion?: MotionRecord;
  }[];
}
export interface Health {
  service: string;
  version: string;
  weights_ready: boolean;
  weights_error: string;
  generation_options: { postprocess_available: boolean };
  control_port: number | null;
  control_error: string | null;
}
export interface ViewSettings {
  grid: boolean;
  skeleton: boolean;
  mesh: boolean;
  nodes: boolean;
  fixedNodes: boolean;
  nodeSize: number;
  lineWidth: number;
  trajectory: boolean;
  ghosts: boolean;
  onlyCurrentConstraint: boolean;
  opacity: number;
  fov: number;
  contacts: boolean;
  startingDirection: boolean;
  previewFps: number;
}
