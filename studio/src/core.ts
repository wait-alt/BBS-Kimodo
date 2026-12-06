import { useSyncExternalStore } from "react";
import type { Actor, Job, Project, ViewSettings } from "./types";

export const id = () => crypto.randomUUID().replaceAll("-", "");
export function createActor(name = "角色 01"): Actor {
  return {
    id: id(),
    name,
    visible: true,
    preview: true,
    position: [0, 0, 0],
    rotation: [0, 0, 0],
    scale: [1, 1, 1],
    clipId: null,
    prompt: "",
    duration: 4,
  };
}
export function createProject(): Project {
  return {
    schema: "kimodo-studio-project/1",
    id: id(),
    name: "未命名工程",
    revision: 0,
    storageVersion: 0,
    actors: [createActor()],
  };
}

export function canAdopt(job: Job, project: Project): boolean {
  return (
    job.status === "complete" &&
    job.binding.projectId === project.id &&
    job.binding.revision === project.revision &&
    project.actors.some((actor) => actor.id === job.binding.actorId)
  );
}

export class ProjectStore {
  project: Project;
  private listeners = new Set<() => void>();
  private past: Project[] = [];
  private future: Project[] = [];
  constructor(project = createProject()) {
    this.project = project;
  }
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };
  snapshot = () => this.project;
  private emit() {
    this.listeners.forEach((listener) => listener());
  }
  edit(change: (draft: Project) => void) {
    const draft = structuredClone(this.project);
    change(draft);
    draft.revision = this.project.revision + 1;
    this.past.push(this.project);
    if (this.past.length > 50) this.past.shift();
    this.future = [];
    this.project = draft;
    this.emit();
  }
  actor(key: string, patch: Partial<Actor>) {
    this.edit((project) => {
      const actor = project.actors.find((a) => a.id === key);
      if (actor) Object.assign(actor, patch);
    });
  }
  open(project: Project) {
    this.project = structuredClone(project);
    this.past = [];
    this.future = [];
    this.emit();
  }
  saved(projectId: string, version: number) {
    if (this.project.id !== projectId) return;
    this.project = { ...this.project, storageVersion: version };
    this.emit();
  }
  undo() {
    const previous = this.past.pop();
    if (!previous) return;
    this.future.push(this.project);
    this.project = {
      ...previous,
      revision: this.project.revision + 1,
      storageVersion: this.project.storageVersion,
    };
    this.emit();
  }
  redo() {
    const next = this.future.pop();
    if (!next) return;
    this.past.push(this.project);
    this.project = {
      ...next,
      revision: this.project.revision + 1,
      storageVersion: this.project.storageVersion,
    };
    this.emit();
  }
}

function restoreDraft(): Project {
  try {
    const value = JSON.parse(
      localStorage.getItem("kimodo-studio-draft-v1") || "null",
    );
    if (value?.schema === "kimodo-studio-project/1" && value.actors?.length)
      return value;
  } catch {
    /* A damaged browser draft never prevents opening saved projects. */
  }
  return createProject();
}
export const projects = new ProjectStore(
  typeof localStorage === "undefined" ? createProject() : restoreDraft(),
);
let draftTimer: ReturnType<typeof setTimeout>;
function flushDraft() {
  clearTimeout(draftTimer);
  try {
    localStorage.setItem(
      "kimodo-studio-draft-v1",
      JSON.stringify(projects.project),
    );
  } catch {
    /* Manual service save remains available. */
  }
}
projects.subscribe(() => {
  clearTimeout(draftTimer);
  draftTimer = setTimeout(flushDraft, 300);
});
if (typeof window !== "undefined") {
  window.addEventListener("pagehide", flushDraft);
  window.addEventListener("beforeunload", flushDraft);
}
export const useProject = () =>
  useSyncExternalStore(projects.subscribe, projects.snapshot);

export class Playback {
  time = 0;
  playing = false;
  speed = 1;
  loop = true;
  duration = 4;
  advance(delta: number) {
    if (!this.playing || this.duration <= 0) return;
    this.time += Math.min(delta, 0.1) * this.speed;
    if (this.time > this.duration) {
      if (this.loop) this.time %= this.duration;
      else {
        this.time = this.duration;
        this.playing = false;
      }
    }
  }
  seek(time: number) {
    this.time = Math.max(0, Math.min(time, this.duration));
  }
}
export const playback = new Playback();
export const defaultSettings: ViewSettings = {
  grid: true,
  skeleton: true,
  mesh: true,
  nodes: true,
  fixedNodes: true,
  nodeSize: 6,
  lineWidth: 2,
  trajectory: true,
  ghosts: true,
  onlyCurrentConstraint: false,
  opacity: 1,
  fov: 42,
  contacts: false,
  startingDirection: true,
  previewFps: 60,
};
