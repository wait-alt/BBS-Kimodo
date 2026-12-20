import { lazy, Suspense, useEffect, useRef, useState } from "react";
import {
  Activity,
  ArrowDownToLine,
  Box,
  Check,
  ChevronDown,
  ChevronRight,
  CircleHelp,
  Copy,
  Eye,
  EyeOff,
  FilePlus2,
  FolderOpen,
  Grid2X2,
  Layers,
  LoaderCircle,
  Maximize,
  Move,
  Pause,
  Play,
  Plus,
  Redo2,
  RotateCcw,
  RotateCw,
  Save,
  ScanLine,
  Settings2,
  SkipBack,
  Sparkles,
  Square,
  Trash2,
  Undo2,
  Upload,
  X,
} from "lucide-react";
import { api, ApiError, getMotion, upload } from "./api";
import {
  canAdopt,
  createActor,
  createProject,
  defaultSettings,
  id,
  playback,
  projects,
  useProject,
} from "./core";
import { Viewport } from "./viewport";
import { EditingPanel, PromptSegments } from "./EditingPanel";
import { MotionTimeline } from "./MotionTimeline";
import { captureConstraint } from "./editorActions";
import {
  editPrompts,
  generationPrompts,
  promptParts,
  resizeDuration,
} from "./timeline";
import {
  emptyEdit,
  upsert,
  pendingEdit,
  appliedEdit,
  frameTime,
  modelFrameCount,
} from "./editing";
import { downloadRequest } from "./files";
import type {
  Actor,
  EditState,
  Asset,
  GenerationOptions,
  Health,
  Job,
  ModelAsset,
  MotionRecord,
  Project,
  Vec3,
  ViewSettings,
} from "./types";

const RigEditor = lazy(() =>
  import("./RigEditor").then((module) => ({ default: module.RigEditor })),
);
const LegacyWorkspace = lazy(() =>
  import("./LegacyWorkspace").then((module) => ({
    default: module.LegacyWorkspace,
  })),
);

const phases: Record<string, string> = {
  queued: "排队中",
  starting: "准备任务",
  waiting_gpu: "等待 GPU",
  loading_model: "加载本地模型",
  encoding_text: "理解提示词",
  preparing_conditions: "准备约束",
  sampling: "生成动作",
  postprocessing: "动作后处理",
  exporting: "保存候选",
  retargeting: "转换动作",
  complete: "生成完成",
  failed: "生成失败",
  cancelled: "已取消",
  stopping: "正在停止",
  interrupted: "任务已中断",
};
const terminal = (job: Job) =>
  ["complete", "failed", "cancelled", "interrupted"].includes(job.status);
const optionsDefault: GenerationOptions = {
  schema: "bbs-kimodo-generation-options/1",
  num_samples: 1,
  cfg: true,
  text_weight: 2,
  constraint_weight: 2,
  transition_frames: 5,
  postprocess: false,
  root_margin: 0.04,
};
const readable = (error: unknown) =>
  error instanceof Error ? error.message : String(error);

function IconButton({
  title,
  children,
  onClick,
  active = false,
  disabled = false,
}: {
  title: string;
  children: React.ReactNode;
  onClick: () => void;
  active?: boolean;
  disabled?: boolean;
}) {
  return (
    <button
      type="button"
      className={"icon-button " + (active ? "active" : "")}
      title={title}
      aria-label={title}
      onClick={(event) => {
        event.stopPropagation();
        onClick();
      }}
      disabled={disabled}
    >
      {children}
    </button>
  );
}
function Field({
  label,
  children,
}: {
  label: string;
  children: React.ReactNode;
}) {
  return (
    <label className="field">
      <span>{label}</span>
      {children}
    </label>
  );
}
function NumberField({
  label,
  value,
  onChange,
  min,
  max,
  step = 1,
}: {
  label: string;
  value: number;
  onChange: (v: number) => void;
  min?: number;
  max?: number;
  step?: number;
}) {
  return (
    <Field label={label}>
      <input
        type="number"
        value={value}
        min={min}
        max={max}
        step={step}
        onChange={(e) => {
          if (e.target.value && Number.isFinite(e.target.valueAsNumber))
            onChange(e.target.valueAsNumber);
        }}
        onBlur={() =>
          onChange(Math.min(max ?? Infinity, Math.max(min ?? -Infinity, value)))
        }
      />
    </Field>
  );
}
function ResizeHandle({
  axis,
  onChange,
}: {
  axis: "x" | "y";
  onChange: (delta: number) => void;
}) {
  return (
    <div
      className={"resize-handle " + axis}
      onPointerDown={(event) => {
        event.preventDefault();
        const target = event.currentTarget;
        target.setPointerCapture(event.pointerId);
        let previous = axis === "x" ? event.clientX : event.clientY;
        const move = (e: PointerEvent) => {
          const next = axis === "x" ? e.clientX : e.clientY;
          onChange(next - previous);
          previous = next;
        };
        const up = () => {
          target.removeEventListener("pointermove", move);
          target.removeEventListener("pointerup", up);
          target.removeEventListener("pointercancel", up);
        };
        target.addEventListener("pointermove", move);
        target.addEventListener("pointerup", up);
        target.addEventListener("pointercancel", up);
      }}
    />
  );
}

export default function App() {
  const project = useProject();
  const [selected, setSelected] = useState(project.actors[0].id);
  const [selectedPrompts, setSelectedPrompts] = useState<number[]>([]);
  const actor =
    project.actors.find((a) => a.id === selected) || project.actors[0];
  const [library, setLibrary] = useState<MotionRecord[]>([]);
  const [health, setHealth] = useState<Health | null>(null);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [job, setJob] = useState<Job | null>(null);
  const [jobId, setJobId] = useState(
    () => localStorage.getItem("kimodo-studio-active-job") || "",
  );
  const [submitting, setSubmitting] = useState(false);
  const [saving, setSaving] = useState(false);
  const saveLock = useRef(false);
  const choiceRequest = useRef(0);
  const [options, setOptions] = useState(optionsDefault);
  const [seed, setSeed] = useState(42),
    [steps, setSteps] = useState(30);
  const [compare, setCompare] = useState(false);
  const [candidates, setCandidates] = useState<MotionRecord[]>([]);
  const [tool, setTool] = useState<"translate" | "rotate" | "scale">(
    "translate",
  );
  const [space, setSpace] = useState<"world" | "local">("world");
  const [settings, setSettings] = useState<ViewSettings>(() => {
    try {
      return {
        ...defaultSettings,
        ...JSON.parse(localStorage.getItem("kimodo-studio-view") || "{}"),
      };
    } catch {
      return defaultSettings;
    }
  });
  const [showSettings, setShowSettings] = useState(false);
  const [showHelp, setShowHelp] = useState(false);
  const [legacy, setLegacy] = useState(false);
  const [legacyOpened, setLegacyOpened] = useState(false);
  const [rigEditor, setRigEditor] = useState(false);
  const [joint, setJoint] = useState<number | null>(null);
  const [editKind, setEditKind] = useState<"pose" | "root">("pose");
  const [standardTpose, setStandardTpose] = useState(false);
  const [recording, setRecording] = useState(false);
  const chooseJoint = (j: number | null, kind: "pose" | "root" = "pose") => {
    setJoint(j);
    setEditKind(kind);
  };
  const [projectList, setProjectList] = useState<
    { id: string; name: string; revision: number }[] | null
  >(null);
  const [imports, setImports] = useState<
    { id: string; frames: number; start_tick: number }[] | null
  >(null);
  const [importConstraintMode, setImportConstraintMode] = useState("mapped");
  const [search, setSearch] = useState("");
  const [leftWidth, setLeftWidth] = useState(
    () => Number(localStorage.getItem("kimodo-studio-left")) || 230,
  );
  const [rightWidth, setRightWidth] = useState(
    () => Number(localStorage.getItem("kimodo-studio-right")) || 302,
  );
  const [timelineHeight, setTimelineHeight] = useState(() =>
    Math.max(
      300,
      Number(localStorage.getItem("kimodo-studio-timeline")) || 330,
    ),
  );
  const [, tick] = useState(0);
  const lastTick = useRef(0);
  const lastTransport = useRef({ time: 0, playing: false });
  const host = useRef<HTMLDivElement>(null),
    viewport = useRef<Viewport | null>(null);
  const motionInput = useRef<HTMLInputElement>(null),
    modelInput = useRef<HTMLInputElement>(null);
  const packageInput = useRef<HTMLInputElement>(null);
  const active = !!jobId || submitting;

  const fail = (error: unknown) => {
    setError(readable(error));
  };
  const refresh = async () => {
    setLibrary(await api<MotionRecord[]>("/motions"));
  };
  const select = (key: string) => setSelected(key);
  const parts = promptParts(actor);
  const activePrompt = selectedPrompts.find((i) => i < parts.length);
  const promptValue =
    activePrompt !== undefined ? parts[activePrompt].prompt : actor.prompt;
  const updatePrompt = (value: string) => {
    projects.actor(actor.id, editPrompts(actor, selectedPrompts, value));
  };
  useEffect(() => {
    setSelectedPrompts([]);
  }, [actor.id, project.id]);

  useEffect(() => {
    let disposed = false;
    const load = () => {
      void api<Health>("/health")
        .then((value) => {
          if (!disposed) setHealth(value);
        })
        .catch((error) => {
          if (!disposed) {
            setHealth(null);
            fail(error);
          }
        });
    };
    load();
    void refresh().catch(fail);
    const timer = setInterval(load, 10000);
    return () => {
      disposed = true;
      clearInterval(timer);
    };
  }, []);
  useEffect(() => {
    if (!project.actors.some((a) => a.id === selected)) {
      setSelected(project.actors[0].id);
    }
  }, [project, selected]);
  useEffect(() => {
    if (!host.current) return;
    try {
      const view = new Viewport(host.current, settings, {
        select: (key) => {
          setSelected(key);
        },
        transform: (key, patch) => projects.actor(key, patch),
        pose: (key, pose) => {
          const a = projects.project.actors.find((a) => a.id === key);
          if (a) {
            const edit = a.edit || emptyEdit();
            projects.actor(key, {
              appliedEditClipId: undefined,
              edit: { ...edit, poses: upsert(edit.poses, pose) },
            });
          }
        },
        root: (key, root) => {
          const a = projects.project.actors.find((a) => a.id === key);
          if (a) {
            const edit = a.edit || emptyEdit();
            projects.actor(key, {
              appliedEditClipId: undefined,
              edit: { ...edit, roots: upsert(edit.roots, root) },
            });
          }
        },
        joint: (j) => {
          setJoint(j);
          setEditKind("pose");
        },
        error: (message) => setError(message),
        tick: () => {
          if (
            performance.now() - lastTick.current > 80 &&
            (lastTransport.current.time !== playback.time ||
              lastTransport.current.playing !== playback.playing)
          ) {
            lastTick.current = performance.now();
            lastTransport.current = {
              time: playback.time,
              playing: playback.playing,
            };
            tick((n) => n + 1);
          }
        },
      });
      viewport.current = view;
      return () => {
        view.dispose();
        viewport.current = null;
      };
    } catch (error) {
      fail(error);
    }
  }, []);
  useEffect(() => {
    viewport.current?.editJoint(joint, editKind);
  }, [joint, actor.id, editKind]);
  useEffect(() => {
    viewport.current?.update(
      project.actors,
      actor.id,
      compare ? candidates.map((c) => c.id) : [],
    );
    if (compare) viewport.current?.focus();
  }, [project, actor.id, compare, candidates]);
  useEffect(() => {
    viewport.current?.tool(tool, space);
  }, [tool, space]);
  useEffect(() => {
    if (viewport.current) {
      viewport.current.settings = settings;
      viewport.current.invalidate();
    }
    localStorage.setItem("kimodo-studio-view", JSON.stringify(settings));
  }, [settings]);
  useEffect(() => {
    localStorage.setItem("kimodo-studio-left", String(leftWidth));
    localStorage.setItem("kimodo-studio-right", String(rightWidth));
    localStorage.setItem("kimodo-studio-timeline", String(timelineHeight));
  }, [leftWidth, rightWidth, timelineHeight]);
  useEffect(() => {
    const durations = compare
      ? candidates.map((c) => c.duration)
      : [actor.duration];
    const duration = Math.max(0.05, ...durations);
    playback.duration = duration;
    playback.seek(playback.time);
    viewport.current?.invalidate();
  }, [actor.id, actor.duration, compare, candidates]);
  useEffect(() => {
    if (active) return;
    const source = library.find((m) => m.id === actor.clipId);
    setCandidates(
      source?.jobId
        ? library
            .filter((m) => m.jobId === source.jobId)
            .sort((a, b) => (a.candidateIndex || 0) - (b.candidateIndex || 0))
        : [],
    );
    setCompare(false);
  }, [actor.clipId, library, active]);

  const save = async () => {
    if (saveLock.current) return;
    saveLock.current = true;
    setSaving(true);
    setError("");
    const snapshot = projects.project;
    try {
      const saved = await api<Project>("/projects", {
        project: snapshot,
        expectedVersion: snapshot.storageVersion,
      });
      projects.saved(snapshot.id, saved.storageVersion);
      setNotice("工程已保存，模型和动作保存在本地资源库中");
    } catch (error) {
      fail(error);
    } finally {
      saveLock.current = false;
      setSaving(false);
    }
  };
  useEffect(() => {
    const key = (event: KeyboardEvent) => {
      if (recording || legacy) return;
      const input =
        event.target instanceof HTMLElement &&
        !!event.target.closest("input,textarea,select,[contenteditable]");
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "s") {
        event.preventDefault();
        void save();
        return;
      }
      if (input) return;
      if (event.key.toLowerCase() === "k" && !event.ctrlKey && !event.metaKey) {
        event.preventDefault();
        playback.playing = false;
        void captureConstraint(actor, playback.time, "poses")
          .then((t) => {
            seek(t);
            chooseJoint(0, "pose");
          })
          .catch(fail);
        return;
      }
      if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
        event.preventDefault();
        playback.playing = false;
        seek(
          frameTime(
            playback.time +
              ((event.key === "ArrowRight" ? 1 : -1) *
                (event.shiftKey ? 10 : 1) *
                actor.duration) /
                (modelFrameCount(actor.duration) - 1),
            actor.duration,
          ),
        );
        return;
      }
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "z") {
        event.preventDefault();
        event.shiftKey ? projects.redo() : projects.undo();
      } else if (event.code === "Space") {
        event.preventDefault();
        playback.playing = !playback.playing;
      } else if (event.key.toLowerCase() === "f") viewport.current?.focus();
      else if (event.key.toLowerCase() === "w") setTool("translate");
      else if (event.key.toLowerCase() === "e") setTool("rotate");
      else if (event.key.toLowerCase() === "r") setTool("scale");
      else if (event.key === "Escape") {
        setCompare(false);
        setShowSettings(false);
      }
    };
    window.addEventListener("keydown", key);
    return () => window.removeEventListener("keydown", key);
  });

  useEffect(() => {
    if (!jobId) return;
    localStorage.setItem("kimodo-studio-active-job", jobId);
    let disposed = false,
      timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      try {
        const value = await api<Job>("/jobs/" + jobId);
        if (disposed) return;
        setJob(value);
        if (terminal(value)) {
          const usable = value.candidates.flatMap((c) =>
            c.motion ? [c.motion] : [],
          );
          setCandidates(usable);
          setCompare(false);
          const firstMotion = usable.length
            ? await getMotion(usable[0].id)
            : null;
          if (disposed) return;
          if (usable.length && canAdopt(value, projects.project)) {
            const submittedActor = projects.project.actors.find(
              (a) => a.id === value.binding.actorId,
            )!;
            projects.actor(value.binding.actorId, {
              clipId: usable[0].id,
              appliedEditClipId: usable[0].id,
              edit: appliedEdit(submittedActor.edit, firstMotion!),
              preview: true,
            });
            setSelected(value.binding.actorId);
            playback.time = 0;
            playback.playing = true;
            setNotice(
              `已采用第一个候选${usable.length > 1 ? "，可切换或并排比较" : ""}`,
            );
          } else if (usable.length)
            setNotice(
              "结果已存入动作库；工程已变化或任务已取消，可手动选择应用",
            );
          if (value.status === "failed" || value.status === "interrupted")
            setError(value.error || "生成任务失败");
          if (value.status === "cancelled")
            setNotice("任务已取消，已完成的候选保留在动作库中");
          await refresh();
          if (disposed) return;
          localStorage.removeItem("kimodo-studio-active-job");
          setJobId("");
          return;
        }
      } catch (error) {
        if (!disposed) {
          fail(error);
          if (error instanceof ApiError && error.status === 404) {
            localStorage.removeItem("kimodo-studio-active-job");
            setJobId("");
            return;
          }
        }
      }
      if (!disposed) timer = setTimeout(poll, 650);
    };
    void poll();
    return () => {
      disposed = true;
      clearTimeout(timer);
    };
  }, [jobId]);

  const generate = async () => {
    if (active) return;
    if (actor.model && !actor.rig?.enabled) {
      setError("请先打开骨架适配，确认映射并保存，然后生成动作。");
      return;
    }
    if (
      !actor.prompt.trim() &&
      !actor.segments?.length &&
      !actor.edit?.poses.length
    ) {
      setError("请先为当前条带填写动作描述");
      return;
    }
    setSubmitting(true);
    setError("");
    setNotice("");
    setCompare(false);
    setCandidates([]);
    const snapshot = projects.project,
      taskId = id();
    try {
      const value = await api<Job>("/jobs", {
        id: taskId,
        name: actor.prompt.slice(0, 45),
        sourceClipId: actor.clipId,
        edit: actor.edit,
        binding: {
          projectId: snapshot.id,
          actorId: actor.id,
          revision: snapshot.revision,
        },
        request: {
          ...generationPrompts(actor),
          duration: actor.duration,
          seed,
          steps,
          generation_options: options,
        },
      });
      setJob(value);
      setJobId(value.id);
    } catch (error) {
      fail(error);
    } finally {
      setSubmitting(false);
    }
  };
  const choose = async (record: MotionRecord) => {
    if (actor.model && !actor.rig?.enabled) {
      setError("请先配置骨架适配，再应用动作。");
      return;
    }
    const request = ++choiceRequest.current,
      snapshot = projects.project;
    try {
      const [motion, initialEdit] = await Promise.all([
        getMotion(record.id),
        record.initialEdit
          ? Promise.resolve(record.initialEdit)
          : record.hasInitialEdit
            ? api<EditState | null>("/motions/" + record.id + "/initial-edit")
            : Promise.resolve(undefined),
      ]);
      if (request !== choiceRequest.current) return;
      if (
        snapshot.id !== projects.project.id ||
        snapshot.revision !== projects.project.revision
      )
        throw new Error("载入期间工程已修改，请重新选择动作");
      const sameBatch =
        record.jobId &&
        library.find((m) => m.id === actor.clipId)?.jobId === record.jobId;
      projects.actor(actor.id, {
        clipId: record.id,
        appliedEditClipId: initialEdit ? undefined : record.id,
        preview: true,
        duration: record.duration,
        edit: sameBatch
          ? appliedEdit(actor.edit, motion)
          : initialEdit || undefined,
        prompt: sameBatch
          ? actor.prompt
          : record.request?.prompt || record.prompt || "",
        segments: sameBatch
          ? actor.segments
          : record.request?.segments || record.segments || [],
      });
      setCompare(false);
      playback.time = 0;
      viewport.current?.invalidate();
    } catch (error) {
      fail(error);
    }
  };
  const addActor = () => {
    const a = createActor(
      "角色 " + String(project.actors.length + 1).padStart(2, "0"),
    );
    projects.edit((p) => p.actors.push(a));
    select(a.id);
    setCompare(false);
  };
  const importMotion = async (file: File) => {
    setNotice("正在导入动作…");
    setError("");
    try {
      const record = await upload<MotionRecord>(
        "/motions/import" + (standardTpose ? "?standard=true" : ""),
        file,
      );
      await refresh();
      await choose(record);
      setNotice("动作已导入本地资源库");
    } catch (error) {
      fail(error);
      setNotice("");
    }
  };
  const importModel = async (files: File[]) => {
    if (!files.length) return;
    setError("");
    setNotice("正在导入模型和贴图…");
    const projectId = projects.project.id;
    try {
      const main =
        files.find((f) => /\.(glb|gltf|fbx|bobj)$/i.test(f.name)) ||
        files.find((f) => /model.*\.json$/i.test(f.name)) ||
        files.find((f) => /\.json$/i.test(f.name));
      if (!main)
        throw new Error(
          "请选择 GLB、glTF、FBX、BOBJ 或 BBS model.bbs.json，并一起选择依赖贴图",
        );
      if (new Set(files.map((f) => f.name)).size !== files.length)
        throw new Error("所选资源有同名文件，请为模型依赖使用不同文件名后导入");
      if (
        /\.(bobj|json)$/i.test(main.name) &&
        files.filter((f) => /\.(png|jpe?g|webp)$/i.test(f.name)).length > 1
      )
        throw new Error(
          "当前 Cubic／BOBJ 预览使用一张贴图，请只选择该模型对应的贴图",
        );
      const uploaded: Asset[] = [];
      for (const file of files)
        uploaded.push(await upload<Asset>("/assets", file));
      const model: ModelAsset = {
        main: uploaded[files.indexOf(main)].id,
        format: main.name.split(".").pop()!.toLowerCase(),
        files: uploaded,
      };
      if (projects.project.id !== projectId) {
        setNotice("工程已切换，导入资源已保留，但没有添加到新工程。");
        return;
      }
      const a = {
        ...createActor(main.name.replace(/\.[^.]+$/, "")),
        model,
        position: [2, 0, 0] as Vec3,
      };
      projects.edit((p) => p.actors.push(a));
      select(a.id);
      setCompare(false);
      setNotice("模型已导入。打开骨架适配确认映射后即可应用或生成动作。");
    } catch (error) {
      fail(error);
      setNotice("");
    }
  };
  const sendBbs = async () => {
    if (!actor.clipId) return;
    try {
      await api("/bbs/export", {
        clipId: actor.clipId,
        edit: actor.edit,
        applyEdits: !!pendingEdit(actor),
        binding: { projectId: project.id, revision: project.revision },
      });
      setNotice(
        `动作已发送到 BBS 控制接口 ${health?.control_port}，请在 BBS 中接收；场景摆放变换不计入动作。`,
      );
    } catch (error) {
      fail(error);
    }
  };
  const showProjects = async () => {
    try {
      setProjectList(await api("/projects"));
    } catch (error) {
      fail(error);
    }
  };
  const showImports = async () => {
    try {
      setImports(await api("/bbs/imports"));
    } catch (error) {
      fail(error);
    }
  };
  const selectedMotion = library.find((m) => m.id === actor.clipId);
  const progress = job?.progress_detail;
  const activeFor = (a: Actor) =>
    active &&
    job?.binding.actorId === a.id &&
    job?.binding.projectId === project.id;
  const seek = (value: number) => {
    playback.seek(value);
    viewport.current?.invalidate();
    tick((n) => n + 1);
  };
  const taskLabel = job ? phases[job.phase] || job.phase : "准备提交";
  const exportEdited = async () => {
    try {
      const record = await api<MotionRecord>("/motions/bake", {
        clipId: actor.clipId,
        edit: actor.edit,
        applyEdits: !!pendingEdit(actor),
      });
      await refresh();
      const link = document.createElement("a");
      link.href = "/api/motions/" + record.id + "/npz";
      link.download = record.name + ".npz";
      link.click();
      setNotice(
        "已导出包含全身和根节点姿势编辑的动作；手脚目标需生成后才写入动作。",
      );
    } catch (error) {
      fail(error);
    }
  };

  return (
    <div
      className="app"
      style={
        {
          "--left": leftWidth + "px",
          "--right": rightWidth + "px",
          "--timeline": timelineHeight + "px",
        } as React.CSSProperties
      }
    >
      <input
        ref={motionInput}
        type="file"
        accept=".npz,.bvh"
        hidden
        onChange={(e) => {
          if (e.target.files?.[0]) void importMotion(e.target.files[0]);
          e.target.value = "";
        }}
      />
      <input
        ref={modelInput}
        type="file"
        accept=".glb,.gltf,.fbx,.bobj,.json,.bin,.png,.jpg,.jpeg,.webp"
        multiple
        hidden
        onChange={(e) => {
          if (e.target.files) void importModel([...e.target.files]);
          e.target.value = "";
        }}
      />
      <input
        ref={packageInput}
        type="file"
        accept=".kimodo-studio,.zip"
        hidden
        onChange={(e) => {
          const file = e.target.files?.[0];
          e.target.value = "";
          if (file)
            void upload<Project>("/projects/import", file)
              .then(async (p) => {
                projects.open(p);
                setCandidates([]);
                setCompare(false);
                setJoint(null);
                playback.time = 0;
                playback.playing = false;
                await refresh();
                setNotice("便携工程已导入为独立副本，模型与动作资源已恢复");
              })
              .catch(fail);
        }}
      />
      <header className="topbar" inert={recording}>
        <div className="brand">
          <div className="brand-mark">
            <Activity size={23} />
          </div>
          <strong>kimodo</strong>
          <span>STUDIO</span>
          <small>ALPHA</small>
        </div>
        <div className="project-heading">
          <span className="divider" />
          <input
            aria-label="工程名称"
            value={project.name}
            onChange={(e) =>
              projects.edit((p) => {
                p.name = e.target.value;
              })
            }
          />
          <span className="revision-dot" title="工程草稿在当前浏览器自动保留" />
        </div>
        <div className="top-actions">
          <IconButton
            title="新建工程"
            onClick={() => {
              projects.open(createProject());
              setCandidates([]);
              setCompare(false);
              playback.time = 0;
              playback.playing = false;
            }}
          >
            <FilePlus2 size={17} />
          </IconButton>
          <IconButton title="打开工程" onClick={() => void showProjects()}>
            <FolderOpen size={17} />
          </IconButton>
          <IconButton title="撤销 Ctrl+Z" onClick={() => projects.undo()}>
            <Undo2 size={17} />
          </IconButton>
          <IconButton title="重做 Ctrl+Shift+Z" onClick={() => projects.redo()}>
            <Redo2 size={17} />
          </IconButton>
          <button onClick={() => void save()} disabled={saving}>
            {saving ? (
              <LoaderCircle className="spin" size={15} />
            ) : (
              <Save size={15} />
            )}
            保存工程
          </button>
          <button
            className="primary subtle"
            disabled={!actor.clipId || !health?.control_port}
            onClick={() => void sendBbs()}
          >
            <ArrowDownToLine size={15} />
            发送到 BBS
          </button>
        </div>
      </header>
      <nav className="workspace-tabs">
        <button
          className={!legacy ? "active" : ""}
          onClick={() => setLegacy(false)}
        >
          Studio 编辑工作区
        </button>
        <button
          className={legacy ? "active" : ""}
          disabled={recording}
          onClick={() => {
            playback.playing = false;
            setLegacyOpened(true);
            setLegacy(true);
          }}
        >
          完整旧版 Kimodo
        </button>
        <span>动作与约束编辑</span>
        <button
          disabled={legacy || recording || active}
          onClick={() => {
            if (!viewport.current) return;
            setRecording(true);
            void viewport.current
              .recordVideo()
              .then(() => setNotice("视口视频已保存为 WebM"))
              .catch(fail)
              .finally(() => setRecording(false));
          }}
        >
          {recording ? "正在录制，请保持页面可见…" : "导出视口视频"}
        </button>
        <button
          disabled={legacy || recording}
          onClick={() =>
            void downloadRequest(
              "/projects/export",
              { project: projects.project },
              project.name + ".kimodo-studio",
            ).catch(fail)
          }
        >
          导出便携工程
        </button>
        <button
          disabled={legacy || recording}
          onClick={() => packageInput.current?.click()}
        >
          导入便携工程
        </button>
        <button
          onClick={() => viewport.current?.screenshot()}
          disabled={legacy}
        >
          保存视口截图
        </button>
      </nav>
      {legacyOpened && (
        <Suspense
          fallback={
            <section className="legacy-workspace">
              <div className="legacy-empty">正在加载完整旧版工作区…</div>
            </section>
          }
        >
          <LegacyWorkspace visible={legacy} />
        </Suspense>
      )}
      <main
        className="workspace"
        inert={recording}
        style={{ display: legacy ? "none" : undefined }}
      >
        <aside className="left-panel panel">
          <div className="panel-title">
            <span>预览对象</span>
            <span className="muted">{project.actors.length} 个对象</span>
            <IconButton title="添加预览对象" onClick={addActor}>
              <Plus size={16} />
            </IconButton>
            {project.actors.length > 1 && (
              <IconButton
                title="移除当前预览对象"
                onClick={() =>
                  projects.edit((p) => {
                    p.actors = p.actors.filter((a) => a.id !== actor.id);
                  })
                }
              >
                <Trash2 size={14} />
              </IconButton>
            )}
          </div>
          <div className="scene-list">
            {project.actors.map((a) => (
              <div
                key={a.id}
                className={
                  "scene-item " + (a.id === actor.id ? "selected" : "")
                }
                onClick={() => select(a.id)}
              >
                <span className="object-icon">
                  {a.model ? <Box size={16} /> : <Activity size={16} />}
                </span>
                <span>{a.name}</span>
                <IconButton
                  title={a.visible ? "隐藏 " + a.name : "显示 " + a.name}
                  onClick={() => projects.actor(a.id, { visible: !a.visible })}
                >
                  {a.visible ? <Eye size={14} /> : <EyeOff size={14} />}
                </IconButton>
              </div>
            ))}
          </div>
          <div className="import-actions">
            <button onClick={() => modelInput.current?.click()}>
              <Upload size={15} />
              导入模型
            </button>
            <button onClick={() => void showImports()}>
              <Copy size={15} />
              BBS 回传
            </button>
          </div>
          <div className="library-header">
            <Layers size={15} />
            <strong>动作资源</strong>
            <IconButton
              title="导入 Kimodo NPZ／BVH 动作"
              onClick={() => motionInput.current?.click()}
            >
              <Plus size={16} />
            </IconButton>
          </div>
          <label className="check-row">
            <input
              type="checkbox"
              checked={standardTpose}
              onChange={(e) => setStandardTpose(e.target.checked)}
            />
            BVH 使用标准 T-pose（导入／导出）
          </label>
          <input
            className="search"
            placeholder="搜索动作…"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
          <div className="motion-list">
            {library
              .filter((m) =>
                m.name.toLowerCase().includes(search.toLowerCase()),
              )
              .map((m) => (
                <button
                  key={m.id}
                  className={
                    "motion-card " + (actor.clipId === m.id ? "selected" : "")
                  }
                  onClick={() => void choose(m)}
                >
                  <div className="motion-thumb">
                    <Activity size={23} />
                  </div>
                  <span>
                    <strong>{m.name}</strong>
                    <small>
                      {m.duration.toFixed(2)} 秒 <span>·</span> {m.frames} 帧
                    </small>
                  </span>
                  {actor.clipId === m.id && <Check size={14} />}
                </button>
              ))}
            {!library.length && (
              <div className="empty-library">
                <Layers size={26} />
                <p>你的动作资源库</p>
                <small>
                  生成的候选会保存在这里，
                  <br />
                  也可以导入已有的 NPZ／BVH 动作。
                </small>
                <button onClick={() => motionInput.current?.click()}>
                  导入动作
                </button>
              </div>
            )}
          </div>
          <div className="service-card">
            <span
              className={
                "status-light " + (health?.weights_ready ? "ready" : "")
              }
            />
            <div>
              <strong>
                {health?.weights_ready
                  ? "本地模型已就绪"
                  : health
                    ? "本地模型待配置"
                    : "正在连接服务"}
              </strong>
              <small>
                {health ? "离线工作台 · v" + health.version : "127.0.0.1:18090"}
              </small>
            </div>
            <IconButton title="操作说明" onClick={() => setShowHelp(true)}>
              <CircleHelp size={16} />
            </IconButton>
          </div>
        </aside>
        <ResizeHandle
          axis="x"
          onChange={(d) =>
            setLeftWidth((v) => Math.max(190, Math.min(380, v + d)))
          }
        />
        <section className="center">
          <div className="viewport-toolbar">
            <div className="tool-group">
              <IconButton
                title="移动 W"
                active={tool === "translate"}
                onClick={() => setTool("translate")}
              >
                <Move size={17} />
              </IconButton>
              <IconButton
                title="旋转 E"
                active={tool === "rotate"}
                onClick={() => setTool("rotate")}
              >
                <RotateCw size={17} />
              </IconButton>
              <IconButton
                title="缩放 R"
                active={tool === "scale"}
                onClick={() => setTool("scale")}
              >
                <Maximize size={17} />
              </IconButton>
            </div>
            <select
              aria-label="变换坐标系"
              value={space}
              onChange={(e) => setSpace(e.target.value as "world" | "local")}
            >
              <option value="world">世界坐标</option>
              <option value="local">局部坐标</option>
            </select>
            <span className="toolbar-spacer" />
            <IconButton
              title="聚焦选中 F"
              onClick={() => viewport.current?.focus()}
            >
              <ScanLine size={17} />
            </IconButton>
            <IconButton
              title="地板网格"
              active={settings.grid}
              onClick={() => setSettings((s) => ({ ...s, grid: !s.grid }))}
            >
              <Grid2X2 size={17} />
            </IconButton>
            <IconButton
              title="视口显示设置"
              active={showSettings}
              onClick={() => setShowSettings(!showSettings)}
            >
              <Settings2 size={17} />
            </IconButton>
            <select
              aria-label="视角"
              defaultValue="perspective"
              onChange={(e) => viewport.current?.view(e.target.value)}
            >
              {[
                ["perspective", "透视"],
                ["front", "正面"],
                ["back", "背面"],
                ["left", "左侧"],
                ["right", "右侧"],
                ["top", "顶视"],
              ].map(([v, n]) => (
                <option key={v} value={v}>
                  {n}
                </option>
              ))}
            </select>
          </div>
          <div className="viewport-area">
            <div className="viewport" ref={host} data-testid="viewport" />
            <div className="viewport-label">
              <span className="status-light ready" />
              {compare ? "候选比较" : actor.name}
              <span>
                {compare
                  ? candidates.length + " 个候选 · 同步播放"
                  : actor.model
                    ? actor.rig?.enabled
                      ? "已适配 · 动作预览"
                      : "模型参考"
                    : selectedMotion
                      ? "动作预览"
                      : "参考姿态"}
              </span>
            </div>
            <div className="viewport-hint">
              左键旋转 <i /> 中键平移 <i /> 滚轮缩放 <i /> F 聚焦
            </div>
            {compare && (
              <button
                className="exit-compare"
                onClick={() => setCompare(false)}
              >
                <X size={14} />
                退出比较
              </button>
            )}
            {showSettings && (
              <div className="settings-popover">
                <div className="panel-title">
                  显示设置
                  <IconButton
                    title="关闭显示设置"
                    onClick={() => setShowSettings(false)}
                  >
                    <X size={15} />
                  </IconButton>
                </div>
                {[
                  ["mesh", "原生人物网格"],
                  ["skeleton", "骨架线条"],
                  ["nodes", "骨骼节点"],
                  ["fixedNodes", "节点保持屏幕大小"],
                  ["trajectory", "根节点轨迹"],
                  ["ghosts", "全身关键帧残影"],
                  ["onlyCurrentConstraint", "仅显示当前全身约束"],
                  ["contacts", "脚接触标签"],
                  ["startingDirection", "初始朝向标记"],
                ].map(([key, label]) => (
                  <label className="check-row" key={key}>
                    <input
                      type="checkbox"
                      checked={!!settings[key as keyof ViewSettings]}
                      onChange={(e) =>
                        setSettings((s) => ({ ...s, [key]: e.target.checked }))
                      }
                    />
                    {label}
                  </label>
                ))}
                <NumberField
                  label="线条粗细"
                  value={settings.lineWidth}
                  min={1}
                  max={8}
                  onChange={(v) => setSettings((s) => ({ ...s, lineWidth: v }))}
                />
                <NumberField
                  label="节点大小"
                  value={settings.nodeSize}
                  min={2}
                  max={20}
                  onChange={(v) => setSettings((s) => ({ ...s, nodeSize: v }))}
                />
                <Field label="预览刷新率">
                  <select
                    value={settings.previewFps}
                    onChange={(e) =>
                      setSettings((s) => ({
                        ...s,
                        previewFps: Number(e.target.value),
                      }))
                    }
                  >
                    {[15, 30, 60].map((v) => (
                      <option value={v} key={v}>
                        {v} FPS
                      </option>
                    ))}
                  </select>
                </Field>
                <NumberField
                  label="人物透明度"
                  value={settings.opacity}
                  min={0}
                  max={1}
                  step={0.1}
                  onChange={(v) => setSettings((s) => ({ ...s, opacity: v }))}
                />
                <NumberField
                  label="透视视角 / FOV"
                  value={settings.fov}
                  min={15}
                  max={100}
                  onChange={(v) => setSettings((s) => ({ ...s, fov: v }))}
                />
              </div>
            )}
            {!actor.clipId && !actor.model && !compare && (
              <div className="welcome-tip">
                <Sparkles size={17} />
                <div>
                  <strong>从一个动作想法开始</strong>
                  <span>在右侧描述动作，或从资源库载入已有动作</span>
                </div>
              </div>
            )}
            {(error || notice) && (
              <div
                className={"toast " + (error ? "error" : "")}
                role={error ? "alert" : "status"}
              >
                <span>{error || notice}</span>
                <IconButton
                  title="关闭消息"
                  onClick={() => {
                    setError("");
                    setNotice("");
                  }}
                >
                  <X size={14} />
                </IconButton>
              </div>
            )}
          </div>
          {candidates.length > 0 && (
            <div className="candidate-bar">
              <span className="muted">生成候选</span>
              {candidates.map((candidate, index) => (
                <button
                  key={candidate.id}
                  className={actor.clipId === candidate.id ? "active" : ""}
                  onClick={() => void choose(candidate)}
                >
                  {actor.clipId === candidate.id && <Check size={13} />}候选{" "}
                  {index + 1}
                </button>
              ))}
              <span className="toolbar-spacer" />
              <button
                disabled={candidates.length < 2}
                className={compare ? "active" : ""}
                onClick={() => setCompare(!compare)}
              >
                <Grid2X2 size={14} />
                {compare ? "返回场景" : "并排比较"}
              </button>
            </div>
          )}
          <ResizeHandle
            axis="y"
            onChange={(d) =>
              setTimelineHeight((v) => Math.max(150, Math.min(420, v - d)))
            }
          />
          <MotionTimeline
            key={project.id}
            actor={actor}
            actors={project.actors}
            time={playback.time}
            seek={seek}
            selectActor={select}
            onJoint={chooseJoint}
            selectedPrompts={selectedPrompts}
            selectPrompts={setSelectedPrompts}
            fail={fail}
            phase={activeFor(actor) ? taskLabel : undefined}
            progress={job?.progress}
          />
        </section>
        <ResizeHandle
          axis="x"
          onChange={(d) =>
            setRightWidth((v) => Math.max(270, Math.min(440, v - d)))
          }
        />
        <aside className="right-panel panel">
          <div className="panel-title">
            <Sparkles size={16} />
            <span>动作生成</span>
            <span className="tag">LOCAL</span>
          </div>
          <div className="inspector-scroll">
            <div className="selection-summary">
              <span className="object-icon">
                <Activity size={16} />
              </span>
              <div>
                <strong>
                  {selectedPrompts.length > 1
                    ? `已选择 ${selectedPrompts.length} 段提示词`
                    : actor.name}
                </strong>
                <small>
                  {actor.model
                    ? actor.rig?.enabled
                      ? "已适配 · Kimodo 动作预览"
                      : "待适配模型"
                    : "Kimodo · SOMA 77"}
                </small>
              </div>
            </div>
            <label className="prompt-label" htmlFor="prompt-editor">
              动作描述{" "}
              <span>
                {activePrompt !== undefined
                  ? `第 ${activePrompt + 1} 段`
                  : "Prompt"}
              </span>
            </label>
            <textarea
              id="prompt-editor"
              aria-label="动作描述"
              value={promptValue}
              maxLength={2000}
              onChange={(e) => updatePrompt(e.target.value)}
              placeholder="例如：一个人向前走几步，然后停下并挥手。"
            />
            <div className="prompt-footer">
              <span>
                {selectedPrompts.length > 1
                  ? "将同步修改所有选中条带"
                  : "具体描述动作和先后顺序"}
              </span>
              <span>{promptValue.length}/2000</span>
            </div>
            <div className="field-grid">
              <NumberField
                label="时长 / 秒"
                value={actor.duration}
                min={0.05}
                max={60}
                step={0.05}
                onChange={(v) => {
                  try {
                    projects.actor(actor.id, resizeDuration(actor, v));
                  } catch (error) {
                    fail(error);
                  }
                }}
              />
              <NumberField
                label="候选数量"
                value={options.num_samples}
                min={1}
                max={10}
                onChange={(v) =>
                  setOptions((o) => ({ ...o, num_samples: Math.round(v) }))
                }
              />
              <NumberField
                label="生成步数"
                value={steps}
                min={10}
                max={200}
                onChange={(v) => setSteps(Math.round(v))}
              />
              <NumberField
                label="随机种子"
                value={seed}
                min={0}
                max={2147483647}
                onChange={(v) => setSeed(Math.round(v))}
              />
            </div>
            <PromptSegments
              actor={actor}
              apply={(patch) => projects.actor(actor.id, patch)}
              fail={fail}
            />
            <EditingPanel
              actor={actor}
              time={playback.time}
              joint={joint}
              onJoint={chooseJoint}
              kind={editKind}
              seek={seek}
              fail={fail}
            />
            <details className="advanced">
              <summary>
                <Settings2 size={14} />
                高级生成参数
                <ChevronDown size={14} />
              </summary>
              <label className="check-row">
                <input
                  type="checkbox"
                  checked={options.cfg}
                  onChange={(e) =>
                    setOptions((o) => ({ ...o, cfg: e.target.checked }))
                  }
                />
                启用 CFG 引导
              </label>
              <div className="field-grid">
                <NumberField
                  label="文本权重"
                  value={options.text_weight}
                  min={0}
                  max={5}
                  step={0.1}
                  onChange={(v) =>
                    setOptions((o) => ({ ...o, text_weight: v }))
                  }
                />
                <NumberField
                  label="约束权重"
                  value={options.constraint_weight}
                  min={0}
                  max={5}
                  step={0.1}
                  onChange={(v) =>
                    setOptions((o) => ({ ...o, constraint_weight: v }))
                  }
                />
              </div>
              <label className="check-row">
                <input
                  type="checkbox"
                  checked={options.postprocess}
                  disabled={!health?.generation_options.postprocess_available}
                  onChange={(e) =>
                    setOptions((o) => ({ ...o, postprocess: e.target.checked }))
                  }
                />
                启用动作后处理
              </label>
              {!health?.generation_options.postprocess_available && (
                <p className="help-text">
                  本地后处理组件不可用，动作生成仍可使用。
                </p>
              )}
              <NumberField
                label="根位置容差 / 米"
                value={options.root_margin}
                min={0}
                max={1}
                step={0.01}
                onChange={(v) => setOptions((o) => ({ ...o, root_margin: v }))}
              />
              <NumberField
                label="提示词段过渡帧数"
                value={options.transition_frames}
                min={1}
                max={10}
                onChange={(v) =>
                  setOptions((o) => ({
                    ...o,
                    transition_frames: Math.max(1, Math.min(10, Math.round(v))),
                  }))
                }
              />
            </details>
            <div className="section-divider" />
            <div className="section-label">
              场景变换<span>不修改动作源数据</span>
            </div>
            <Field label="对象名称">
              <input
                value={actor.name}
                onChange={(e) =>
                  projects.actor(actor.id, { name: e.target.value })
                }
              />
            </Field>
            {(["position", "rotation", "scale"] as const).map((channel, i) => (
              <div className="transform-field" key={channel}>
                <span>{["位置 / 米", "旋转 / 度", "缩放"][i]}</span>
                <div>
                  {actor[channel].map((value, axis) => (
                    <label key={axis}>
                      <span className={"axis-" + axis}>{"XYZ"[axis]}</span>
                      <input
                        aria-label={channel + " " + "XYZ"[axis]}
                        type="number"
                        step={channel === "rotation" ? 1 : 0.1}
                        min={channel === "scale" ? 0.001 : undefined}
                        value={Number(value.toFixed(3))}
                        onChange={(e) => {
                          if (!e.target.value) return;
                          const vector = [...actor[channel]] as Vec3;
                          vector[axis] = e.target.valueAsNumber;
                          if (
                            Number.isFinite(vector[axis]) &&
                            (channel !== "scale" || vector[axis] > 0)
                          )
                            projects.actor(actor.id, { [channel]: vector });
                        }}
                      />
                    </label>
                  ))}
                </div>
              </div>
            ))}
            {actor.model && (
              <div className="format-note">
                <Box size={16} />
                <p>
                  {actor.model.format.toUpperCase()} 模型已加入场景。
                  <br />
                  {actor.rig?.enabled
                    ? "骨架适配已启用，可直接生成并预览动作。"
                    : "请配置骨架映射后应用动作。"}
                  <button
                    onClick={() => {
                      playback.playing = false;
                      setRigEditor(true);
                    }}
                  >
                    骨架适配
                  </button>
                </p>
              </div>
            )}
            {selectedMotion && (
              <div className="clip-info">
                <span>当前动作</span>
                <strong>{selectedMotion.name}</strong>
                <button onClick={() => void exportEdited()}>
                  <ArrowDownToLine size={13} />
                  导出 NPZ
                </button>
                <button
                  onClick={() =>
                    void downloadRequest(
                      "/motions/bvh",
                      {
                        clipId: actor.clipId,
                        edit: actor.edit,
                        applyEdits: !!pendingEdit(actor),
                        standard: standardTpose,
                      },
                      actor.name + ".bvh",
                    ).catch(fail)
                  }
                >
                  导出 BVH
                </button>
              </div>
            )}
          </div>
          <div className="generate-area">
            {active && (
              <div className="generation-status">
                <div>
                  <LoaderCircle size={14} className="spin" />
                  <strong>{taskLabel}</strong>
                  {progress && (
                    <span>
                      {progress.candidate}/{progress.candidates}
                    </span>
                  )}
                </div>
                <div
                  className={
                    "progress-track " + (job?.progress == null ? "unknown" : "")
                  }
                >
                  <span
                    style={{
                      width:
                        job?.progress == null
                          ? "35%"
                          : job.progress * 100 + "%",
                    }}
                  />
                </div>
                <small>
                  {progress?.total
                    ? `当前阶段 ${progress.completed} / ${progress.total} 步${progress.segments > 1 ? " · 提示词段 " + progress.segment + "/" + progress.segments : ""}`
                    : "当前阶段没有可量化步数，等待实际进度"}
                </small>
              </div>
            )}
            {active ? (
              <button
                className="cancel-button"
                disabled={!jobId || job?.status === "cancelling"}
                onClick={() =>
                  void api<Job>("/jobs/" + jobId + "/cancel", {})
                    .then(setJob)
                    .catch(fail)
                }
              >
                <Square size={15} />
                取消生成
              </button>
            ) : (
              <button
                className="generate-button"
                disabled={
                  !health?.weights_ready ||
                  (!!actor.model && !actor.rig?.enabled)
                }
                onClick={() => void generate()}
              >
                <Sparkles size={17} />
                生成动作
                <span>
                  <ChevronRight size={17} />
                </span>
              </button>
            )}
            <small>
              {active
                ? "结果将保存到当前任务对应的动作库"
                : "完成后自动预览并采用第一个候选"}
            </small>
            {job?.error && (
              <button
                className="text-button"
                onClick={() =>
                  void api<{ log: string }>("/jobs/" + job.id + "/log")
                    .then((value) =>
                      setError(value.log.slice(-2500) || job.error!),
                    )
                    .catch(fail)
                }
              >
                查看任务日志
              </button>
            )}
          </div>
        </aside>
      </main>
      {rigEditor && actor.model && (
        <Suspense
          fallback={
            <div className="modal-backdrop">
              <section className="modal">正在加载骨架适配…</section>
            </div>
          }
        >
          <RigEditor
            actor={actor}
            close={() => setRigEditor(false)}
            fail={fail}
          />
        </Suspense>
      )}
      <footer className="statusbar">
        <span>
          <span className="status-light ready" />
          浏览器本地播放
        </span>
        <span>草稿自动保留 · Ctrl+S 保存工程</span>
        <span className="toolbar-spacer" />
        <span>
          {health?.control_port
            ? "BBS :" + health.control_port
            : health?.control_error || "BBS 未连接"}
        </span>
        <span>Studio {health?.version || "0.2.0-alpha.2"}</span>
      </footer>
      {projectList && (
        <div className="modal-backdrop">
          <div className="modal">
            <div className="panel-title">
              打开本地工程
              <IconButton
                title="关闭工程列表"
                onClick={() => setProjectList(null)}
              >
                <X size={18} />
              </IconButton>
            </div>
            <div className="modal-body">
              {projectList.length ? (
                projectList.map((p) => (
                  <button
                    className="project-choice"
                    key={p.id}
                    onClick={() =>
                      void api<Project>("/projects/" + p.id)
                        .then((value) => {
                          projects.open(value);
                          setProjectList(null);
                          setCompare(false);
                          setCandidates([]);
                          playback.time = 0;
                          playback.playing = false;
                        })
                        .catch(fail)
                    }
                  >
                    <FolderOpen size={18} />
                    <span>
                      {p.name}
                      <small>修订 {p.revision}</small>
                    </span>
                    <ChevronRight size={16} />
                  </button>
                ))
              ) : (
                <p className="muted">
                  还没有保存的工程。当前草稿可通过“保存工程”写入本地。
                </p>
              )}
            </div>
          </div>
        </div>
      )}
      {imports && (
        <div className="modal-backdrop">
          <div className="modal">
            <div className="panel-title">
              BBS 回传动作
              <IconButton title="关闭回传列表" onClick={() => setImports(null)}>
                <X size={18} />
              </IconButton>
            </div>
            <div className="modal-body">
              <p className="help-text">
                在 BBS 中将网页控制端口设为 {health?.control_port || 8768}
                ，然后发送动作。
              </p>
              <label className="field">
                <span>导入时建立姿势约束</span>
                <select
                  aria-label="BBS 导入约束方式"
                  value={importConstraintMode}
                  onChange={(e) => setImportConstraintMode(e.target.value)}
                >
                  <option value="mapped">原映射关键帧＋首尾姿势</option>
                  <option value="full">完整区间（每帧全身约束）</option>
                  <option value="endpoints">仅首尾姿势</option>
                </select>
              </label>
              <p className="help-text">
                载入动作时一并创建全身与根轨道关键帧。完整区间会约束整段；希望
                AI 重新补齐中间动作时，使用原映射关键帧或首尾姿势。
              </p>
              {imports.length ? (
                imports.map((value) => (
                  <button
                    className="project-choice"
                    key={value.id}
                    onClick={() =>
                      void api<MotionRecord>("/bbs/import", {
                        id: value.id,
                        constraintMode: importConstraintMode,
                      })
                        .then(async (record) => {
                          await refresh();
                          await choose(record);
                          setImports(null);
                          setNotice(
                            `已载入 BBS 动作，并建立 ${record.initialEdit?.poses.length || 0} 个全身关键帧和 ${record.initialEdit?.roots.length || 0} 个根节点约束`,
                          );
                        })
                        .catch(fail)
                    }
                  >
                    <Activity size={18} />
                    <span>
                      {value.frames} 帧 · 起始刻度 {value.start_tick}
                    </span>
                    <ChevronRight size={16} />
                  </button>
                ))
              ) : (
                <p className="muted">还没有接收到 BBS 动作。</p>
              )}
            </div>
          </div>
        </div>
      )}
      {showHelp && (
        <div className="modal-backdrop">
          <div className="modal">
            <div className="panel-title">
              开始使用 Kimodo Studio
              <IconButton
                title="关闭操作说明"
                onClick={() => setShowHelp(false)}
              >
                <X size={18} />
              </IconButton>
            </div>
            <div className="modal-body help">
              <p>
                填写动作描述，设置时长并生成。第一个候选会自动应用，其他候选可切换或并排比较。
              </p>
              <p>
                左键拖动旋转视角，中键平移，滚轮缩放。点击人物后，用 W / E / R
                切换场景移动、旋转和缩放，F 聚焦。
              </p>
              <p>
                Ctrl 点击提示词条带多选，Shift
                单击条带分段；双击编辑、拖动重排、右缘调整时长。Space 播放，K
                创建当前全身关键帧；在时间尺或光标上拖动定位，Ctrl
                滚轮缩放时间轴，中键平移。Ctrl+Z 撤销，Ctrl+S 保存工程。
              </p>
              <p>
                导入模型时，请同时选择模型、外部贴图和 glTF 的 BIN
                文件。打开骨架适配，确认源／目标骨骼映射并保存后，可应用已有动作或生成新动作。
              </p>
              <p>
                草稿保存在当前浏览器；“保存工程”会写入本地服务目录。动作和模型资源不会因删除条带而删除。
              </p>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
